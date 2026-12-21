package torrentengine

import (
	"context"
	"encoding/hex"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"time"

	"github.com/anacrolix/torrent/metainfo"
	"github.com/anacrolix/torrent/storage"
)

// blobStore keeps each torrent as ONE sparse file addressed by torrent offset
// ("<dir>/<infohash>.go/data") plus a bitmap of verified pieces
// ("<dir>/<infohash>.go/done").
//
// Why not anacrolix's file storage: a piece on a file boundary holds bytes of
// the neighbouring file, and file storage writes them into that file under its
// real name. That is the shape libtorrent's ".parts" problem takes here: a
// small blocked file (an .exe, an archive) sharing a boundary piece with the
// video would land on disk whole. With a blob no file of the torrent ever
// exists on disk under its own name, so there is nothing to export, rename or
// open, and no ".parts" file.
//
// The library calls these functions on its own goroutines, so each one
// recovers from panics (reported through c.Problem; c may be nil in tests).
type blobStore struct {
	dir string
	c   *Client

	// A torrent reopened while the library is still closing its previous
	// handle shares that handle's state, so no verified piece is forgotten.
	mu   sync.Mutex
	open map[metainfo.Hash]*blobTorrent
}

const (
	blobDirSuffix = ".go"
	blobDataName  = "data"
	blobDoneName  = "done"
	// How long verified pieces may stay unrecorded. The data is fsynced first,
	// so a recorded piece is always really on disk.
	doneFlushDelay = 2 * time.Second
)

func newBlobStore(dir string) *blobStore {
	return &blobStore{dir: dir, open: map[metainfo.Hash]*blobTorrent{}}
}

// entryName is the torrent's top-level name in the cache folder.
func entryName(infoHashHex string) string { return infoHashHex + blobDirSuffix }

func (s *blobStore) entryDir(ih metainfo.Hash) string {
	return filepath.Join(s.dir, entryName(hex.EncodeToString(ih[:])))
}

// remove deletes a torrent's data; an error while the library still has it open.
func (s *blobStore) remove(ih metainfo.Hash) (err error) {
	defer recoverTo(s.c, &err)
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.open[ih] != nil {
		return errors.New("torrentengine: torrent data still open")
	}
	return os.RemoveAll(s.entryDir(ih))
}

func (s *blobStore) OpenTorrent(_ context.Context, info *metainfo.Info, ih metainfo.Hash) (_ storage.TorrentImpl, err error) {
	defer recoverTo(s.c, &err)
	s.mu.Lock()
	defer s.mu.Unlock()
	impl := func(t *blobTorrent) storage.TorrentImpl {
		var once sync.Once
		return storage.TorrentImpl{
			Piece: func(p metainfo.Piece) storage.PieceImpl {
				return blobPiece{t: t, index: p.Index(), off: p.Offset(), length: p.Length()}
			},
			Close: func() (err error) {
				defer recoverTo(s.c, &err)
				once.Do(func() { s.release(ih, t) })
				return nil
			},
		}
	}
	if t := s.open[ih]; t != nil {
		t.refs++
		return impl(t), nil
	}
	dir := s.entryDir(ih)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return storage.TorrentImpl{}, err
	}
	f, err := os.OpenFile(filepath.Join(dir, blobDataName), os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		return storage.TorrentImpl{}, err
	}
	total := info.TotalLength()
	numPieces := info.NumPieces()
	st, err := f.Stat()
	if err != nil {
		f.Close()
		return storage.TorrentImpl{}, err
	}
	donePath := filepath.Join(dir, blobDoneName)
	done := loadBitmap(donePath, numPieces)
	if st.Size() != total {
		// New, or not this torrent's data: nothing in it can be trusted
		done = make([]byte, bitmapLen(numPieces))
		if err := f.Truncate(0); err == nil {
			err = f.Truncate(total) // sparse: no blocks are allocated
		}
		if err != nil {
			f.Close()
			return storage.TorrentImpl{}, err
		}
	}
	t := &blobTorrent{c: s.c, f: f, donePath: donePath, done: done, pieceLen: info.PieceLength, total: total, refs: 1}
	s.open[ih] = t
	return impl(t), nil
}

func (s *blobStore) release(ih metainfo.Hash, t *blobTorrent) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t.refs--
	if t.refs > 0 {
		return
	}
	if s.open[ih] == t {
		delete(s.open, ih)
	}
	_ = t.close()
}

type blobTorrent struct {
	c        *Client // for panic reports; may be nil
	f        *os.File
	donePath string
	pieceLen int64
	total    int64
	refs     int // guarded by blobStore.mu

	mu     sync.Mutex
	done   []byte
	dirty  bool
	timer  *time.Timer
	closed bool
}

func (t *blobTorrent) isDone(i int) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return bitGet(t.done, i)
}

func (t *blobTorrent) setDone(i int, v bool) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if bitGet(t.done, i) == v {
		return
	}
	bitSet(t.done, i, v)
	t.dirty = true
	if t.timer == nil && !t.closed {
		t.timer = time.AfterFunc(doneFlushDelay, t.flush)
	}
}

// flush records the verified pieces: data to disk first, then the bitmap.
func (t *blobTorrent) flush() {
	// Runs on a timer goroutine of its own
	defer recoverTo(t.c, nil)
	t.mu.Lock()
	t.timer = nil
	if !t.dirty || t.closed {
		t.mu.Unlock()
		return
	}
	snapshot := append([]byte(nil), t.done...)
	t.dirty = false
	t.mu.Unlock()
	t.write(snapshot)
}

func (t *blobTorrent) write(bitmap []byte) {
	if err := t.f.Sync(); err != nil {
		return
	}
	tmp := t.donePath + ".tmp"
	if err := os.WriteFile(tmp, bitmap, 0o600); err != nil {
		return
	}
	_ = os.Rename(tmp, t.donePath)
}

func (t *blobTorrent) close() error {
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		return nil
	}
	t.closed = true
	if t.timer != nil {
		t.timer.Stop()
		t.timer = nil
	}
	snapshot := append([]byte(nil), t.done...)
	dirty := t.dirty
	t.mu.Unlock()
	if dirty {
		t.write(snapshot)
	}
	return t.f.Close()
}

type blobPiece struct {
	t      *blobTorrent
	index  int
	off    int64
	length int64
}

var errOutsidePiece = errors.New("torrentengine: access outside the piece")

func (p blobPiece) ReadAt(b []byte, off int64) (n int, err error) {
	defer recoverTo(p.t.c, &err)
	if off < 0 || off > p.length {
		return 0, errOutsidePiece
	}
	if int64(len(b)) > p.length-off {
		b = b[:p.length-off]
	}
	return p.t.f.ReadAt(b, p.off+off)
}

func (p blobPiece) WriteAt(b []byte, off int64) (n int, err error) {
	defer recoverTo(p.t.c, &err)
	if off < 0 || off+int64(len(b)) > p.length {
		return 0, errOutsidePiece
	}
	return p.t.f.WriteAt(b, p.off+off)
}

func (p blobPiece) MarkComplete() (err error) {
	defer recoverTo(p.t.c, &err)
	p.t.setDone(p.index, true)
	return nil
}

func (p blobPiece) MarkNotComplete() (err error) {
	defer recoverTo(p.t.c, &err)
	p.t.setDone(p.index, false)
	return nil
}

// Always "known": a piece that isn't recorded is simply not there, so an
// opened torrent is never re-hashed from start to end.
// After a panic: "unknown", so the library doesn't trust the piece.
func (p blobPiece) Completion() (c storage.Completion) {
	defer recoverTo(p.t.c, nil)
	return storage.Completion{Ok: true, Complete: p.t.isDone(p.index)}
}

// ── bitmap helpers (pure) ────────────────────────────────────────────────────

func bitmapLen(pieces int) int { return (pieces + 7) / 8 }

func bitGet(b []byte, i int) bool {
	if i < 0 || i/8 >= len(b) {
		return false
	}
	return b[i/8]&(1<<(uint(i)%8)) != 0
}

func bitSet(b []byte, i int, v bool) {
	if i < 0 || i/8 >= len(b) {
		return
	}
	if v {
		b[i/8] |= 1 << (uint(i) % 8)
	} else {
		b[i/8] &^= 1 << (uint(i) % 8)
	}
}

// loadBitmap reads a saved bitmap; anything of the wrong size counts as empty.
func loadBitmap(path string, pieces int) []byte {
	want := bitmapLen(pieces)
	b, err := os.ReadFile(path)
	if err != nil || len(b) != want {
		return make([]byte, want)
	}
	return b
}
