package main

import (
	"context"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"torrentengine/torrentengine"
)

const (
	streamChunk   = 256 << 10
	readTimeoutMs = 1000
)

// stream is one GET on a file that is sending its body. A newer request for
// the same handle and file from the same client (the "client" query value;
// none is a value of its own) stops it (the player seeked), like the Kotlin
// StreamServer, so an abandoned connection doesn't keep asking for pieces.
// Different clients (the app's player and an external one) stream side by side.
type stream struct {
	handle int
	reader *torrentengine.Reader
	cancel context.CancelFunc
	rc     *http.ResponseController

	mu   sync.Mutex
	done bool // the handler returned: rc must not be touched any more
}

// stop ends the stream: its reads return, and a write blocked on a player
// that stopped reading fails at once.
func (st *stream) stop() {
	st.cancel()
	st.reader.Close()
	st.mu.Lock()
	if !st.done {
		_ = st.rc.SetWriteDeadline(time.Now())
	}
	st.mu.Unlock()
}

func (s *server) streamsOf(handleID int) []*stream {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []*stream
	for _, st := range s.streams {
		if st.handle == handleID {
			out = append(out, st)
		}
	}
	return out
}

// streamKey groups the requests that supersede each other: same handle, same
// file, same client. A missing ?client= and ?client= are the same (empty) value.
func streamKey(handleID, index int, client string) string {
	return fmt.Sprintf("%d/%d/%q", handleID, index, client)
}

// GET|HEAD /stream/{h}/{file}/{name}[?client=<id>]
func (s *server) stream(w http.ResponseWriter, r *http.Request) {
	h := s.handleOf(w, r)
	if h == nil {
		return
	}
	index, err := strconv.Atoi(r.PathValue("file"))
	if err != nil {
		writeErr(w, http.StatusNotFound, "unknown file")
		return
	}
	if !s.checkFile(w, h, index) {
		return
	}
	size := h.t.FileSize(index)
	rng, ok := parseByteRange(r.Header.Values("Range"), size)
	if !ok {
		hd := w.Header()
		hd.Set("Content-Range", fmt.Sprintf("bytes */%d", size))
		hd.Set("Accept-Ranges", "bytes")
		hd.Set("Content-Length", "0")
		hd.Set("Cache-Control", "no-store")
		w.WriteHeader(http.StatusRequestedRangeNotSatisfiable)
		return
	}
	// Set before any write, so nothing sniffs the body
	hd := w.Header()
	hd.Set("Content-Type", mimeTypeOf(h.t.FilePath(index)))
	hd.Set("Accept-Ranges", "bytes")
	length := int64(0)
	if size > 0 {
		length = rng.end - rng.start + 1
	}
	hd.Set("Content-Length", strconv.FormatInt(length, 10))
	hd.Set("Cache-Control", "no-store")
	code := http.StatusOK
	if rng.partial {
		hd.Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", rng.start, rng.end, size))
		code = http.StatusPartialContent
	}
	if r.Method == http.MethodHead || size <= 0 {
		w.WriteHeader(code)
		return
	}

	reader, err := h.t.NewReader(index)
	if err != nil {
		engineErr(w, err)
		return
	}
	if ra := h.readahead.Load(); ra > 0 {
		reader.SetReadahead(ra)
	}
	ctx, cancel := context.WithCancel(r.Context())
	st := &stream{handle: h.id, reader: reader, cancel: cancel, rc: http.NewResponseController(w)}
	key := streamKey(h.id, index, r.URL.Query().Get("client"))
	s.mu.Lock()
	if s.handles[h.id] != h { // closed meanwhile
		s.mu.Unlock()
		cancel()
		reader.Close()
		writeErr(w, http.StatusNotFound, "unknown handle")
		return
	}
	old := s.streams[key]
	s.streams[key] = st
	s.mu.Unlock()
	if old != nil {
		old.stop() // a newer request from the same client (the player seeked) ends the older one
	}
	defer func() {
		s.mu.Lock()
		if s.streams[key] == st {
			delete(s.streams, key)
		}
		s.mu.Unlock()
		st.mu.Lock()
		st.done = true
		st.mu.Unlock()
		cancel()
		reader.Close()
	}()

	w.WriteHeader(code)
	_ = st.rc.Flush() // the header goes out at once; the body waits for the data
	buf := make([]byte, streamChunk)
	pos := rng.start
	for pos <= rng.end && ctx.Err() == nil {
		want := int(min(int64(len(buf)), rng.end-pos+1))
		n, err := reader.ReadAt(pos, buf, want, readTimeoutMs)
		if err != nil || n < 0 {
			return // closed (superseded, handle closed) or an early end
		}
		if n == 0 {
			continue // nothing arrived in time: wait again
		}
		if _, err := w.Write(buf[:n]); err != nil {
			return
		}
		pos += int64(n)
	}
}

// byteRange is the bytes start..end (inclusive) to send; partial when a Range header asked for them (206).
type byteRange struct {
	start, end int64
	partial    bool
}

var rangeHeader = regexp.MustCompile(`^bytes=(\d*)-(\d*)$`)

// parseByteRange is the Kotlin parseByteRange (Logic.kt): one "bytes=a-b",
// "bytes=a-" or "bytes=-n" range. ok=false (416) when malformed, several
// ranges, starting past the end, or an empty file asked for a range.
func parseByteRange(values []string, size int64) (byteRange, bool) {
	if len(values) == 0 {
		return byteRange{0, size - 1, false}, true
	}
	if len(values) > 1 {
		return byteRange{}, false
	}
	m := rangeHeader.FindStringSubmatch(strings.TrimSpace(values[0]))
	if m == nil {
		return byteRange{}, false
	}
	from, to := m[1], m[2]
	end := size - 1
	var start int64
	if from == "" {
		// "bytes=-N": the last N bytes
		n, err := strconv.ParseInt(to, 10, 64)
		if err != nil || n <= 0 {
			return byteRange{}, false
		}
		start = max(0, size-n)
	} else {
		var err error
		if start, err = strconv.ParseInt(from, 10, 64); err != nil {
			return byteRange{}, false
		}
		if to != "" {
			e, err := strconv.ParseInt(to, 10, 64)
			if err != nil {
				return byteRange{}, false
			}
			end = min(end, e)
		}
	}
	if start >= size || start > end {
		return byteRange{}, false
	}
	return byteRange{start, end, true}, true
}

// mimeTypeOf is the Kotlin mimeTypeOf (Logic.kt), plus 3gp and ogm.
func mimeTypeOf(name string) string {
	ext := ""
	if i := strings.LastIndexByte(name, '.'); i >= 0 {
		ext = strings.ToLower(name[i+1:])
	}
	switch ext {
	case "mkv":
		return "video/x-matroska"
	case "mp4", "m4v":
		return "video/mp4"
	case "webm":
		return "video/webm"
	case "avi":
		return "video/x-msvideo"
	case "mov":
		return "video/quicktime"
	case "ts", "m2ts", "mts":
		return "video/mp2t"
	case "mpg", "mpeg", "vob":
		return "video/mpeg"
	case "wmv":
		return "video/x-ms-wmv"
	case "flv":
		return "video/x-flv"
	case "3gp":
		return "video/3gpp"
	case "ogm":
		return "video/ogg"
	case "mp3":
		return "audio/mpeg"
	case "flac":
		return "audio/flac"
	case "m4a":
		return "audio/mp4"
	case "ogg", "oga":
		return "audio/ogg"
	case "opus":
		return "audio/opus"
	case "srt":
		return "application/x-subrip"
	case "vtt":
		return "text/vtt"
	case "ass", "ssa":
		return "text/x-ssa"
	}
	return "application/octet-stream"
}
