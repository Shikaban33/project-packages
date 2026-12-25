package torrentengine

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/bencode"
	"github.com/anacrolix/torrent/metainfo"
)

var (
	errClosed     = errors.New("torrentengine: torrent closed")
	errNoMetadata = errors.New("torrentengine: no metadata yet")
)

type fileEnt struct {
	path           string
	offset, length int64
}

// Torrent is one opened torrent. It outlives the library's client: while the
// network gate is closed it has no library torrent under it, and reads wait.
type Torrent struct {
	c      *Client
	src    *source
	opened time.Time

	// Milliseconds after Open; -1 = not yet
	metaMs, peerMs, dataMs atomic.Int64

	mu       sync.Mutex
	refs     int
	cur      *torrent.Torrent
	gen      int
	changed  chan struct{} // closed and replaced whenever cur, info or closed changes
	info     *metainfo.Info
	files    []fileEnt
	metaFrom string
	closed   bool
	preloads map[*Preload]struct{}

	lastBytes int64
	lastAt    time.Time
	speed     int64
}

func newTorrent(c *Client, src *source) *Torrent {
	t := &Torrent{
		c: c, src: src, opened: time.Now(), refs: 1,
		changed:  make(chan struct{}),
		preloads: map[*Preload]struct{}{},
	}
	t.metaMs.Store(-1)
	t.peerMs.Store(-1)
	t.dataMs.Store(-1)
	if src.infoBytes != nil {
		t.metaFrom = "torrent"
	}
	return t
}

func (t *Torrent) retain() {
	t.mu.Lock()
	t.refs++
	t.mu.Unlock()
}

func (t *Torrent) signalLocked() {
	close(t.changed)
	t.changed = make(chan struct{})
}

func (t *Torrent) markPeer() { t.peerMs.CompareAndSwap(-1, msSince(t.opened)) }
func (t *Torrent) markData() { t.dataMs.CompareAndSwap(-1, msSince(t.opened)) }

func (t *Torrent) markClosed() {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return
	}
	t.closed = true
	t.cur = nil
	t.gen++
	t.signalLocked()
}

func (t *Torrent) mergeTrackers(more []string) {
	t.mu.Lock()
	t.src.trackers = splitTrackers(strings.Join(append(t.src.trackers, more...), "\n"))
	cur := t.cur
	t.mu.Unlock()
	if cur != nil && len(more) > 0 {
		cur.AddTrackers(tiers(more))
	}
}

// mergePeers adds magnet peers ("x.pe") to the source, and to the running library torrent if there is one.
func (t *Torrent) mergePeers(more []string) {
	if len(more) == 0 {
		return
	}
	t.mu.Lock()
	var added []string
	for _, a := range more {
		if !containsString(t.src.peers, a) {
			t.src.peers = append(t.src.peers, a)
			added = append(added, a)
		}
	}
	cur := t.cur
	t.mu.Unlock()
	if cur != nil && len(added) > 0 {
		cur.AddPeers(peerInfos(added))
	}
}

func containsString(list []string, s string) bool {
	for _, x := range list {
		if x == s {
			return true
		}
	}
	return false
}

// peerInfos: magnet peers as the library takes them (what it does itself for a magnet's x.pe).
func peerInfos(addrs []string) []torrent.PeerInfo {
	out := make([]torrent.PeerInfo, 0, len(addrs))
	for _, a := range addrs {
		out = append(out, torrent.PeerInfo{Addr: torrent.StringAddr(a), Source: torrent.PeerSourceDirect, Trusted: true})
	}
	return out
}

func tiers(trackers []string) [][]string {
	out := make([][]string, 0, len(trackers))
	for _, tr := range trackers {
		out = append(out, []string{tr})
	}
	return out
}

// setInfoBytes installs the info dictionary (from a .torrent, the cache or
// peers; from says which, for Stats.MetadataFrom). installed is false when the
// metadata was already known.
func (t *Torrent) setInfoBytes(b []byte, from string) (installed bool, err error) {
	if metainfo.HashBytes(b) != t.src.hash {
		return false, errors.New("torrentengine: metadata does not match the info hash")
	}
	var info metainfo.Info
	if err := bencode.Unmarshal(b, &info); err != nil {
		return false, fmt.Errorf("torrentengine: bad metadata: %w", err)
	}
	var files []fileEnt
	var off int64
	for _, f := range info.UpvertedFiles() {
		p := info.BestName()
		if info.IsDir() {
			p = p + "/" + strings.Join(f.BestPath(), "/")
		}
		files = append(files, fileEnt{path: p, offset: off, length: f.Length})
		off += f.Length
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.info != nil {
		return false, nil
	}
	t.info, t.files = &info, files
	t.src.infoBytes = b
	if t.metaFrom == "" {
		t.metaFrom = from
	}
	t.metaMs.CompareAndSwap(-1, msSince(t.opened))
	t.signalLocked()
	return true, nil
}

// addInfoBytes installs metadata that arrives after the torrent was opened
// without it (a second Open with the .torrent): like a first open with the
// .torrent, it is saved to MetaDir and given to the running library torrent,
// whose metadata fetch from peers then ends. Called under Client.mu.
func (t *Torrent) addInfoBytes(b []byte, from string) error {
	installed, err := t.setInfoBytes(b, from)
	if err != nil || !installed {
		return err
	}
	t.mu.Lock()
	cur := t.cur
	trackers := append([]string(nil), t.src.trackers...)
	t.mu.Unlock()
	if cur != nil {
		// GotInfo fires; watch() then re-applies background preloads. An error
		// (the library torrent was just dropped) is fine: the next attach
		// passes the info bytes in its spec.
		_ = cur.SetInfoBytes(b)
		// Wake reads that found no usable library torrent in between
		t.mu.Lock()
		t.signalLocked()
		t.mu.Unlock()
	}
	if t.c.cfg.MetaDir != "" {
		saveInfo(t.c.metaPath(t.src.hash), b, trackers)
	}
	return nil
}

// attach adds the torrent to a (new) library client. Called under Client.mu.
func (t *Torrent) attach(cl *torrent.Client) {
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		return
	}
	spec := &torrent.TorrentSpec{
		Trackers:    tiers(t.src.trackers),
		DisplayName: t.src.name,
		Webseeds:    t.src.webseeds,
	}
	spec.InfoHash = t.src.hash
	spec.InfoBytes = t.src.infoBytes
	peers := append([]string(nil), t.src.peers...)
	t.mu.Unlock()

	tt, _, err := cl.AddTorrentSpec(spec)
	if err != nil {
		return
	}
	// The magnet's own peers: given to every new library client, since a
	// closed gate or new bind addresses drop the old one with its peer list
	if len(peers) > 0 {
		tt.AddPeers(peerInfos(peers))
	}
	t.mu.Lock()
	t.cur = tt
	t.gen++
	gen := t.gen
	t.signalLocked()
	t.mu.Unlock()
	go t.watch(tt, gen)
}

// detach: the library client is going away. Called under Client.mu.
func (t *Torrent) detach() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.cur = nil
	t.gen++
	t.signalLocked()
}

// watch waits for the metadata of one library torrent, then saves it and re-applies background preloads.
func (t *Torrent) watch(tt *torrent.Torrent, gen int) {
	defer recoverTo(t.c, nil)
	select {
	case <-tt.GotInfo():
	case <-tt.Closed():
		return
	}
	t.mu.Lock()
	known := t.info != nil
	t.mu.Unlock()
	if !known {
		mi := tt.Metainfo()
		installed, err := t.setInfoBytes(mi.InfoBytes, "peers")
		if err != nil {
			return
		}
		if installed && t.c.cfg.MetaDir != "" {
			t.mu.Lock()
			trackers := append([]string(nil), t.src.trackers...)
			t.mu.Unlock()
			saveInfo(t.c.metaPath(t.src.hash), mi.InfoBytes, trackers)
		}
	}
	t.mu.Lock()
	var background []*Preload
	if t.gen == gen {
		for p := range t.preloads {
			if p.background {
				background = append(background, p)
			}
		}
	}
	t.mu.Unlock()
	for _, p := range background {
		p.applyPriorities(tt)
	}
}

// current is the library torrent to use now (nil while the gate is closed or
// before metadata), its generation, and a channel closed at the next change.
func (t *Torrent) current() (tt *torrent.Torrent, gen int, changed <-chan struct{}, err error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return nil, t.gen, t.changed, errClosed
	}
	if t.cur != nil && t.info != nil {
		select {
		case <-t.cur.GotInfo():
			tt = t.cur
		default:
		}
	}
	return tt, t.gen, t.changed, nil
}

// ── Exported: identity and files ─────────────────────────────────────────────

// InfoHash is the v1 info hash, lowercase hex.
func (t *Torrent) InfoHash() (h string) {
	defer recoverTo(t.c, nil)
	return hex.EncodeToString(t.src.hash[:])
}

// CacheEntry is the torrent's top-level name in Config.DataDir.
func (t *Torrent) CacheEntry() string { return entryName(t.InfoHash()) }

func (t *Torrent) HasMetadata() bool {
	defer recoverTo(t.c, nil)
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.info != nil
}

// WaitMetadata waits up to timeoutMs for the metadata; true if known.
func (t *Torrent) WaitMetadata(timeoutMs int64) (known bool) {
	defer recoverTo(t.c, nil)
	deadline := time.After(time.Duration(timeoutMs) * time.Millisecond)
	for {
		t.mu.Lock()
		k, closed, ch := t.info != nil, t.closed, t.changed
		t.mu.Unlock()
		if k || closed {
			return k
		}
		select {
		case <-ch:
		case <-deadline:
			return false
		}
	}
}

// Name is the torrent's name ("" if unknown).
func (t *Torrent) Name() (name string) {
	defer recoverTo(t.c, nil)
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.info != nil {
		return t.info.BestName()
	}
	return t.src.name
}

func (t *Torrent) NumFiles() int {
	defer recoverTo(t.c, nil)
	t.mu.Lock()
	defer t.mu.Unlock()
	return len(t.files)
}

// FilePath is the file's path inside the torrent, "/" separated, starting with the torrent's name.
func (t *Torrent) FilePath(index int) (path string) {
	defer recoverTo(t.c, nil)
	t.mu.Lock()
	defer t.mu.Unlock()
	if index < 0 || index >= len(t.files) {
		return ""
	}
	return t.files[index].path
}

func (t *Torrent) FileSize(index int) (size int64) {
	defer recoverTo(t.c, nil)
	t.mu.Lock()
	defer t.mu.Unlock()
	if index < 0 || index >= len(t.files) {
		return 0
	}
	return t.files[index].length
}

// FileBytesCompleted is how much of the file is downloaded and verified: only
// hash-checked pieces count. (The library's File.BytesCompleted also counts the
// written blocks of pieces not checked yet. Those are lost when the torrent
// closes before the check, so "all of it" from there didn't mean "all of it is
// cached".)
func (t *Torrent) FileBytesCompleted(index int) (n int64) {
	defer recoverTo(t.c, nil)
	tt, _, _, _ := t.current()
	if tt == nil {
		return 0
	}
	files := tt.Files()
	if index < 0 || index >= len(files) {
		return 0
	}
	for _, ps := range files[index].State() {
		if ps.Ok && ps.Complete {
			n += ps.Bytes
		}
	}
	return n
}

// PieceLength is the piece size in bytes (0 before metadata).
func (t *Torrent) PieceLength() (n int64) {
	defer recoverTo(t.c, nil)
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.info == nil {
		return 0
	}
	return t.info.PieceLength
}

// fileFor checks that the file exists and may be fetched at all.
func (t *Torrent) fileFor(index int) (fileEnt, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return fileEnt{}, errClosed
	}
	if t.info == nil {
		return fileEnt{}, errNoMetadata
	}
	if index < 0 || index >= len(t.files) {
		return fileEnt{}, fmt.Errorf("torrentengine: no file %d", index)
	}
	f := t.files[index]
	if !fileAllowed(f.path, t.c.allowed) {
		return fileEnt{}, fmt.Errorf("torrentengine: file type not allowed: %s", f.path)
	}
	return f, nil
}

// ── Exported: stats ──────────────────────────────────────────────────────────

// Stats is a snapshot. Times are milliseconds after Open, -1 = not yet.
type Stats struct {
	HasMetadata bool
	// "cache" (saved earlier), "torrent" (given at Open), "peers", or "" before metadata
	MetadataFrom           string
	Peers                  int
	Seeds                  int
	DownloadBytesPerSecond int64
	BytesCompleted         int64
	TotalBytes             int64
	MetadataMs             int64
	FirstPeerMs            int64
	FirstDataMs            int64
	// The network gate is closed (or the engine could not start): nothing is sent or fetched
	WaitingForNetwork bool
	Problem           string
}

func (t *Torrent) Stats() (s *Stats) {
	s = &Stats{}
	defer recoverTo(t.c, nil)
	s.MetadataMs, s.FirstPeerMs, s.FirstDataMs = t.metaMs.Load(), t.peerMs.Load(), t.dataMs.Load()
	t.mu.Lock()
	cur := t.cur
	s.HasMetadata = t.info != nil
	s.MetadataFrom = t.metaFrom
	if t.info != nil {
		s.TotalBytes = t.info.TotalLength()
	}
	closed := t.closed
	t.mu.Unlock()
	if cur == nil {
		s.WaitingForNetwork = !closed
		s.Problem = t.c.Problem()
		return
	}
	st := cur.Stats()
	s.Peers, s.Seeds = st.ActivePeers, st.ConnectedSeeders
	if s.HasMetadata {
		select {
		case <-cur.GotInfo():
			s.BytesCompleted = cur.BytesCompleted()
		default:
		}
	}
	read := st.BytesReadUsefulData.Int64()
	now := time.Now()
	t.mu.Lock()
	if t.lastAt.IsZero() {
		t.lastAt, t.lastBytes = now, read
	} else if dt := now.Sub(t.lastAt); dt >= time.Second {
		if d := read - t.lastBytes; d >= 0 {
			t.speed = int64(float64(d) / dt.Seconds())
		} else {
			t.speed = 0 // a new library torrent: its counters started again
		}
		t.lastAt, t.lastBytes = now, read
	}
	s.DownloadBytesPerSecond = t.speed
	t.mu.Unlock()
	return
}

// Reannounce asks the trackers for peers again (stall recovery).
func (t *Torrent) Reannounce() {
	defer recoverTo(t.c, nil)
	if tt, _, _, _ := t.current(); tt != nil {
		tt.Reannounce()
	}
}

// Close releases one Open. When the last one is released the torrent leaves
// the engine; deleteData also removes its pieces (the saved metadata stays).
func (t *Torrent) Close(deleteData bool) {
	defer recoverTo(t.c, nil)
	c := t.c
	c.mu.Lock()
	t.mu.Lock()
	t.refs--
	last := t.refs <= 0 && !t.closed
	cur := t.cur
	var preloads []*Preload
	if last {
		for p := range t.preloads {
			preloads = append(preloads, p)
		}
	}
	t.mu.Unlock()
	if !last {
		c.mu.Unlock()
		return
	}
	delete(c.torrents, t.src.hash)
	c.byHash.Delete(t.src.hash)
	c.mu.Unlock()

	for _, p := range preloads {
		p.Cancel()
	}
	t.markClosed()
	if cur != nil {
		cur.Drop()
	}
	if deleteData {
		go func() {
			defer recoverTo(c, nil)
			// The library closes the storage on its own time
			for i := 0; i < 20; i++ {
				if c.store.remove(t.src.hash) == nil {
					return
				}
				time.Sleep(100 * time.Millisecond)
			}
		}()
	}
}

// ── Exported: reader ─────────────────────────────────────────────────────────

// Reader reads one file at any position. A read at another position than the
// last one is a seek: the library moves its priorities there. By default reads
// are "responsive": bytes are returned as soon as their 16 KiB blocks arrive,
// before the piece is complete and hash-checked. With Config.VerifiedReads
// only hash-checked pieces are returned.
type Reader struct {
	t      *Torrent
	index  int
	file   fileEnt
	maxRA  atomic.Int64
	closed atomic.Bool

	mu     sync.Mutex // guards cancel
	cancel context.CancelFunc

	io   sync.Mutex // one read at a time on the library reader
	r    torrent.Reader
	rgen int
	pos  int64
	// The last seek, until its first bytes arrive (for the perf log); guarded by io
	seekAt  time.Time
	seekPos int64
}

// NewReader opens a reader on a file. It fetches nothing until the first read.
func (t *Torrent) NewReader(fileIndex int) (r *Reader, err error) {
	defer recoverTo(t.c, &err)
	f, err := t.fileFor(fileIndex)
	if err != nil {
		return nil, err
	}
	r = &Reader{t: t, index: fileIndex, file: f}
	r.maxRA.Store(t.c.cfg.ReadaheadBytes)
	return r, nil
}

// SetReadahead sets how many bytes after the reading position are fetched ahead (the upper bound).
func (r *Reader) SetReadahead(bytes int64) {
	defer recoverTo(r.t.c, nil)
	if bytes > 0 {
		r.maxRA.Store(bytes)
	}
}

// Size is the file's length.
func (r *Reader) Size() (n int64) {
	defer recoverTo(r.t.c, nil)
	return r.file.length
}

// ReadAt reads up to max bytes at pos into buf, waiting up to timeoutMs for
// them. Returns the count; 0 when nothing arrived in time (or a newer read
// took over, or the network gate is closed): call again; -1 at the end of the
// file. An error means the reader or torrent is closed.
func (r *Reader) ReadAt(pos int64, buf []byte, max int, timeoutMs int) (n int, err error) {
	defer recoverTo(r.t.c, &err)
	if r.closed.Load() {
		return 0, errClosed
	}
	if pos < 0 {
		return 0, errors.New("torrentengine: negative position")
	}
	if pos >= r.file.length {
		return -1, nil
	}
	if max > len(buf) {
		max = len(buf)
	}
	if max <= 0 {
		return 0, nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	// A newer read (the player seeked) takes over from one still waiting
	r.mu.Lock()
	if r.cancel != nil {
		r.cancel()
	}
	r.cancel = cancel
	r.mu.Unlock()

	r.io.Lock()
	defer r.io.Unlock()
	if ctx.Err() != nil {
		return 0, nil
	}
	tt, gen, changed, err := r.t.current()
	if err != nil {
		return 0, err
	}
	if tt == nil {
		select {
		case <-changed:
		case <-ctx.Done():
		}
		return 0, nil
	}
	if r.r == nil || r.rgen != gen {
		if r.r != nil {
			r.r.Close()
			r.r = nil
		}
		files := tt.Files()
		if r.index >= len(files) {
			return 0, errors.New("torrentengine: file list changed")
		}
		lr := files[r.index].NewReader()
		if !r.t.c.cfg.VerifiedReads {
			lr.SetResponsive()
		}
		lr.SetReadaheadFunc(func(rc torrent.ReadaheadContext) (ra int64) {
			// Called by the library under its lock: never panic out of here
			defer recoverTo(r.t.c, nil)
			return growingReadahead(rc.ContiguousReadStartPos, rc.CurrentPos, r.maxRA.Load())
		})
		r.r, r.rgen, r.pos = lr, gen, 0
	}
	if r.pos != pos {
		if _, err := r.r.Seek(pos, io.SeekStart); err != nil {
			return 0, err
		}
		r.pos = pos
		r.seekAt, r.seekPos = time.Now(), pos
		// After the Seek: the library has moved the reader's priorities there
		go r.t.logSeek(tt, r.index, r.file, pos)
	}
	n, err = r.r.ReadContext(ctx, buf[:max])
	if n > 0 {
		if !r.seekAt.IsZero() {
			log.Printf("torrentengine: perf seek-data file=%d pos=%d after_ms=%d", r.index, r.seekPos, time.Since(r.seekAt).Milliseconds())
			r.seekAt = time.Time{}
		}
		r.pos += int64(n)
		r.t.markData()
		return n, nil
	}
	if r.closed.Load() {
		return 0, errClosed
	}
	if err == io.EOF {
		return -1, nil
	}
	// Timeout, superseded, or the library torrent went away (gate closed): the caller retries
	if ctx.Err() == nil {
		// Not a timeout: don't spin on a persistent error
		r.r.Close()
		r.r = nil
		select {
		case <-changed:
		case <-ctx.Done():
		case <-time.After(100 * time.Millisecond):
		}
	}
	return 0, nil
}

// logSeek writes one perf line (logcat tag GoLog) about a reader's seek: the
// piece under the new position, its priority and whether it is here, how many
// connected peers have it, and what it competes with: the pieces not yet here
// at reader priority (now/next and readahead, every reader and urgent preload
// counted) and the bytes urgent preloads of the same file still want.
func (t *Torrent) logSeek(tt *torrent.Torrent, index int, f fileEnt, pos int64) {
	defer recoverTo(t.c, nil)
	info := tt.Info()
	if info == nil || info.PieceLength <= 0 {
		return
	}
	piece := int((f.offset + pos) / info.PieceLength)
	if piece < 0 || piece >= tt.NumPieces() {
		return
	}
	ps := tt.PieceState(piece)
	conns := tt.PeerConns()
	have := 0
	for _, pc := range conns {
		if pc.PeerPieces().Contains(uint32(piece)) {
			have++
		}
	}
	var now, ahead int
	for _, run := range tt.PieceStateRuns() {
		if run.Complete {
			continue
		}
		switch {
		case run.Priority >= torrent.PiecePriorityNext:
			now += run.Length
		case run.Priority == torrent.PiecePriorityReadahead:
			ahead += run.Length
		}
	}
	var preloadLeft int64
	t.mu.Lock()
	for p := range t.preloads {
		if !p.background && p.index == index {
			preloadLeft += p.TotalBytes() - p.DoneBytes()
		}
	}
	t.mu.Unlock()
	log.Printf("torrentengine: perf seek file=%d pos=%d piece=%d/%d priority=%d complete=%t partial=%t peers_with_piece=%d/%d wanted_now=%d wanted_readahead=%d urgent_preload_left=%d",
		index, pos, piece, tt.NumPieces(), ps.Priority, ps.Complete, ps.Partial, have, len(conns), now, ahead, preloadLeft)
}

// Close stops the reader; its priorities are dropped.
func (r *Reader) Close() {
	defer recoverTo(r.t.c, nil)
	if r.closed.Swap(true) {
		return
	}
	r.mu.Lock()
	if r.cancel != nil {
		r.cancel()
	}
	r.mu.Unlock()
	r.io.Lock()
	defer r.io.Unlock()
	if r.r != nil {
		r.r.Close()
		r.r = nil
	}
}

// ── Exported: preload ────────────────────────────────────────────────────────

// Preload fetches parts of a file ahead of the player. See Torrent.Preload.
type Preload struct {
	t          *Torrent
	index      int
	file       fileEnt
	ranges     []byteRange
	progress   []atomic.Int64 // bytes read so far per range (urgent preloads)
	background bool
	cancel     context.CancelFunc
	cancelled  atomic.Bool
	began      time.Time
}

// Preload fetches the first headBytes and the last tailBytes of a file, and
// resumeBytes from resumeAt (a resume point; 0 for none), without a player.
//
// background=false: fetched like a playing stream (its own readers; head and
// tail at the same time), for the file about to be played.
// background=true: fetched at a lower priority than anything a reader wants,
// for the next episode.
func (t *Torrent) Preload(fileIndex int, headBytes, tailBytes, resumeAt, resumeBytes int64, background bool) (p *Preload, err error) {
	defer recoverTo(t.c, &err)
	f, err := t.fileFor(fileIndex)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	p = &Preload{
		t: t, index: fileIndex, file: f, background: background, cancel: cancel, began: time.Now(),
		ranges: startRanges(f.length, headBytes, tailBytes, resumeAt, resumeBytes),
	}
	p.progress = make([]atomic.Int64, len(p.ranges))
	t.mu.Lock()
	t.preloads[p] = struct{}{}
	t.mu.Unlock()
	if background {
		if tt, _, _, _ := t.current(); tt != nil {
			p.applyPriorities(tt)
		}
		return p, nil
	}
	for i := range p.ranges {
		go p.run(ctx, i)
	}
	return p, nil
}

// run reads one range through a library reader and throws the bytes away: the
// data ends up in the cache, at the same priority a player would give it.
func (p *Preload) run(ctx context.Context, i int) {
	defer recoverTo(p.t.c, nil)
	rng := p.ranges[i]
	buf := make([]byte, 64<<10)
	for ctx.Err() == nil && p.progress[i].Load() < rng.Length {
		tt, _, changed, err := p.t.current()
		if err != nil {
			return
		}
		if tt == nil {
			select {
			case <-changed:
			case <-ctx.Done():
			}
			continue
		}
		files := tt.Files()
		if p.index >= len(files) {
			return
		}
		r := files[p.index].NewReader()
		// Same rule as the player's reads, so HeadBytes counts only what a reader could return
		if !p.t.c.cfg.VerifiedReads {
			r.SetResponsive()
		}
		r.SetReadahead(rng.Length)
		r.SetContext(ctx)
		done := p.progress[i].Load()
		_, err = r.Seek(rng.Start+done, io.SeekStart)
		for err == nil && done < rng.Length {
			want := int64(len(buf))
			if want > rng.Length-done {
				want = rng.Length - done
			}
			var n int
			n, err = r.Read(buf[:want])
			if n > 0 {
				if done == 0 {
					p.logRange(i, "first-data")
				}
				done += int64(n)
				p.progress[i].Store(done)
				p.t.markData()
				if done >= rng.Length {
					p.logRange(i, "done")
				}
			}
		}
		r.Close()
		if done < rng.Length && ctx.Err() == nil {
			// The library torrent went away under us (gate closed): wait for the next one
			select {
			case <-changed:
			case <-ctx.Done():
			case <-time.After(200 * time.Millisecond):
			}
		}
	}
}

// logRange writes one perf line (logcat tag GoLog) for range i of an urgent
// preload: its first bytes or its end arrived, ms after the preload began.
func (p *Preload) logRange(i int, what string) {
	rng := p.ranges[i]
	log.Printf("torrentengine: perf preload-%s file=%d range=%d start=%d length=%d of=%d after_ms=%d",
		what, p.index, i, rng.Start, rng.Length, p.file.length, time.Since(p.began).Milliseconds())
}

// applyPriorities marks a background preload's pieces as wanted at normal
// priority: below everything a reader asks for.
func (p *Preload) applyPriorities(tt *torrent.Torrent) {
	defer recoverTo(p.t.c, nil)
	if p.cancelled.Load() {
		return
	}
	// A piece's own priority; a reader's higher priority on the same piece still wins
	p.eachPiece(tt, func(piece torrent.Piece) { piece.SetPriority(torrent.PiecePriorityNormal) })
}

func (p *Preload) eachPiece(tt *torrent.Torrent, f func(torrent.Piece)) {
	pieceLen := tt.Info().PieceLength
	seen := map[int]bool{}
	for _, rng := range p.ranges {
		begin, end := pieceSpan(p.file.offset+rng.Start, rng.Length, pieceLen)
		for i := begin; i < end && i < tt.NumPieces(); i++ {
			if !seen[i] {
				seen[i] = true
				f(tt.Piece(i))
			}
		}
	}
}

// TotalBytes is what the preload set out to fetch.
func (p *Preload) TotalBytes() (n int64) {
	defer recoverTo(p.t.c, nil)
	for _, r := range p.ranges {
		n += r.Length
	}
	return
}

// DoneBytes is how much of it is here.
func (p *Preload) DoneBytes() (n int64) {
	defer recoverTo(p.t.c, nil)
	if !p.background {
		for i := range p.progress {
			n += p.progress[i].Load()
		}
		return
	}
	tt, _, _, _ := p.t.current()
	if tt == nil {
		return 0
	}
	// Whole pieces are fetched, so count them (capped at the total)
	var missing, span int64
	p.eachPiece(tt, func(piece torrent.Piece) {
		span += piece.Info().Length()
		missing += tt.PieceBytesMissing(piece.Info().Index())
	})
	total := p.TotalBytes()
	if span <= 0 {
		return 0
	}
	n = total - missing*total/span
	if missing == 0 {
		n = total
	}
	return
}

// HeadBytes is how many bytes are readable from the file's start (urgent preloads; 0 for background ones).
func (p *Preload) HeadBytes() (n int64) {
	defer recoverTo(p.t.c, nil)
	if p.background || len(p.ranges) == 0 || p.ranges[0].Start != 0 {
		return 0
	}
	return p.progress[0].Load()
}

// Done reports whether everything asked for is here.
func (p *Preload) Done() (done bool) {
	defer recoverTo(p.t.c, nil)
	return p.DoneBytes() >= p.TotalBytes()
}

// Cancel stops the preload. What it fetched stays in the cache.
func (p *Preload) Cancel() {
	defer recoverTo(p.t.c, nil)
	if p.cancelled.Swap(true) {
		return
	}
	p.cancel()
	p.t.mu.Lock()
	delete(p.t.preloads, p)
	p.t.mu.Unlock()
	if p.background {
		if tt, _, _, _ := p.t.current(); tt != nil {
			p.eachPiece(tt, func(piece torrent.Piece) { piece.SetPriority(torrent.PiecePriorityNone) })
		}
	}
}
