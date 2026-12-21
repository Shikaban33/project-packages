package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/bencode"
	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"

	"torrentengine/torrentengine"
)

// A local swarm on 127.0.0.1, as in torrentengine/engine_test.go: one seeding
// library client (DHT off) and a tiny HTTP tracker that hands out its address,
// so the engine behind the server finds it through its public API. Nothing
// leaves loopback: the engine is bound to 127.0.0.1.

const testPieceLen = 32 << 10

type swarm struct {
	torrent []byte // .torrent file
	hash    metainfo.Hash
	data    map[string][]byte
	tracker string // announce URL
}

func newSwarm(t *testing.T) *swarm {
	t.Helper()
	dir := t.TempDir()
	files := []struct {
		name string
		size int
	}{
		{"e01.mkv", 5*testPieceLen + 1000},
		{"e01.nfo.exe", 3000},
		{"e02.mkv", 4*testPieceLen + 77},
		{"extras.rar", 2 * testPieceLen},
	}
	s := &swarm{data: map[string][]byte{}}
	root := filepath.Join(dir, "pack")
	if err := os.MkdirAll(root, 0o700); err != nil {
		t.Fatal(err)
	}
	for _, f := range files {
		b := make([]byte, f.size)
		rand.Read(b)
		s.data[f.name] = b
		if err := os.WriteFile(filepath.Join(root, f.name), b, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	info := metainfo.Info{PieceLength: testPieceLen, Name: "pack"}
	if err := info.BuildFromFilePath(root); err != nil {
		t.Fatal(err)
	}
	infoBytes, err := bencode.Marshal(info)
	if err != nil {
		t.Fatal(err)
	}
	mi := metainfo.MetaInfo{InfoBytes: infoBytes}
	var buf bytes.Buffer
	if err := mi.Write(&buf); err != nil {
		t.Fatal(err)
	}
	s.torrent = buf.Bytes()
	s.hash = mi.HashInfoBytes()

	cfg := torrent.NewDefaultClientConfig()
	cfg.DataDir = dir
	cfg.DefaultStorage = storage.NewFileWithCompletion(dir, storage.NewMapPieceCompletion())
	cfg.Seed = true
	cfg.NoDHT = true
	cfg.NoDefaultPortForwarding = true
	cfg.DisableIPv6 = true
	cfg.ListenPort = 0
	cfg.ListenHost = func(string) string { return "127.0.0.1" }
	cl, err := torrent.NewClient(cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { cl.Close() })
	tt, err := cl.AddTorrent(&mi)
	if err != nil {
		t.Fatal(err)
	}
	if err := tt.VerifyData(); err != nil {
		t.Fatal(err)
	}
	if tt.BytesMissing() != 0 {
		t.Fatalf("seeder is missing %d bytes", tt.BytesMissing())
	}
	var compact []byte
	for _, a := range cl.ListenAddrs() {
		if ta, ok := a.(*net.TCPAddr); ok && ta.IP.To4() != nil {
			compact = append(compact, ta.IP.To4()...)
			compact = binary.BigEndian.AppendUint16(compact, uint16(ta.Port))
		}
	}
	if len(compact) == 0 {
		t.Fatal("seeder has no TCP address")
	}
	body, err := bencode.Marshal(map[string]any{"interval": 60, "peers": string(compact)})
	if err != nil {
		t.Fatal(err)
	}
	tr := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write(body)
	}))
	t.Cleanup(tr.Close)
	s.tracker = tr.URL + "/announce"
	return s
}

// testServer is the server's handler on a loopback httptest server, with an engine bound to 127.0.0.1.
type testServer struct {
	s    *server
	base string // http://127.0.0.1:port/<token>
	root string // http://127.0.0.1:port
}

func newTestServer(t *testing.T) *testServer {
	t.Helper()
	dir := t.TempDir()
	cfg := torrentengine.NewConfig()
	cfg.DataDir = filepath.Join(dir, "streams")
	cfg.MetaDir = filepath.Join(dir, "meta")
	cfg.StateDir = filepath.Join(dir, "state")
	cfg.AllowedExtensions = "mkv,mp4"
	cfg.BindAddresses = "127.0.0.1" // tests never leave loopback
	c, err := torrentengine.NewClient(cfg)
	if err != nil {
		t.Fatal(err)
	}
	token, err := newToken()
	if err != nil {
		t.Fatal(err)
	}
	s := newServer(c, cfg.AllowedExtensions, token)
	hs := httptest.NewServer(s.handler())
	t.Cleanup(func() {
		s.beginClose()
		hs.Close()
		c.Close()
	})
	return &testServer{s: s, base: hs.URL + "/" + token, root: hs.URL}
}

var httpc = &http.Client{Timeout: 60 * time.Second}

// call does a request and decodes the JSON answer; it returns the status.
func call(t *testing.T, method, url string, body any, out any) int {
	t.Helper()
	var rd io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		rd = bytes.NewReader(b)
	}
	req, err := http.NewRequest(method, url, rd)
	if err != nil {
		t.Fatal(err)
	}
	resp, err := httpc.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	if ct := resp.Header.Get("Content-Type"); ct != "application/json" {
		t.Fatalf("%s %s: Content-Type %q, body %q", method, url, ct, b)
	}
	if out != nil {
		if err := json.Unmarshal(b, out); err != nil {
			t.Fatalf("%s %s: %v in %q", method, url, err, b)
		}
	}
	return resp.StatusCode
}

func mustCall(t *testing.T, method, url string, body any, out any) {
	t.Helper()
	if code := call(t, method, url, body, out); code != 200 {
		t.Fatalf("%s %s: status %d", method, url, code)
	}
}

type infoResp struct {
	InfoHash    string     `json:"info_hash"`
	Name        string     `json:"name"`
	HasMetadata bool       `json:"has_metadata"`
	CacheEntry  string     `json:"cache_entry"`
	PieceLength int64      `json:"piece_length"`
	Files       []fileJSON `json:"files"`
}

type openResp struct {
	Handle     int    `json:"handle"`
	InfoHash   string `json:"info_hash"`
	CacheEntry string `json:"cache_entry"`
}

func (ts *testServer) open(t *testing.T, body map[string]any) openResp {
	t.Helper()
	var o openResp
	mustCall(t, "POST", ts.base+"/open", body, &o)
	return o
}

func fileIdx(t *testing.T, info infoResp, name string) int {
	t.Helper()
	for _, f := range info.Files {
		if strings.HasSuffix(f.Path, "/"+name) {
			return f.Index
		}
	}
	t.Fatalf("no file %s in %+v", name, info.Files)
	return -1
}

func get(t *testing.T, method, url string, hdr map[string]string) (*http.Response, []byte) {
	t.Helper()
	req, err := http.NewRequest(method, url, nil)
	if err != nil {
		t.Fatal(err)
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	resp, err := httpc.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatalf("%s %s: body: %v", method, url, err)
	}
	return resp, b
}

func TestTokenCheck(t *testing.T) {
	ts := newTestServer(t)
	for _, p := range []string{"/status", "/" + strings.Repeat("0", 32) + "/status", "/", "/x"} {
		var e map[string]string
		if code := call(t, "GET", ts.root+p, nil, &e); code != 404 || e["error"] == "" {
			t.Fatalf("%s: %d %v", p, code, e)
		}
	}
	// The token alone without a slash after it is not a path of the API either
	if code := call(t, "GET", ts.base, nil, nil); code != 404 {
		t.Fatalf("bare token: %d", code)
	}
	var st map[string]any
	mustCall(t, "GET", ts.base+"/status", nil, &st)
	for _, k := range []string{"running", "problem", "network_allowed", "open_handles"} {
		if _, ok := st[k]; !ok {
			t.Fatalf("status lacks %s: %v", k, st)
		}
	}
	if st["running"] != true || st["network_allowed"] != true || st["open_handles"] != 0.0 {
		t.Fatalf("status: %v", st)
	}
	// Unknown route and wrong method under a good token: JSON 404
	if code := call(t, "GET", ts.base+"/nope", nil, nil); code != 404 {
		t.Fatalf("unknown route: %d", code)
	}
	if code := call(t, "DELETE", ts.base+"/status", nil, nil); code != 404 {
		t.Fatalf("wrong method: %d", code)
	}
}

func TestBadRequests(t *testing.T) {
	ts := newTestServer(t)
	var e map[string]string
	if code := call(t, "POST", ts.base+"/open", map[string]any{}, &e); code != 400 {
		t.Fatalf("open nothing: %d %v", code, e)
	}
	if code := call(t, "POST", ts.base+"/open", map[string]any{"magnet": "magnet:?xt=urn:btih:zz"}, nil); code != 400 {
		t.Fatalf("bad magnet: %d", code)
	}
	if code := call(t, "POST", ts.base+"/open", map[string]any{"torrent": "!!!"}, nil); code != 400 {
		t.Fatalf("bad base64: %d", code)
	}
	req, _ := http.NewRequest("POST", ts.base+"/open", strings.NewReader("{"))
	resp, err := httpc.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 400 {
		t.Fatalf("bad JSON: %d", resp.StatusCode)
	}
	for _, p := range []string{"/t/1", "/t/x/stats", "/p/1"} {
		if code := call(t, "GET", ts.base+p, nil, nil); code != 404 {
			t.Fatalf("%s: %d", p, code)
		}
	}
	if code := call(t, "POST", ts.base+"/t/1/close", nil, nil); code != 404 {
		t.Fatalf("close unknown: %d", code)
	}
	if code := call(t, "POST", ts.base+"/network", map[string]any{}, nil); code != 400 {
		t.Fatalf("network without allowed: %d", code)
	}
	mustCall(t, "POST", ts.base+"/upload-limit", map[string]any{"kbps": 100}, nil)
	mustCall(t, "POST", ts.base+"/save-state", nil, nil)
}

// The whole flow: open with .torrent bytes, info, stats, preload, streams with Range/HEAD/416, 403, close.
func TestOpenInfoStatsPreloadStreamClose(t *testing.T) {
	sw := newSwarm(t)
	ts := newTestServer(t)
	o := ts.open(t, map[string]any{
		"torrent":  base64.StdEncoding.EncodeToString(sw.torrent),
		"trackers": []string{sw.tracker},
	})
	if o.Handle <= 0 || o.InfoHash != sw.hash.HexString() || o.CacheEntry != sw.hash.HexString()+".go" {
		t.Fatalf("open: %+v", o)
	}
	h := fmt.Sprintf("%s/t/%d", ts.base, o.Handle)

	var info infoResp
	mustCall(t, "GET", h+"?wait_ms=5000", nil, &info)
	if !info.HasMetadata || info.Name != "pack" || len(info.Files) != 4 || info.PieceLength != testPieceLen ||
		info.InfoHash != o.InfoHash || info.CacheEntry != o.CacheEntry {
		t.Fatalf("info: %+v", info)
	}
	e01 := fileIdx(t, info, "e01.mkv")
	exe := fileIdx(t, info, "e01.nfo.exe")
	e02 := fileIdx(t, info, "e02.mkv")
	if f := info.Files[e01]; f.Path != "pack/e01.mkv" || f.Size != int64(len(sw.data["e01.mkv"])) {
		t.Fatalf("file: %+v", f)
	}

	var stats map[string]any
	mustCall(t, "GET", h+"/stats", nil, &stats)
	for _, k := range []string{"has_metadata", "metadata_from", "peers", "seeds", "download_bps", "bytes_completed",
		"total_bytes", "metadata_ms", "first_peer_ms", "first_data_ms", "waiting_for_network", "problem"} {
		if _, ok := stats[k]; !ok {
			t.Fatalf("stats lacks %s: %v", k, stats)
		}
	}
	if _, ok := stats["file_bytes_completed"]; ok {
		t.Fatal("file_bytes_completed without ?file")
	}
	if stats["metadata_from"] != "torrent" || stats["has_metadata"] != true {
		t.Fatalf("stats: %v", stats)
	}
	if code := call(t, "GET", h+"/stats?file=99", nil, nil); code != 404 {
		t.Fatalf("stats unknown file: %d", code)
	}

	// Preload all of e02 (urgent) and wait for it
	var pre map[string]int
	mustCall(t, "POST", h+"/preload", map[string]any{"file": e02, "head": 1 << 30}, &pre)
	pid := pre["preload"]
	if pid <= 0 {
		t.Fatalf("preload: %v", pre)
	}
	deadline := time.Now().Add(30 * time.Second)
	for {
		var p struct {
			Total, Done, Head int64
			Finished          bool
		}
		mustCall(t, "GET", fmt.Sprintf("%s/p/%d", ts.base, pid), nil, &p)
		if p.Total != int64(len(sw.data["e02.mkv"])) {
			t.Fatalf("preload total: %+v", p)
		}
		if p.Finished {
			if p.Done != p.Total || p.Head != p.Total {
				t.Fatalf("preload: %+v", p)
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("preload stuck: %+v", p)
		}
		time.Sleep(50 * time.Millisecond)
	}
	// An urgent preload finishes on responsive reads; file_bytes_completed
	// counts hash-checked pieces only, so the last check may still be running
	var fs map[string]any
	for deadline := time.Now().Add(10 * time.Second); ; {
		mustCall(t, "GET", fmt.Sprintf("%s/stats?file=%d", h, e02), nil, &fs)
		if fs["file_bytes_completed"] == float64(len(sw.data["e02.mkv"])) {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("file_bytes_completed: %v", fs)
		}
		time.Sleep(50 * time.Millisecond)
	}
	mustCall(t, "POST", fmt.Sprintf("%s/p/%d/cancel", ts.base, pid), nil, nil)
	if code := call(t, "GET", fmt.Sprintf("%s/p/%d", ts.base, pid), nil, nil); code != 404 {
		t.Fatalf("cancelled preload still known: %d", code)
	}
	// A background preload is accepted too
	mustCall(t, "POST", h+"/preload", map[string]any{"file": e01, "head": 1000, "tail": 1000, "background": true}, &pre)

	mustCall(t, "POST", h+"/readahead", map[string]any{"bytes": 1 << 20}, nil)
	if code := call(t, "POST", h+"/readahead", map[string]any{"bytes": 0}, nil); code != 400 {
		t.Fatalf("readahead 0: %d", code)
	}
	mustCall(t, "POST", h+"/reannounce", nil, nil)

	// Streams
	want := sw.data["e01.mkv"]
	size := int64(len(want))
	surl := fmt.Sprintf("%s/stream/%d/%d/%s", ts.base, o.Handle, e01, "e01%20%5Bx%5D.mkv")
	resp, body := get(t, "GET", surl, nil)
	if resp.StatusCode != 200 || !bytes.Equal(body, want) {
		t.Fatalf("full GET: %d, %d bytes (want %d)", resp.StatusCode, len(body), len(want))
	}
	if resp.Header.Get("Content-Type") != "video/x-matroska" || resp.Header.Get("Accept-Ranges") != "bytes" ||
		resp.ContentLength != size {
		t.Fatalf("full GET headers: %v", resp.Header)
	}
	cases := []struct {
		rng        string
		start, end int64
	}{
		{"bytes=100-199", 100, 199},
		{"bytes=40000-", 40000, size - 1},
		{"bytes=-50", size - 50, size - 1},
		{"bytes=10-99999999", 10, size - 1},
	}
	for _, c := range cases {
		resp, body := get(t, "GET", surl, map[string]string{"Range": c.rng})
		cr := fmt.Sprintf("bytes %d-%d/%d", c.start, c.end, size)
		if resp.StatusCode != 206 || resp.Header.Get("Content-Range") != cr || !bytes.Equal(body, want[c.start:c.end+1]) {
			t.Fatalf("%s: %d %q, %d bytes", c.rng, resp.StatusCode, resp.Header.Get("Content-Range"), len(body))
		}
	}
	for _, bad := range []string{fmt.Sprintf("bytes=%d-", size), "bytes=5-2", "bytes=0-1,5-6", "items=0-1", "bytes=-0"} {
		resp, _ := get(t, "GET", surl, map[string]string{"Range": bad})
		if resp.StatusCode != 416 || resp.Header.Get("Content-Range") != fmt.Sprintf("bytes */%d", size) {
			t.Fatalf("%s: %d %v", bad, resp.StatusCode, resp.Header)
		}
	}
	resp, body = get(t, "HEAD", surl, map[string]string{"Range": "bytes=10-19"})
	if resp.StatusCode != 206 || resp.ContentLength != 10 || len(body) != 0 || resp.Header.Get("Content-Type") != "video/x-matroska" {
		t.Fatalf("HEAD: %d %d %v", resp.StatusCode, resp.ContentLength, resp.Header)
	}
	resp, _ = get(t, "HEAD", surl, nil)
	if resp.StatusCode != 200 || resp.ContentLength != size {
		t.Fatalf("HEAD full: %d %d", resp.StatusCode, resp.ContentLength)
	}

	// Not allowed: 403 for stream and preload; unknown file or handle: 404
	resp, _ = get(t, "GET", fmt.Sprintf("%s/stream/%d/%d/e01.nfo.exe", ts.base, o.Handle, exe), nil)
	if resp.StatusCode != 403 {
		t.Fatalf("exe stream: %d", resp.StatusCode)
	}
	if code := call(t, "POST", h+"/preload", map[string]any{"file": exe, "head": 100}, nil); code != 403 {
		t.Fatalf("exe preload: %d", code)
	}
	resp, _ = get(t, "GET", fmt.Sprintf("%s/stream/%d/99/x.mkv", ts.base, o.Handle), nil)
	if resp.StatusCode != 404 {
		t.Fatalf("unknown file: %d", resp.StatusCode)
	}
	resp, _ = get(t, "GET", fmt.Sprintf("%s/stream/999/%d/x.mkv", ts.base, e01), nil)
	if resp.StatusCode != 404 {
		t.Fatalf("unknown handle: %d", resp.StatusCode)
	}

	// A second handle on the same torrent; closing one leaves the other working
	o2 := ts.open(t, map[string]any{"magnet": "magnet:?xt=urn:btih:" + sw.hash.HexString()})
	if o2.Handle == o.Handle || o2.InfoHash != o.InfoHash {
		t.Fatalf("second open: %+v", o2)
	}
	var st map[string]any
	mustCall(t, "GET", ts.base+"/status", nil, &st)
	if st["open_handles"] != 2.0 {
		t.Fatalf("status: %v", st)
	}
	mustCall(t, "POST", h+"/close", map[string]any{"delete": false}, nil)
	if code := call(t, "GET", h, nil, nil); code != 404 {
		t.Fatalf("closed handle info: %d", code)
	}
	if code := call(t, "POST", h+"/close", nil, nil); code != 404 {
		t.Fatalf("double close: %d", code)
	}
	resp, body = get(t, "GET", fmt.Sprintf("%s/stream/%d/%d/e01.mkv", ts.base, o2.Handle, e01), map[string]string{"Range": "bytes=0-9"})
	if resp.StatusCode != 206 || !bytes.Equal(body, want[:10]) {
		t.Fatalf("stream on the second handle: %d", resp.StatusCode)
	}
	mustCall(t, "POST", fmt.Sprintf("%s/t/%d/close", ts.base, o2.Handle), map[string]any{"delete": true}, nil)
	mustCall(t, "GET", ts.base+"/status", nil, &st)
	if st["open_handles"] != 0.0 {
		t.Fatalf("status after close: %v", st)
	}
}

// A magnet without metadata: info with wait_ms returns once the metadata came from the peer.
func TestInfoWaitsForMetadata(t *testing.T) {
	sw := newSwarm(t)
	ts := newTestServer(t)
	o := ts.open(t, map[string]any{"magnet": "magnet:?xt=urn:btih:" + sw.hash.HexString() + "&dn=x", "trackers": []string{sw.tracker}})
	var info infoResp
	start := time.Now()
	mustCall(t, "GET", fmt.Sprintf("%s/t/%d?wait_ms=30000", ts.base, o.Handle), nil, &info)
	if !info.HasMetadata || len(info.Files) != 4 || info.Name != "pack" {
		t.Fatalf("info after %v: %+v", time.Since(start), info)
	}
	var stats map[string]any
	mustCall(t, "GET", fmt.Sprintf("%s/t/%d/stats", ts.base, o.Handle), nil, &stats)
	if stats["metadata_from"] != "peers" {
		t.Fatalf("stats: %v", stats)
	}
}

// Without metadata: files empty, a stream is 404, a short wait returns in time.
func TestNoMetadata(t *testing.T) {
	ts := newTestServer(t)
	hash := strings.Repeat("ab", 20)
	o := ts.open(t, map[string]any{"magnet": "magnet:?xt=urn:btih:" + hash})
	var info infoResp
	start := time.Now()
	mustCall(t, "GET", fmt.Sprintf("%s/t/%d?wait_ms=300", ts.base, o.Handle), nil, &info)
	if el := time.Since(start); el < 250*time.Millisecond || el > 5*time.Second {
		t.Fatalf("wait took %v", el)
	}
	if info.HasMetadata || info.Files == nil || len(info.Files) != 0 || info.PieceLength != 0 {
		t.Fatalf("info: %+v", info)
	}
	resp, _ := get(t, "GET", fmt.Sprintf("%s/stream/%d/0/x.mkv", ts.base, o.Handle), nil)
	if resp.StatusCode != 404 {
		t.Fatalf("stream without metadata: %d", resp.StatusCode)
	}
	if code := call(t, "POST", fmt.Sprintf("%s/t/%d/preload", ts.base, o.Handle), map[string]any{"file": 0}, nil); code != 404 {
		t.Fatalf("preload without metadata: %d", code)
	}
	var fs map[string]any
	mustCall(t, "GET", fmt.Sprintf("%s/t/%d/stats?file=0", ts.base, o.Handle), nil, &fs)
	if fs["file_bytes_completed"] != 0.0 {
		t.Fatalf("stats: %v", fs)
	}
}

// waitBodyEnd reads a response body to its end and fails if that takes longer than d.
func waitBodyEnd(t *testing.T, what string, body io.Reader, d time.Duration) int {
	t.Helper()
	done := make(chan int, 1)
	go func() {
		n, _ := io.Copy(io.Discard, body)
		done <- int(n)
	}()
	select {
	case n := <-done:
		return n
	case <-time.After(d):
		t.Fatalf("%s: still running after %v", what, d)
		return 0
	}
}

// A newer request for the same file ends the older one (the player seeked);
// closing the handle ends the rest. No peers here, so every read waits.
func TestNewerRequestEndsOlderAndCloseEndsStreams(t *testing.T) {
	sw := newSwarm(t)
	ts := newTestServer(t)
	o := ts.open(t, map[string]any{"torrent": base64.StdEncoding.EncodeToString(sw.torrent)}) // no tracker: no peers
	var info infoResp
	mustCall(t, "GET", fmt.Sprintf("%s/t/%d", ts.base, o.Handle), nil, &info)
	e01, e02 := fileIdx(t, info, "e01.mkv"), fileIdx(t, info, "e02.mkv")
	surl := func(f int) string { return fmt.Sprintf("%s/stream/%d/%d/f.mkv", ts.base, o.Handle, f) }

	first, err := httpc.Get(surl(e01))
	if err != nil {
		t.Fatal(err)
	}
	defer first.Body.Close()
	if first.StatusCode != 200 {
		t.Fatalf("first: %d", first.StatusCode)
	}
	// Another file's stream is not affected by e01's requests
	other, err := httpc.Get(surl(e02))
	if err != nil {
		t.Fatal(err)
	}
	defer other.Body.Close()
	// HEAD doesn't end anything
	if resp, _ := get(t, "HEAD", surl(e01), nil); resp.StatusCode != 200 {
		t.Fatalf("HEAD: %d", resp.StatusCode)
	}
	if n := len(ts.s.streamsOf(o.Handle)); n != 2 {
		t.Fatalf("%d streams running, want 2", n)
	}

	req, _ := http.NewRequest("GET", surl(e01), nil)
	req.Header.Set("Range", "bytes=1000-")
	second, err := httpc.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer second.Body.Close()
	if second.StatusCode != 206 {
		t.Fatalf("second: %d", second.StatusCode)
	}
	if n := waitBodyEnd(t, "the superseded request", first.Body, 5*time.Second); n != 0 {
		t.Fatalf("superseded request sent %d bytes", n)
	}
	if n := len(ts.s.streamsOf(o.Handle)); n != 2 {
		t.Fatalf("%d streams running after the seek, want 2", n)
	}

	mustCall(t, "POST", fmt.Sprintf("%s/t/%d/close", ts.base, o.Handle), nil, nil)
	waitBodyEnd(t, "the newer request after close", second.Body, 5*time.Second)
	waitBodyEnd(t, "the other file's request after close", other.Body, 5*time.Second)
	deadline := time.Now().Add(5 * time.Second)
	for len(ts.s.streamsOf(o.Handle)) != 0 {
		if time.Now().After(deadline) {
			t.Fatal("streams left after close")
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// ?client= splits the superseding rule: the app's player and an external
// player on the same file both keep streaming, while a newer request from the
// same client still ends that client's older one. No client is a value of its own.
func TestSupersedingIsPerClient(t *testing.T) {
	sw := newSwarm(t)
	ts := newTestServer(t)
	o := ts.open(t, map[string]any{"torrent": base64.StdEncoding.EncodeToString(sw.torrent)}) // no tracker: no peers
	var info infoResp
	mustCall(t, "GET", fmt.Sprintf("%s/t/%d", ts.base, o.Handle), nil, &info)
	e01 := fileIdx(t, info, "e01.mkv")
	surl := func(client string) string {
		u := fmt.Sprintf("%s/stream/%d/%d/f.mkv", ts.base, o.Handle, e01)
		if client != "" {
			u += "?client=" + client
		}
		return u
	}
	open := func(client, rng string) *http.Response {
		t.Helper()
		req, _ := http.NewRequest("GET", surl(client), nil)
		if rng != "" {
			req.Header.Set("Range", rng)
		}
		resp, err := httpc.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { resp.Body.Close() })
		if resp.StatusCode != 200 && resp.StatusCode != 206 {
			t.Fatalf("client %q: status %d", client, resp.StatusCode)
		}
		return resp
	}
	waitStreams := func(want int) {
		t.Helper()
		deadline := time.Now().Add(5 * time.Second)
		for len(ts.s.streamsOf(o.Handle)) != want {
			if time.Now().After(deadline) {
				t.Fatalf("%d streams running, want %d", len(ts.s.streamsOf(o.Handle)), want)
			}
			time.Sleep(20 * time.Millisecond)
		}
	}
	// The request serving a client now (nil: none)
	current := func(client string) *stream {
		ts.s.mu.Lock()
		defer ts.s.mu.Unlock()
		return ts.s.streams[streamKey(o.Handle, e01, client)]
	}
	a1 := open("a", "")
	waitStreams(1)
	sa1 := current("a")
	b1 := open("b", "")
	waitStreams(2)
	sb1 := current("b")
	none1 := open("", "")
	waitStreams(3)
	if sa1 == nil || sb1 == nil || current("") == nil || current("a") != sa1 {
		t.Fatal("client a's stream was ended by client b's or a no-client request")
	}

	// Same client again: only that client's older request ends
	a2 := open("a", "bytes=1000-")
	if n := waitBodyEnd(t, "client a's superseded request", a1.Body, 5*time.Second); n != 0 {
		t.Fatalf("superseded request sent %d bytes", n)
	}
	waitStreams(3)
	if current("b") != sb1 {
		t.Fatal("client b's stream was ended by client a's seek")
	}

	// No client supersedes only no client
	none2 := open("", "bytes=2000-")
	waitBodyEnd(t, "the superseded no-client request", none1.Body, 5*time.Second)
	waitStreams(3)
	if current("b") != sb1 || current("a") == sa1 || current("a") == nil {
		t.Fatal("a no-client request ended another client's stream")
	}

	mustCall(t, "POST", fmt.Sprintf("%s/t/%d/close", ts.base, o.Handle), nil, nil)
	for what, resp := range map[string]*http.Response{"a2": a2, "b1": b1, "none2": none2} {
		waitBodyEnd(t, what+" after close", resp.Body, 5*time.Second)
	}
	waitStreams(0)
}

// runServer starts run() as the binary would, with pipes for stdin and stdout.
func runServer(t *testing.T, args ...string) (hs handshake, stdin io.WriteCloser, exited <-chan int) {
	t.Helper()
	dir := t.TempDir()
	inR, inW := io.Pipe()
	outR, outW := io.Pipe()
	done := make(chan int, 1)
	finished := make(chan struct{})
	full := append([]string{"-data", filepath.Join(dir, "d"), "-meta", filepath.Join(dir, "m"), "-state", filepath.Join(dir, "s"),
		"-no-network"}, args...) // the gate closed: no socket but the API's
	go func() {
		code := run(full, inR, outW, io.Discard, nil)
		outW.Close()
		done <- code
		close(finished)
	}()
	t.Cleanup(func() {
		inW.Close()
		select {
		case <-finished:
		case <-time.After(10 * time.Second):
		}
	})
	line, err := bufio.NewReader(outR).ReadString('\n')
	if err != nil {
		t.Fatalf("handshake: %v", err)
	}
	if err := json.Unmarshal([]byte(line), &hs); err != nil {
		t.Fatalf("handshake %q: %v", line, err)
	}
	if hs.Port <= 0 || !regexp.MustCompile(`^[0-9a-f]{32}$`).MatchString(hs.Token) || hs.Version == "" {
		t.Fatalf("handshake: %q", line)
	}
	var keys map[string]any
	_ = json.Unmarshal([]byte(line), &keys)
	if len(keys) != 3 {
		t.Fatalf("handshake keys: %q", line)
	}
	// Nothing else on stdout
	go func() {
		rest, _ := io.ReadAll(outR)
		if len(rest) > 0 {
			t.Errorf("more on stdout: %q", rest)
		}
	}()
	return hs, inW, done
}

func waitExit(t *testing.T, exited <-chan int) {
	t.Helper()
	select {
	case code := <-exited:
		if code != 0 {
			t.Fatalf("exit code %d", code)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("server did not exit")
	}
}

func TestHandshakeAndStdinEOF(t *testing.T) {
	hs, stdin, exited := runServer(t)
	base := fmt.Sprintf("http://127.0.0.1:%d/%s", hs.Port, hs.Token)
	var st map[string]any
	mustCall(t, "GET", base+"/status", nil, &st)
	if st["network_allowed"] != false || st["running"] != false || st["open_handles"] != 0.0 {
		t.Fatalf("status: %v", st)
	}
	// The gate can be opened and closed again over the API (bound to loopback here)
	mustCall(t, "POST", base+"/network", map[string]any{"allowed": true, "bind": "127.0.0.1"}, nil)
	mustCall(t, "GET", base+"/status", nil, &st)
	if st["network_allowed"] != true || st["running"] != true {
		t.Fatalf("status after network: %v", st)
	}
	mustCall(t, "POST", base+"/network", map[string]any{"allowed": false}, nil)
	stdin.Close()
	waitExit(t, exited)
	if _, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", hs.Port), time.Second); err == nil {
		t.Fatal("still listening after exit")
	}
}

func TestShutdownEndpoint(t *testing.T) {
	hs, _, exited := runServer(t, "-no-stdin-watch", "-extensions", "*")
	base := fmt.Sprintf("http://127.0.0.1:%d/%s", hs.Port, hs.Token)
	var o openResp
	mustCall(t, "POST", base+"/open", map[string]any{"magnet": "magnet:?xt=urn:btih:" + strings.Repeat("cd", 20)}, &o)
	mustCall(t, "POST", base+"/shutdown", nil, nil)
	waitExit(t, exited)
}

func TestStdinWatchOff(t *testing.T) {
	hs, stdin, exited := runServer(t, "-no-stdin-watch")
	stdin.Close()
	select {
	case <-exited:
		t.Fatal("exited on stdin EOF with -no-stdin-watch")
	case <-time.After(500 * time.Millisecond):
	}
	mustCall(t, "POST", fmt.Sprintf("http://127.0.0.1:%d/%s/shutdown", hs.Port, hs.Token), nil, nil)
	waitExit(t, exited)
}

func TestFlags(t *testing.T) {
	if code := run([]string{}, strings.NewReader(""), io.Discard, io.Discard, nil); code != 2 {
		t.Fatalf("no -data: %d", code)
	}
	if code := run([]string{"-bogus"}, strings.NewReader(""), io.Discard, io.Discard, nil); code != 2 {
		t.Fatalf("bad flag: %d", code)
	}
	if extensionsFlag("*") != "" || extensionsFlag(" mkv,mp4 ") != "mkv,mp4" {
		t.Fatal("extensionsFlag")
	}
}

func TestParseByteRange(t *testing.T) {
	ok := func(h string, size, s, e int64) {
		t.Helper()
		r, good := parseByteRange([]string{h}, size)
		if !good || r.start != s || r.end != e || !r.partial {
			t.Fatalf("%q/%d: %+v %v", h, size, r, good)
		}
	}
	bad := func(h string, size int64) {
		t.Helper()
		if r, good := parseByteRange([]string{h}, size); good {
			t.Fatalf("%q/%d: %+v", h, size, r)
		}
	}
	ok("bytes=0-0", 10, 0, 0)
	ok("bytes=5-", 10, 5, 9)
	ok("bytes=-3", 10, 7, 9)
	ok("bytes=-30", 10, 0, 9)
	ok(" bytes=2-100 ", 10, 2, 9)
	bad("bytes=10-", 10)
	bad("bytes=-", 10)
	bad("bytes=0-", 0)
	bad("bytes=1-2,4-5", 10)
	bad("bytes=a-b", 10)
	if r, good := parseByteRange(nil, 10); !good || r.partial || r.start != 0 || r.end != 9 {
		t.Fatalf("no header: %+v", r)
	}
	if _, good := parseByteRange([]string{"bytes=0-1", "bytes=2-3"}, 10); good {
		t.Fatal("two Range headers")
	}
	if mimeTypeOf("a/b.MKV") != "video/x-matroska" || mimeTypeOf("x") != "application/octet-stream" {
		t.Fatal("mimeTypeOf")
	}
}
