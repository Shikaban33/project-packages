package torrentengine

import (
	"bytes"
	"crypto/rand"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/bencode"
	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"
)

// A local swarm: one seeding library client on 127.0.0.1 and our engine. No
// outside network (DHT off on the seeder; our engine has no trackers to ask).

const testPieceLen = 32 << 10

type swarm struct {
	seeder    *torrent.Client
	torrent   []byte // .torrent file
	data      map[string][]byte
	seedAddrs []torrent.PeerInfo
}

// newSwarm builds a torrent "pack" with a video, a program right after it
// (sharing the video's last piece), a second video and an archive.
func newSwarm(t *testing.T) *swarm {
	t.Helper()
	dir := t.TempDir()
	files := []struct {
		name string
		size int
	}{
		{"e01.mkv", 5*testPieceLen + 1000},
		{"e01.nfo.exe", 3000}, // fits inside the boundary piece of e01.mkv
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
	// Fixed order (BuildFromFilePath sorts by path, which is the order above)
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
	s.seeder = cl
	for _, a := range cl.ListenAddrs() {
		if ta, ok := a.(*net.TCPAddr); ok {
			s.seedAddrs = append(s.seedAddrs, torrent.PeerInfo{Addr: ta, Trusted: true})
		}
	}
	if len(s.seedAddrs) == 0 {
		t.Fatal("seeder has no TCP address")
	}
	return s
}

func newTestClient(t *testing.T, mutate func(*Config)) (*Client, *Config) {
	t.Helper()
	dir := t.TempDir()
	cfg := NewConfig()
	cfg.DataDir = filepath.Join(dir, "streams")
	cfg.MetaDir = filepath.Join(dir, "meta")
	cfg.StateDir = filepath.Join(dir, "state")
	cfg.AllowedExtensions = "mkv,mp4"
	cfg.BindAddresses = "127.0.0.1" // tests never leave loopback
	if mutate != nil {
		mutate(cfg)
	}
	c, err := NewClient(cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(c.Close)
	return c, cfg
}

// connect points our torrent at the seeder (again after every engine restart).
func (s *swarm) connect(t *testing.T, tr *Torrent) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		tr.mu.Lock()
		cur := tr.cur
		tr.mu.Unlock()
		if cur != nil {
			cur.AddPeers(s.seedAddrs)
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("torrent never attached")
}

func readAll(t *testing.T, r *Reader, from, n int64) []byte {
	t.Helper()
	out := make([]byte, 0, n)
	buf := make([]byte, 20000)
	deadline := time.Now().Add(30 * time.Second)
	for int64(len(out)) < n {
		if time.Now().After(deadline) {
			t.Fatalf("read timed out at %d of %d", len(out), n)
		}
		want := int(n) - len(out)
		got, err := r.ReadAt(from+int64(len(out)), buf, want, 500)
		if err != nil {
			t.Fatal(err)
		}
		if got < 0 {
			break
		}
		out = append(out, buf[:got]...)
	}
	return out
}

func fileIndex(t *testing.T, tr *Torrent, name string) int {
	t.Helper()
	for i := 0; i < tr.NumFiles(); i++ {
		if strings.HasSuffix(tr.FilePath(i), "/"+name) {
			return i
		}
	}
	t.Fatalf("no file %s", name)
	return -1
}

func TestStreamReadSeekAndEof(t *testing.T) {
	s := newSwarm(t)
	c, cfg := newTestClient(t, nil)
	tr, err := c.Open("", s.torrent, "")
	if err != nil {
		t.Fatal(err)
	}
	if !tr.HasMetadata() || tr.NumFiles() != 4 || tr.Name() != "pack" {
		t.Fatalf("metadata: %v %d %q", tr.HasMetadata(), tr.NumFiles(), tr.Name())
	}
	if st := tr.Stats(); st.MetadataFrom != "torrent" || st.MetadataMs < 0 {
		t.Fatalf("stats: %+v", st)
	}
	s.connect(t, tr)
	idx := fileIndex(t, tr, "e01.mkv")
	want := s.data["e01.mkv"]
	if tr.FileSize(idx) != int64(len(want)) || tr.FilePath(idx) != "pack/e01.mkv" {
		t.Fatalf("file: %d %q", tr.FileSize(idx), tr.FilePath(idx))
	}
	r, err := tr.NewReader(idx)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	// A seek to the end first (what players do), then the start, then the middle
	tail := readAll(t, r, int64(len(want))-5000, 5000)
	if !bytes.Equal(tail, want[len(want)-5000:]) {
		t.Fatal("tail differs")
	}
	if got := readAll(t, r, 0, int64(len(want))); !bytes.Equal(got, want) {
		t.Fatal("file differs")
	}
	if got := readAll(t, r, 70000, 1234); !bytes.Equal(got, want[70000:71234]) {
		t.Fatal("middle differs")
	}
	// The end of the file is the end, not the next file's bytes
	buf := make([]byte, 100)
	if n, err := r.ReadAt(int64(len(want)), buf, 100, 100); n != -1 || err != nil {
		t.Fatalf("eof: %d %v", n, err)
	}
	if n, _ := r.ReadAt(int64(len(want))-10, buf, 100, 2000); n != 10 {
		t.Fatalf("read across the end: %d", n)
	}
	if st := tr.Stats(); st.FirstPeerMs < 0 || st.FirstDataMs < 0 || st.Peers < 1 {
		t.Fatalf("stats after reading: %+v", st)
	}

	// Safety: no file of the torrent exists on disk under its name; only the blob
	var names []string
	filepath.Walk(cfg.DataDir, func(p string, fi os.FileInfo, _ error) error {
		if fi != nil && !fi.IsDir() {
			rel, _ := filepath.Rel(cfg.DataDir, p)
			names = append(names, filepath.ToSlash(rel))
		}
		return nil
	})
	for _, n := range names {
		if n != tr.CacheEntry()+"/data" && n != tr.CacheEntry()+"/done" && n != tr.CacheEntry()+"/done.tmp" {
			t.Errorf("unexpected file in the cache: %s", n)
		}
	}
	if len(names) == 0 {
		t.Error("no blob written")
	}
}

// Safety: blocked files can't be read or preloaded, whatever the caller asks.
func TestBlockedFilesAreRefused(t *testing.T) {
	s := newSwarm(t)
	c, _ := newTestClient(t, nil)
	tr, err := c.Open("", s.torrent, "")
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"e01.nfo.exe", "extras.rar"} {
		idx := fileIndex(t, tr, name)
		if _, err := tr.NewReader(idx); err == nil {
			t.Errorf("reader on %s was allowed", name)
		}
		if _, err := tr.Preload(idx, 1000, 1000, 0, 0, false); err == nil {
			t.Errorf("preload of %s was allowed", name)
		}
		if _, err := tr.Preload(idx, 1000, 1000, 0, 0, true); err == nil {
			t.Errorf("background preload of %s was allowed", name)
		}
	}
	if _, err := tr.NewReader(99); err == nil {
		t.Error("reader on a missing file was allowed")
	}
}

// Nothing is fetched unless asked for: with a peer connected and no reader, no data arrives.
func TestNothingDownloadsWithoutAReader(t *testing.T) {
	s := newSwarm(t)
	c, _ := newTestClient(t, nil)
	tr, err := c.Open("", s.torrent, "")
	if err != nil {
		t.Fatal(err)
	}
	s.connect(t, tr)
	time.Sleep(1500 * time.Millisecond)
	if st := tr.Stats(); st.BytesCompleted != 0 || st.FirstDataMs >= 0 {
		t.Fatalf("data arrived unasked: %+v", st)
	}
	// Reading the first video fetches it but not the archive at the other end
	r, _ := tr.NewReader(fileIndex(t, tr, "e01.mkv"))
	defer r.Close()
	readAll(t, r, 0, int64(len(s.data["e01.mkv"])))
	time.Sleep(500 * time.Millisecond)
	if n := tr.FileBytesCompleted(fileIndex(t, tr, "extras.rar")); n != 0 {
		t.Fatalf("%d bytes of the archive were fetched", n)
	}
}

func TestPreloadHeadAndTail(t *testing.T) {
	s := newSwarm(t)
	c, _ := newTestClient(t, nil)
	tr, err := c.Open("", s.torrent, "")
	if err != nil {
		t.Fatal(err)
	}
	s.connect(t, tr)
	idx := fileIndex(t, tr, "e02.mkv")
	p, err := tr.Preload(idx, 40000, 30000, 0, 0, false)
	if err != nil {
		t.Fatal(err)
	}
	if p.TotalBytes() != 70000 {
		t.Fatalf("total %d", p.TotalBytes())
	}
	waitFor(t, "urgent preload", p.Done)
	if p.HeadBytes() != 40000 {
		t.Fatalf("head %d", p.HeadBytes())
	}
	p.Cancel()

	// Background (next episode): by piece priority
	idx1 := fileIndex(t, tr, "e01.mkv")
	bg, err := tr.Preload(idx1, 50000, 0, 0, 0, true)
	if err != nil {
		t.Fatal(err)
	}
	waitFor(t, "background preload", bg.Done)
	bg.Cancel()
	bg.Cancel() // twice is fine
}

// The VPN gate: closing it removes every socket; opening it resumes the same torrent and reader.
func TestNetworkGate(t *testing.T) {
	s := newSwarm(t)
	c, _ := newTestClient(t, nil)
	tr, err := c.Open("", s.torrent, "")
	if err != nil {
		t.Fatal(err)
	}
	s.connect(t, tr)
	idx := fileIndex(t, tr, "e01.mkv")
	want := s.data["e01.mkv"]
	r, _ := tr.NewReader(idx)
	defer r.Close()
	if got := readAll(t, r, 0, 10000); !bytes.Equal(got, want[:10000]) {
		t.Fatal("first read differs")
	}

	c.SetNetwork(false, "127.0.0.1")
	if c.Running() || c.NetworkAllowed() {
		t.Fatal("engine still running with the gate closed")
	}
	if st := tr.Stats(); !st.WaitingForNetwork || st.Peers != 0 {
		t.Fatalf("stats with the gate closed: %+v", st)
	}
	buf := make([]byte, 1000)
	start := time.Now()
	if n, err := r.ReadAt(100000, buf, 1000, 300); n != 0 || err != nil {
		t.Fatalf("read with the gate closed: %d %v", n, err)
	}
	if time.Since(start) < 200*time.Millisecond {
		t.Fatal("a read with the gate closed must wait, not spin")
	}

	c.SetNetwork(true, "127.0.0.1")
	if !c.Running() {
		t.Fatalf("engine did not restart: %s", c.Problem())
	}
	s.connect(t, tr)
	if got := readAll(t, r, 0, int64(len(want))); !bytes.Equal(got, want) {
		t.Fatal("file differs after the gate reopened")
	}
}

// A bind address that doesn't exist on this machine: the engine must stay down, not fall back to any interface.
func TestBadBindAddressFailsClosed(t *testing.T) {
	c, _ := newTestClient(t, func(cfg *Config) { cfg.BindAddresses = "203.0.113.7" })
	if c.Running() {
		t.Fatal("engine runs on an address this machine doesn't have")
	}
	if c.Problem() == "" {
		t.Fatal("no problem reported")
	}
	c.SetNetwork(true, "garbage")
	if c.Running() {
		t.Fatal("engine runs with an unusable bind list")
	}
	c.SetNetwork(true, "127.0.0.1")
	if !c.Running() {
		t.Fatalf("engine did not start on loopback: %s", c.Problem())
	}
}

// With a bind address every listening socket is on it.
func TestSocketsAreBound(t *testing.T) {
	c, _ := newTestClient(t, nil)
	c.mu.Lock()
	addrs := c.cl.ListenAddrs()
	c.mu.Unlock()
	if len(addrs) == 0 {
		t.Fatal("no listen addresses")
	}
	for _, a := range addrs {
		host, _, _ := net.SplitHostPort(a.String())
		if host != "127.0.0.1" {
			t.Errorf("socket on %s", a)
		}
	}
}

// Rewatch: what was fetched is still there after the torrent is closed and reopened, with no peer at all.
func TestCacheSurvivesReopenAndDeleteRemovesIt(t *testing.T) {
	s := newSwarm(t)
	c, cfg := newTestClient(t, nil)
	tr, _ := c.Open("", s.torrent, "")
	s.connect(t, tr)
	idx := fileIndex(t, tr, "e02.mkv")
	want := s.data["e02.mkv"]
	r, _ := tr.NewReader(idx)
	if got := readAll(t, r, 0, int64(len(want))); !bytes.Equal(got, want) {
		t.Fatal("file differs")
	}
	waitFor(t, "pieces verified", func() bool { return tr.FileBytesCompleted(idx) == int64(len(want)) })
	r.Close()
	magnet := "magnet:?xt=urn:btih:" + tr.InfoHash()
	entry := tr.CacheEntry()
	tr.Close(false)

	// Reopened by magnet only: the metadata comes from the saved .torrent, the data from the blob
	tr2, err := c.Open(magnet, nil, "")
	if err != nil {
		t.Fatal(err)
	}
	if !tr2.HasMetadata() || tr2.Stats().MetadataFrom != "cache" {
		t.Fatalf("metadata was not cached: %+v", tr2.Stats())
	}
	// FileBytesCompleted counts verified pieces only, so everything it reported
	// before the close is in the blob's bitmap now. (It used to count written
	// but unchecked blocks too: the close then dropped the last piece before its
	// hash check, and this read timed out with no peer to fetch it again.)
	waitFor(t, "cached pieces known", func() bool { return tr2.FileBytesCompleted(idx) == int64(len(want)) })
	r2, _ := tr2.NewReader(idx)
	if got := readAll(t, r2, 0, int64(len(want))); !bytes.Equal(got, want) {
		t.Fatal("cached file differs")
	}
	r2.Close()
	tr2.Close(true)
	waitFor(t, "data deleted", func() bool {
		_, err := os.Stat(filepath.Join(cfg.DataDir, entry))
		return os.IsNotExist(err)
	})
}

func TestOpenTwiceSharesTheTorrent(t *testing.T) {
	s := newSwarm(t)
	c, _ := newTestClient(t, nil)
	a, _ := c.Open("", s.torrent, "")
	b, err := c.Open("magnet:?xt=urn:btih:"+a.InfoHash()+"&tr=udp%3A%2F%2F127.0.0.1%3A9%2Fannounce", nil, "")
	if err != nil || a != b {
		t.Fatalf("second open: %v same=%v", err, a == b)
	}
	a.Close(false)
	if _, err := b.NewReader(fileIndex(t, b, "e01.mkv")); err != nil {
		t.Fatalf("still open once, but: %v", err)
	}
	b.Close(false)
	if _, err := b.NewReader(0); err == nil {
		t.Fatal("reader on a closed torrent")
	}
}

// A magnet first, its .torrent a moment later (the desktop app opens at once
// and fetches Nyaa's .torrent meanwhile): the second open installs the
// metadata on the torrent already running, like a first open with the .torrent.
func TestSecondOpenAddsMetadata(t *testing.T) {
	s := newSwarm(t)
	c, cfg := newTestClient(t, nil)
	mi, err := metainfo.Load(bytes.NewReader(s.torrent))
	if err != nil {
		t.Fatal(err)
	}
	magnet := "magnet:?xt=urn:btih:" + mi.HashInfoBytes().HexString()
	a, err := c.Open(magnet, nil, "")
	if err != nil {
		t.Fatal(err)
	}
	if a.HasMetadata() || a.NumFiles() != 0 {
		t.Fatal("metadata without a peer or a .torrent")
	}
	// Attached to the library client before the metadata arrives
	waitFor(t, "attach", func() bool {
		a.mu.Lock()
		defer a.mu.Unlock()
		return a.cur != nil
	})

	b, err := c.Open("", s.torrent, "udp://127.0.0.1:9/announce")
	if err != nil {
		t.Fatal(err)
	}
	if a != b {
		t.Fatal("the second open made another torrent")
	}
	if !a.HasMetadata() || a.NumFiles() != 4 || a.Name() != "pack" {
		t.Fatalf("metadata after the second open: %v %d %q", a.HasMetadata(), a.NumFiles(), a.Name())
	}
	if st := a.Stats(); st.MetadataFrom != "torrent" || st.MetadataMs < 0 {
		t.Fatalf("stats: %+v", st)
	}
	a.mu.Lock()
	trackers := append([]string(nil), a.src.trackers...)
	a.mu.Unlock()
	if len(trackers) != 1 || trackers[0] != "udp://127.0.0.1:9/announce" {
		t.Fatalf("trackers of the second open: %v", trackers)
	}
	// Saved like a first open with the .torrent
	if saved := loadSavedInfo(c.metaPath(mi.HashInfoBytes()), mi.HashInfoBytes()); saved == nil {
		t.Fatalf("metadata not saved in %s", cfg.MetaDir)
	}
	// The running library torrent has it too: a reader gets data
	s.connect(t, a)
	idx := fileIndex(t, a, "e02.mkv")
	want := s.data["e02.mkv"]
	r, err := a.NewReader(idx)
	if err != nil {
		t.Fatal(err)
	}
	if got := readAll(t, r, 0, int64(len(want))); !bytes.Equal(got, want) {
		t.Fatal("file differs")
	}
	r.Close()

	// A third open with the .torrent again changes nothing
	c3, err := c.Open(magnet, s.torrent, "")
	if err != nil || c3 != a {
		t.Fatalf("third open: %v same=%v", err, c3 == a)
	}
	// Opens are counted: three closes end it
	a.Close(false)
	c3.Close(false)
	if _, err := b.NewReader(idx); err != nil {
		t.Fatalf("still open once, but: %v", err)
	}
	b.Close(false)
	if _, err := b.NewReader(idx); err == nil {
		t.Fatal("reader on a closed torrent")
	}
}

// The magnet's x.pe peers are dialled without any tracker or DHT, and again
// after the network gate reopens (a new library client knows no peers).
func TestMagnetPeersAreAddedOnEveryAttach(t *testing.T) {
	s := newSwarm(t)
	c, _ := newTestClient(t, nil)
	mi, err := metainfo.Load(bytes.NewReader(s.torrent))
	if err != nil {
		t.Fatal(err)
	}
	magnet := "magnet:?xt=urn:btih:" + mi.HashInfoBytes().HexString() + "&x.pe=" + s.seedAddrs[0].Addr.String() + "&x.pe=example.org%3A6881"
	tr, err := c.Open(magnet, s.torrent, "")
	if err != nil {
		t.Fatal(err)
	}
	defer tr.Close(false)
	if len(tr.src.peers) != 1 || tr.src.peers[0] != s.seedAddrs[0].Addr.String() {
		t.Fatalf("peers kept: %v", tr.src.peers)
	}
	idx := fileIndex(t, tr, "e01.mkv")
	want := s.data["e01.mkv"]
	r, _ := tr.NewReader(idx)
	defer r.Close()
	// No s.connect: the magnet's peer is the only way to the data
	if got := readAll(t, r, 0, 10000); !bytes.Equal(got, want[:10000]) {
		t.Fatal("first read differs")
	}
	c.SetNetwork(false, "127.0.0.1")
	c.SetNetwork(true, "127.0.0.1")
	if !c.Running() {
		t.Fatalf("engine did not restart: %s", c.Problem())
	}
	if got := readAll(t, r, 0, int64(len(want))); !bytes.Equal(got, want) {
		t.Fatal("file differs after the gate reopened")
	}
}

func TestOpenErrors(t *testing.T) {
	c, _ := newTestClient(t, nil)
	for _, m := range []string{"", "not a magnet", "magnet:?dn=nohash"} {
		if _, err := c.Open(m, nil, ""); err == nil {
			t.Errorf("Open(%q) succeeded", m)
		}
	}
	if _, err := c.Open("", []byte("garbage"), ""); err == nil {
		t.Error("garbage .torrent accepted")
	}
	s := newSwarm(t)
	if _, err := c.Open("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567", s.torrent, ""); err == nil {
		t.Error("a .torrent of another torrent accepted")
	}
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(20 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(50 * time.Millisecond)
	}
}
