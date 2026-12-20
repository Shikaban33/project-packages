package torrentengine

import (
	"reflect"
	"testing"
)

func TestStartRanges(t *testing.T) {
	const mb = 1 << 20
	got := startRanges(100*mb, 5*mb, 4*mb, 50*mb, 5*mb)
	want := []byteRange{{0, 5 * mb}, {96 * mb, 4 * mb}, {50 * mb, 5 * mb}}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v want %v", got, want)
	}
	// A small file: the head covers everything, tail and resume are dropped
	if got := startRanges(3*mb, 5*mb, 4*mb, 1*mb, 5*mb); !reflect.DeepEqual(got, []byteRange{{0, 3 * mb}}) {
		t.Fatalf("small file: %v", got)
	}
	// The tail is clipped to the file; the resume point is clipped to the end
	if got := startRanges(10*mb, 1*mb, 20*mb, 9*mb, 5*mb); !reflect.DeepEqual(got, []byteRange{{0, 1 * mb}, {0, 10 * mb}}) {
		t.Fatalf("clipped: %v", got)
	}
	if got := startRanges(0, 5, 5, 0, 0); len(got) != 0 {
		t.Fatalf("empty file: %v", got)
	}
	if got := startRanges(10*mb, 1*mb, 0, 0, 5*mb); !reflect.DeepEqual(got, []byteRange{{0, 1 * mb}}) {
		t.Fatalf("no tail, no resume: %v", got)
	}
}

func TestPieceSpan(t *testing.T) {
	for _, c := range []struct{ off, length, pl int64; b, e int }{
		{0, 1, 100, 0, 1}, {0, 100, 100, 0, 1}, {0, 101, 100, 0, 2}, {99, 2, 100, 0, 2}, {250, 100, 100, 2, 4}, {5, 0, 100, 0, 0},
	} {
		if b, e := pieceSpan(c.off, c.length, c.pl); b != c.b || e != c.e {
			t.Errorf("pieceSpan(%d,%d,%d) = %d,%d want %d,%d", c.off, c.length, c.pl, b, e, c.b, c.e)
		}
	}
}

func TestGrowingReadahead(t *testing.T) {
	const mb = 1 << 20
	if got := growingReadahead(1000, 1000, 32*mb); got != readaheadStart {
		t.Errorf("right after a seek: %d", got)
	}
	if got := growingReadahead(0, 4*mb, 32*mb); got != 10*mb {
		t.Errorf("after 4 MB: %d", got)
	}
	if got := growingReadahead(0, 100*mb, 32*mb); got != 32*mb {
		t.Errorf("capped: %d", got)
	}
	if got := growingReadahead(0, 0, 0); got != readaheadFloor {
		t.Errorf("floor: %d", got)
	}
}

// Safety: only the last extension counts, so disguised programs are refused.
func TestFileAllowed(t *testing.T) {
	allowed := parseExtensions("mkv, .MP4,avi")
	for name, want := range map[string]bool{
		"Show/S01E01.mkv": true, "a/b/Movie.MP4": true, "movie.mkv.exe": false, "setup.exe": false,
		"pack.rar": false, "noext": false, "dir.mkv/readme.txt": false, `win\path\x.avi`: true, ".mkv": true,
	} {
		if got := fileAllowed(name, allowed); got != want {
			t.Errorf("fileAllowed(%q) = %v want %v", name, got, want)
		}
	}
	if !fileAllowed("anything.exe", parseExtensions("")) {
		t.Error("an empty list means any file")
	}
}

// Safety: the VPN gate's addresses. A family without an address must not fall back to "any".
func TestBindHosts(t *testing.T) {
	for _, c := range []struct {
		in, v4, v6 string
		bound      bool
	}{
		{"", "", "", false},
		{"10.8.0.2", "10.8.0.2", "", true},
		{"10.8.0.2,fd00::2", "10.8.0.2", "fd00::2", true},
		{"fe80::1%tun0, fd00::2%tun0", "", "fd00::2", true},
		{"127.0.0.1", "127.0.0.1", "", true},
		{"garbage", "", "", true},
		{"0.0.0.0", "", "", true},
		{"10.0.0.1 10.0.0.2", "10.0.0.1", "", true},
	} {
		v4, v6, bound := bindHosts(c.in)
		if v4 != c.v4 || v6 != c.v6 || bound != c.bound {
			t.Errorf("bindHosts(%q) = %q,%q,%v want %q,%q,%v", c.in, v4, v6, bound, c.v4, c.v6, c.bound)
		}
	}
}

func TestUploadLimitBytes(t *testing.T) {
	if uploadLimitBytes(0) != 0 || uploadLimitBytes(-5) != 0 || uploadLimitBytes(100) != 102400 {
		t.Fatal("uploadLimitBytes")
	}
}

func TestSplitTrackers(t *testing.T) {
	got := splitTrackers("udp://a:1/announce\n\n http://b/announce \nwss://c\nudp://a:1/announce\nmagnet:x\nHTTPS://d/announce")
	want := []string{"udp://a:1/announce", "http://b/announce", "HTTPS://d/announce"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v", got)
	}
}

func TestBitmap(t *testing.T) {
	b := make([]byte, bitmapLen(10))
	if len(b) != 2 {
		t.Fatal("len")
	}
	bitSet(b, 9, true)
	bitSet(b, 0, true)
	bitSet(b, 100, true) // out of range: ignored
	if !bitGet(b, 9) || !bitGet(b, 0) || bitGet(b, 1) || bitGet(b, 100) || bitGet(b, -1) {
		t.Fatal("get")
	}
	bitSet(b, 9, false)
	if bitGet(b, 9) {
		t.Fatal("clear")
	}
}
