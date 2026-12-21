package torrentengine

import (
	"net"
	"net/netip"
	"path"
	"strings"
)

// Pure helpers: no network, no torrent client. Covered by plan_test.go.

// byteRange is [Start, Start+Length) inside one file.
type byteRange struct {
	Start, Length int64
}

// startRanges are the parts of a file fetched before playback: its head, its
// tail (players read the index at the end first: MKV cues, MP4 moov) and the
// resume point. Ranges are clipped to the file; empty ones are dropped, and a
// range inside an earlier one is dropped too.
func startRanges(fileSize, head, tail, resumeAt, resumeBytes int64) []byteRange {
	var out []byteRange
	add := func(start, length int64) {
		if start < 0 {
			length += start
			start = 0
		}
		if start >= fileSize {
			return
		}
		if length > fileSize-start {
			length = fileSize - start
		}
		if length <= 0 {
			return
		}
		for _, r := range out {
			if start >= r.Start && start+length <= r.Start+r.Length {
				return
			}
		}
		out = append(out, byteRange{start, length})
	}
	add(0, head)
	if tail > 0 {
		add(fileSize-tail, tail)
	}
	if resumeBytes > 0 && resumeAt > 0 {
		add(resumeAt, resumeBytes)
	}
	return out
}

// pieceSpan is the pieces [begin, end) holding the torrent bytes [off, off+length).
func pieceSpan(off, length, pieceLength int64) (begin, end int) {
	if length <= 0 || pieceLength <= 0 {
		return 0, 0
	}
	return int(off / pieceLength), int((off+length-1)/pieceLength) + 1
}

const (
	readaheadStart = 2 << 20
	readaheadFloor = 1 << 20
)

// growingReadahead: right after a seek only a little is wanted, so the piece
// under the reader doesn't compete with a whole window; it grows as reading
// continues, up to max.
func growingReadahead(contiguousStart, pos, max int64) int64 {
	if max < readaheadFloor {
		max = readaheadFloor
	}
	read := pos - contiguousStart
	if read < 0 {
		read = 0
	}
	ra := readaheadStart + 2*read
	if ra > max || ra < 0 {
		ra = max
	}
	return ra
}

// parseExtensions turns "mkv, .MP4" into a set {"mkv", "mp4"}; nil means "any file".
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

// fileAllowed: only the LAST extension counts, so "movie.mkv.exe" is not a video.
func fileAllowed(filePath string, allowed map[string]bool) bool {
	if allowed == nil {
		return true
	}
	ext := strings.ToLower(strings.TrimPrefix(path.Ext(strings.ReplaceAll(filePath, "\\", "/")), "."))
	return ext != "" && allowed[ext]
}

// bindHosts picks the IPv4 and the IPv6 address to bind to from a list
// ("10.8.0.2,fd00::2"). Link-local and unparsable entries are skipped. With an
// empty list nothing is bound (any interface). bound reports whether the list
// asked for binding at all: when it did and a family has no address, that
// family must be switched off rather than left unbound.
func bindHosts(list string) (v4, v6 string, bound bool) {
	for _, s := range strings.FieldsFunc(list, func(r rune) bool { return r == ',' || r == ' ' || r == '\n' || r == ';' }) {
		bound = true
		if i := strings.IndexByte(s, '%'); i >= 0 {
			s = s[:i]
		}
		ip := net.ParseIP(strings.Trim(s, "[]"))
		if ip == nil || ip.IsLinkLocalUnicast() || ip.IsUnspecified() {
			continue
		}
		if ip4 := ip.To4(); ip4 != nil {
			if v4 == "" {
				v4 = ip4.String()
			}
		} else if v6 == "" {
			v6 = ip.String()
		}
	}
	return
}

// uploadLimitBytes: KB/s to bytes/s; 0 or less means no limit (returns 0).
func uploadLimitBytes(kbps int) int {
	if kbps <= 0 {
		return 0
	}
	return kbps * 1024
}

// splitTrackers reads one tracker URL per line; only udp, http and https
// announce URLs are kept (no ws/wss: WebRTC is off).
func splitTrackers(lines string) []string {
	var out []string
	seen := map[string]bool{}
	for _, l := range strings.Split(lines, "\n") {
		l = strings.TrimSpace(l)
		low := strings.ToLower(l)
		if !(strings.HasPrefix(low, "udp://") || strings.HasPrefix(low, "http://") || strings.HasPrefix(low, "https://")) {
			continue
		}
		if seen[l] {
			continue
		}
		seen[l] = true
		out = append(out, l)
	}
	return out
}

// parsePeerAddrs keeps the usable "x.pe" peers of a magnet (BEP 9): a numeric
// IP and a port, IPv6 in brackets ("[2001:db8::1]:6881"). Host names are
// dropped (resolving them would be a DNS lookup outside the bound sockets), as
// are a missing or zero port, unspecified and link-local addresses and
// duplicates. The result
// is in "ip:port" form, IPv6 bracketed, IPv4-mapped IPv6 turned into IPv4.
func parsePeerAddrs(list []string) []string {
	var out []string
	seen := map[string]bool{}
	for _, s := range list {
		ap, err := netip.ParseAddrPort(strings.TrimSpace(s))
		if err != nil {
			continue
		}
		ip := ap.Addr().Unmap()
		if !ip.IsValid() || ip.IsUnspecified() || ip.IsLinkLocalUnicast() || ip.Zone() != "" || ap.Port() == 0 {
			continue
		}
		a := netip.AddrPortFrom(ip, ap.Port()).String()
		if seen[a] {
			continue
		}
		seen[a] = true
		out = append(out, a)
	}
	return out
}
