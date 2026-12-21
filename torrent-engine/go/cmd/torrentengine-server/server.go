package main

import (
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"path"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"torrentengine/torrentengine"
)

const (
	maxBodyBytes = 64 << 20
	maxWaitMs    = 10 * 60 * 1000
)

// handle is one POST /open: one reference on an engine torrent.
type handle struct {
	id        int
	t         *torrentengine.Torrent
	readahead atomic.Int64 // 0 = the engine's default
	preloads  map[int]bool // under server.mu
}

type preloadEnt struct {
	p *torrentengine.Preload
	h *handle
}

type server struct {
	c       *torrentengine.Client
	allowed map[string]bool // nil = any file
	token   string

	shutdown     chan struct{}
	shutdownOnce sync.Once
	closing      atomic.Bool

	mu          sync.Mutex
	handles     map[int]*handle
	preloads    map[int]*preloadEnt
	streams     map[string]*stream // streamKey(handle, file, client) → the request serving it now
	nextHandle  int
	nextPreload int
}

func newServer(c *torrentengine.Client, allowedExtensions, token string) *server {
	return &server{
		c:        c,
		allowed:  parseExtensions(allowedExtensions),
		token:    token,
		shutdown: make(chan struct{}),
		handles:  map[int]*handle{},
		preloads: map[int]*preloadEnt{},
		streams:  map[string]*stream{},
	}
}

func (s *server) requestShutdown() { s.shutdownOnce.Do(func() { close(s.shutdown) }) }

// beginClose refuses new requests (503) and ends the running streams.
func (s *server) beginClose() {
	s.closing.Store(true)
	s.mu.Lock()
	var streams []*stream
	for _, st := range s.streams {
		streams = append(streams, st)
	}
	s.mu.Unlock()
	for _, st := range streams {
		st.stop()
	}
}

// handler: the token check, panic recovery and the routes.
func (s *server) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /open", s.open)
	mux.HandleFunc("GET /t/{h}", s.info)
	mux.HandleFunc("GET /t/{h}/stats", s.stats)
	mux.HandleFunc("POST /t/{h}/preload", s.preload)
	mux.HandleFunc("POST /t/{h}/readahead", s.readahead)
	mux.HandleFunc("POST /t/{h}/reannounce", s.reannounce)
	mux.HandleFunc("POST /t/{h}/close", s.closeHandle)
	mux.HandleFunc("GET /p/{id}", s.preloadStatus)
	mux.HandleFunc("POST /p/{id}/cancel", s.preloadCancel)
	mux.HandleFunc("GET /status", s.status)
	mux.HandleFunc("POST /network", s.network)
	mux.HandleFunc("POST /upload-limit", s.uploadLimit)
	mux.HandleFunc("POST /save-state", s.saveState)
	mux.HandleFunc("POST /shutdown", s.shutdownReq)
	mux.HandleFunc("GET /stream/{h}/{file}/{name...}", s.stream) // GET also matches HEAD
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		writeErr(w, http.StatusNotFound, "not found")
	})
	inner := http.StripPrefix("/"+s.token, mux)

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if v := recover(); v != nil {
				if v == http.ErrAbortHandler {
					panic(v)
				}
				slog.Error("torrentengine-server: panic", "panic", v, "stack", string(debug.Stack()))
				writeErr(w, http.StatusInternalServerError, fmt.Sprintf("internal error: %v", v))
			}
		}()
		// Every path starts with /<token>/; anything else is 404 (as if it didn't exist)
		p := r.URL.Path
		rest, ok := strings.CutPrefix(p, "/")
		seg, _, slash := strings.Cut(rest, "/")
		if !ok || !slash || subtle.ConstantTimeCompare([]byte(seg), []byte(s.token)) != 1 {
			writeErr(w, http.StatusNotFound, "not found")
			return
		}
		if s.closing.Load() {
			writeErr(w, http.StatusServiceUnavailable, "engine closed")
			return
		}
		inner.ServeHTTP(w, r)
	})
}

// ── JSON helpers ─────────────────────────────────────────────────────────────

type obj = map[string]any

func writeJSON(w http.ResponseWriter, v any) {
	b, err := json.Marshal(v)
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Length", strconv.Itoa(len(b)))
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(b)
}

func writeErr(w http.ResponseWriter, code int, msg string) {
	b, _ := json.Marshal(obj{"error": msg})
	h := w.Header()
	h.Del("Content-Range")
	h.Del("Accept-Ranges")
	h.Set("Content-Type", "application/json")
	h.Set("Cache-Control", "no-store")
	h.Set("Content-Length", strconv.Itoa(len(b)))
	w.WriteHeader(code)
	_, _ = w.Write(b)
}

// readBody decodes a JSON body into v; an empty body leaves v as it is.
func readBody(w http.ResponseWriter, r *http.Request, v any) bool {
	b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBodyBytes))
	if err != nil {
		writeErr(w, http.StatusBadRequest, "body: "+err.Error())
		return false
	}
	if len(strings.TrimSpace(string(b))) == 0 {
		return true
	}
	if err := json.Unmarshal(b, v); err != nil {
		writeErr(w, http.StatusBadRequest, "bad JSON: "+err.Error())
		return false
	}
	return true
}

// ── Lookups ──────────────────────────────────────────────────────────────────

func (s *server) handleOf(w http.ResponseWriter, r *http.Request) *handle {
	id, err := strconv.Atoi(r.PathValue("h"))
	if err == nil {
		s.mu.Lock()
		h := s.handles[id]
		s.mu.Unlock()
		if h != nil {
			return h
		}
	}
	writeErr(w, http.StatusNotFound, "unknown handle")
	return nil
}

// checkFile: 404 without metadata or for an unknown file, 403 for a file type that isn't allowed.
func (s *server) checkFile(w http.ResponseWriter, h *handle, index int) bool {
	if !h.t.HasMetadata() {
		writeErr(w, http.StatusNotFound, "no metadata yet")
		return false
	}
	if index < 0 || index >= h.t.NumFiles() {
		writeErr(w, http.StatusNotFound, "unknown file")
		return false
	}
	if !fileAllowed(h.t.FilePath(index), s.allowed) {
		writeErr(w, http.StatusForbidden, "file type not allowed")
		return false
	}
	return true
}

// engineErr maps an engine error (the engine checks the file again) to a status.
func engineErr(w http.ResponseWriter, err error) {
	msg := err.Error()
	switch {
	case strings.Contains(msg, "not allowed"):
		writeErr(w, http.StatusForbidden, msg)
	case strings.Contains(msg, "client closed"):
		writeErr(w, http.StatusServiceUnavailable, msg)
	case strings.Contains(msg, "closed"), strings.Contains(msg, "no metadata"), strings.Contains(msg, "no file"):
		writeErr(w, http.StatusNotFound, msg)
	default:
		writeErr(w, http.StatusBadRequest, msg)
	}
}

// ── Control API ──────────────────────────────────────────────────────────────

func (s *server) open(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Magnet   string   `json:"magnet"`
		Torrent  string   `json:"torrent"`
		Trackers []string `json:"trackers"`
	}
	if !readBody(w, r, &req) {
		return
	}
	var tb []byte
	if t := strings.TrimSpace(req.Torrent); t != "" {
		var err error
		if tb, err = base64.StdEncoding.DecodeString(t); err != nil {
			if tb, err = base64.RawStdEncoding.DecodeString(strings.TrimRight(t, "=")); err != nil {
				writeErr(w, http.StatusBadRequest, "torrent: bad base64")
				return
			}
		}
	}
	t, err := s.c.Open(req.Magnet, tb, strings.Join(req.Trackers, "\n"))
	if err != nil {
		if strings.Contains(err.Error(), "client closed") {
			writeErr(w, http.StatusServiceUnavailable, err.Error())
		} else {
			writeErr(w, http.StatusBadRequest, err.Error())
		}
		return
	}
	s.mu.Lock()
	s.nextHandle++
	h := &handle{id: s.nextHandle, t: t, preloads: map[int]bool{}}
	s.handles[h.id] = h
	s.mu.Unlock()
	writeJSON(w, obj{"handle": h.id, "info_hash": t.InfoHash(), "cache_entry": t.CacheEntry()})
}

type fileJSON struct {
	Index int    `json:"index"`
	Path  string `json:"path"`
	Size  int64  `json:"size"`
}

func (s *server) info(w http.ResponseWriter, r *http.Request) {
	h := s.handleOf(w, r)
	if h == nil {
		return
	}
	if v := r.URL.Query().Get("wait_ms"); v != "" {
		ms, err := strconv.ParseInt(v, 10, 64)
		if err != nil || ms < 0 {
			writeErr(w, http.StatusBadRequest, "bad wait_ms")
			return
		}
		ms = min(ms, maxWaitMs)
		deadline := time.Now().Add(time.Duration(ms) * time.Millisecond)
		// In slices, so a client that goes away doesn't leave the wait behind
		for r.Context().Err() == nil && !h.t.HasMetadata() {
			left := time.Until(deadline).Milliseconds()
			if left <= 0 {
				break
			}
			if h.t.WaitMetadata(min(left, 250)) {
				break
			}
		}
	}
	files := []fileJSON{}
	has := h.t.HasMetadata()
	if has {
		for i := 0; i < h.t.NumFiles(); i++ {
			files = append(files, fileJSON{Index: i, Path: h.t.FilePath(i), Size: h.t.FileSize(i)})
		}
	}
	writeJSON(w, obj{
		"info_hash":    h.t.InfoHash(),
		"name":         h.t.Name(),
		"has_metadata": has,
		"cache_entry":  h.t.CacheEntry(),
		"piece_length": h.t.PieceLength(),
		"files":        files,
	})
}

func (s *server) stats(w http.ResponseWriter, r *http.Request) {
	h := s.handleOf(w, r)
	if h == nil {
		return
	}
	st := h.t.Stats()
	out := obj{
		"has_metadata":        st.HasMetadata,
		"metadata_from":       st.MetadataFrom,
		"peers":               st.Peers,
		"seeds":               st.Seeds,
		"download_bps":        st.DownloadBytesPerSecond,
		"bytes_completed":     st.BytesCompleted,
		"total_bytes":         st.TotalBytes,
		"metadata_ms":         st.MetadataMs,
		"first_peer_ms":       st.FirstPeerMs,
		"first_data_ms":       st.FirstDataMs,
		"waiting_for_network": st.WaitingForNetwork,
		"problem":             st.Problem,
	}
	if v := r.URL.Query().Get("file"); v != "" {
		idx, err := strconv.Atoi(v)
		if err != nil {
			writeErr(w, http.StatusBadRequest, "bad file")
			return
		}
		// Before metadata every file reads as 0 bytes done
		if h.t.HasMetadata() && (idx < 0 || idx >= h.t.NumFiles()) {
			writeErr(w, http.StatusNotFound, "unknown file")
			return
		}
		out["file_bytes_completed"] = h.t.FileBytesCompleted(idx)
	}
	writeJSON(w, out)
}

func (s *server) preload(w http.ResponseWriter, r *http.Request) {
	h := s.handleOf(w, r)
	if h == nil {
		return
	}
	var req struct {
		File        *int  `json:"file"`
		Head        int64 `json:"head"`
		Tail        int64 `json:"tail"`
		ResumeAt    int64 `json:"resume_at"`
		ResumeBytes int64 `json:"resume_bytes"`
		Background  bool  `json:"background"`
	}
	if !readBody(w, r, &req) {
		return
	}
	if req.File == nil {
		writeErr(w, http.StatusBadRequest, "file is required")
		return
	}
	if !s.checkFile(w, h, *req.File) {
		return
	}
	p, err := h.t.Preload(*req.File, req.Head, req.Tail, req.ResumeAt, req.ResumeBytes, req.Background)
	if err != nil {
		engineErr(w, err)
		return
	}
	s.mu.Lock()
	if s.handles[h.id] != h { // closed meanwhile
		s.mu.Unlock()
		p.Cancel()
		writeErr(w, http.StatusNotFound, "unknown handle")
		return
	}
	s.nextPreload++
	id := s.nextPreload
	s.preloads[id] = &preloadEnt{p: p, h: h}
	h.preloads[id] = true
	s.mu.Unlock()
	writeJSON(w, obj{"preload": id})
}

func (s *server) preloadOf(w http.ResponseWriter, r *http.Request) (int, *preloadEnt) {
	id, err := strconv.Atoi(r.PathValue("id"))
	if err == nil {
		s.mu.Lock()
		p := s.preloads[id]
		s.mu.Unlock()
		if p != nil {
			return id, p
		}
	}
	writeErr(w, http.StatusNotFound, "unknown preload")
	return 0, nil
}

func (s *server) preloadStatus(w http.ResponseWriter, r *http.Request) {
	_, pe := s.preloadOf(w, r)
	if pe == nil {
		return
	}
	writeJSON(w, obj{"total": pe.p.TotalBytes(), "done": pe.p.DoneBytes(), "head": pe.p.HeadBytes(), "finished": pe.p.Done()})
}

func (s *server) preloadCancel(w http.ResponseWriter, r *http.Request) {
	id, pe := s.preloadOf(w, r)
	if pe == nil {
		return
	}
	s.mu.Lock()
	delete(s.preloads, id)
	delete(pe.h.preloads, id)
	s.mu.Unlock()
	pe.p.Cancel()
	writeJSON(w, obj{})
}

func (s *server) readahead(w http.ResponseWriter, r *http.Request) {
	h := s.handleOf(w, r)
	if h == nil {
		return
	}
	var req struct {
		Bytes int64 `json:"bytes"`
	}
	if !readBody(w, r, &req) {
		return
	}
	if req.Bytes <= 0 {
		writeErr(w, http.StatusBadRequest, "bytes must be > 0")
		return
	}
	h.readahead.Store(req.Bytes)
	for _, st := range s.streamsOf(h.id) {
		st.reader.SetReadahead(req.Bytes)
	}
	writeJSON(w, obj{})
}

func (s *server) reannounce(w http.ResponseWriter, r *http.Request) {
	h := s.handleOf(w, r)
	if h == nil {
		return
	}
	h.t.Reannounce()
	writeJSON(w, obj{})
}

func (s *server) closeHandle(w http.ResponseWriter, r *http.Request) {
	h := s.handleOf(w, r)
	if h == nil {
		return
	}
	var req struct {
		Delete bool `json:"delete"`
	}
	if !readBody(w, r, &req) {
		return
	}
	s.mu.Lock()
	if s.handles[h.id] != h {
		s.mu.Unlock()
		writeErr(w, http.StatusNotFound, "unknown handle")
		return
	}
	delete(s.handles, h.id)
	var preloads []*torrentengine.Preload
	for id := range h.preloads {
		if pe := s.preloads[id]; pe != nil {
			preloads = append(preloads, pe.p)
		}
		delete(s.preloads, id)
	}
	h.preloads = map[int]bool{}
	var streams []*stream
	for _, st := range s.streams {
		if st.handle == h.id {
			streams = append(streams, st)
		}
	}
	s.mu.Unlock()
	for _, st := range streams {
		st.stop()
	}
	for _, p := range preloads {
		p.Cancel()
	}
	h.t.Close(req.Delete)
	writeJSON(w, obj{})
}

func (s *server) status(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	n := len(s.handles)
	s.mu.Unlock()
	writeJSON(w, obj{
		"running":         s.c.Running(),
		"problem":         s.c.Problem(),
		"network_allowed": s.c.NetworkAllowed(),
		"open_handles":    n,
	})
}

func (s *server) network(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Allowed *bool  `json:"allowed"`
		Bind    string `json:"bind"`
	}
	if !readBody(w, r, &req) {
		return
	}
	if req.Allowed == nil {
		writeErr(w, http.StatusBadRequest, "allowed is required")
		return
	}
	s.c.SetNetwork(*req.Allowed, req.Bind)
	writeJSON(w, obj{})
}

func (s *server) uploadLimit(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Kbps int `json:"kbps"`
	}
	if !readBody(w, r, &req) {
		return
	}
	s.c.SetUploadLimit(req.Kbps)
	writeJSON(w, obj{})
}

func (s *server) saveState(w http.ResponseWriter, r *http.Request) {
	s.c.SaveState()
	writeJSON(w, obj{})
}

func (s *server) shutdownReq(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, obj{})
	_ = http.NewResponseController(w).Flush()
	s.requestShutdown()
}

// ── Extension filter (the engine enforces it again; this only picks 403 over 404) ──

// parseExtensions and fileAllowed mirror torrentengine/plan.go.
func parseExtensions(list string) map[string]bool {
	var out map[string]bool
	for _, e := range strings.FieldsFunc(list, func(r rune) bool { return r == ',' || r == ' ' || r == '\n' }) {
		e = strings.ToLower(strings.TrimPrefix(strings.TrimSpace(e), "."))
		if e == "" {
			continue
		}
		if out == nil {
			out = map[string]bool{}
		}
		out[e] = true
	}
	return out
}

func fileAllowed(filePath string, allowed map[string]bool) bool {
	if allowed == nil {
		return true
	}
	ext := strings.ToLower(strings.TrimPrefix(path.Ext(strings.ReplaceAll(filePath, "\\", "/")), "."))
	return ext != "" && allowed[ext]
}
