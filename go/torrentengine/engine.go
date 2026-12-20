// Package torrentengine is a BitTorrent streaming engine for Android: a thin streaming
// layer of our own on top of github.com/anacrolix/torrent (MPL-2.0, upstream,
// unmodified), bound to Android with gomobile.
//
// The exported API uses only types gomobile can bind (numbers, strings, bools,
// byte slices, errors and pointers to the structs below).
//
// Safety rules kept here (see torrent-engine/README.md, "Safety"):
//   - The VPN gate: while the network is not allowed NO torrent client exists,
//     so there is no socket that could send anything. With bind addresses set,
//     every socket (peers over TCP and uTP, DHT, UDP and HTTP trackers, web
//     seeds) is bound to them; a family without an address is switched off.
//   - No LAN discovery, no UPnP/NAT-PMP, no WebRTC/WebTorrent.
//   - Nothing is downloaded unless a reader or a preload asks for it, and both
//     refuse files whose extension is not in Config.AllowedExtensions.
//   - Data lives in one blob per torrent (blobstore.go): no file of a torrent
//     ever exists on disk under its own name.
package torrentengine

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"os"
	"path/filepath"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/anacrolix/dht/v2"
	"github.com/anacrolix/dht/v2/krpc"
	"github.com/anacrolix/torrent"
	"github.com/anacrolix/torrent/metainfo"
	"golang.org/x/time/rate"
)

// Config is set once, before NewClient.
type Config struct {
	// Piece data: one "<infohash>.go" folder per torrent (the stream cache).
	DataDir string
	// Saved .torrent files, "<infohash>.torrent": a reopened torrent needs no metadata fetch.
	MetaDir string
	// DHT routing table between runs ("dht.nodes").
	StateDir string
	// Upload limit in KB/s, 0 = none. Change later with Client.SetUploadLimit.
	UploadLimitKbps int
	// False: nothing may use the network (e.g. "torrents only over a VPN" and no VPN is up). See Client.SetNetwork.
	NetworkAllowed bool
	// Local addresses every socket is bound to (the VPN's), comma separated; "" = any interface.
	BindAddresses string
	// Extensions (comma separated, no dot) of the files that may be read or
	// preloaded; "" = any. Everything else is never asked for.
	AllowedExtensions string
	// Peer connections per torrent.
	MaxConnections int
	// Upper bound of the read-ahead after the reading position, bytes.
	ReadaheadBytes int64
	// True: reads return only hash-checked data (whole verified pieces). False
	// (the default): "responsive" reads return bytes as soon as their 16 KiB
	// blocks arrive, before the piece's hash check: faster to start and after a
	// seek, but a bad peer's data can reach the player (a glitch, not a crash).
	VerifiedReads bool
	// Log the library's debug output.
	Debug bool
}

// NewConfig returns the defaults.
func NewConfig() *Config {
	return &Config{
		NetworkAllowed: true,
		MaxConnections: 50,
		ReadaheadBytes: 32 << 20,
	}
}

// Client owns the torrents. The anacrolix client under it exists only while
// the network is allowed, and is rebuilt when the bind addresses change.
type Client struct {
	cfg     Config
	store   *blobStore
	allowed map[string]bool
	up      *rate.Limiter

	mu       sync.Mutex
	cl       *torrent.Client
	torrents map[metainfo.Hash]*Torrent
	netOK    bool
	bind     string
	problem  string
	closed   bool
	// Running .torrent downloads (OpenURL): cancelled when the gate closes or the bind addresses change
	fetches map[uint64]context.CancelCauseFunc
	fetchID uint64

	// The last panic turned into an error ("" = none since the engine last started).
	// Atomic, not under mu: set from any goroutine, also one that may hold mu.
	lastPanic atomic.Pointer[string]

	// Read from library callbacks, which may run under the library's lock: never take mu there.
	byHash sync.Map // metainfo.Hash → *Torrent
}

// NewClient prepares the folders and, if the network is allowed, starts the engine.
func NewClient(cfg *Config) (c *Client, err error) {
	defer recoverTo(nil, &err)
	if cfg == nil || cfg.DataDir == "" {
		return nil, errors.New("torrentengine: DataDir is required")
	}
	c = &Client{
		cfg:      *cfg,
		store:    newBlobStore(cfg.DataDir),
		allowed:  parseExtensions(cfg.AllowedExtensions),
		up:       rate.NewLimiter(rate.Inf, 0),
		torrents: map[metainfo.Hash]*Torrent{},
		netOK:    cfg.NetworkAllowed,
		bind:     cfg.BindAddresses,
		fetches:  map[uint64]context.CancelCauseFunc{},
	}
	c.store.c = c
	if c.cfg.MaxConnections <= 0 {
		c.cfg.MaxConnections = 50
	}
	if c.cfg.ReadaheadBytes <= 0 {
		c.cfg.ReadaheadBytes = 32 << 20
	}
	for _, d := range []string{cfg.DataDir, cfg.MetaDir, cfg.StateDir} {
		if d != "" {
			if err := os.MkdirAll(d, 0o700); err != nil {
				return nil, err
			}
		}
	}
	c.applyUploadLimit(cfg.UploadLimitKbps)
	c.mu.Lock()
	defer c.mu.Unlock()
	c.restartLocked()
	return c, nil
}

// SetNetwork is the VPN gate. allowed=false closes every socket at once
// (opened torrents stay, and wait). A change of bindAddresses rebuilds the
// sockets on the new addresses before anything is sent.
func (c *Client) SetNetwork(allowed bool, bindAddresses string) {
	defer recoverTo(c, nil)
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed || (allowed == c.netOK && bindAddresses == c.bind && (c.cl != nil) == allowed) {
		return
	}
	// A running .torrent download must not outlive the gate, nor stay on the old addresses
	if !allowed {
		c.cancelFetchesLocked(errNetworkNotAllowed)
	} else if bindAddresses != c.bind {
		c.cancelFetchesLocked(errNetworkChanged)
	}
	c.netOK, c.bind = allowed, bindAddresses
	c.restartLocked()
}

var (
	errNetworkNotAllowed = errors.New("torrentengine: the network is not allowed")
	errNetworkChanged    = errors.New("torrentengine: the network changed during the download")
	errClientClosed      = errors.New("torrentengine: client closed")
)

func (c *Client) cancelFetchesLocked(cause error) {
	for id, cancel := range c.fetches {
		cancel(cause)
		delete(c.fetches, id)
	}
}

// NetworkAllowed reports the gate's state.
func (c *Client) NetworkAllowed() bool {
	defer recoverTo(c, nil)
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.netOK
}

// Running reports whether sockets exist (the gate is open and the engine started).
func (c *Client) Running() bool {
	defer recoverTo(c, nil)
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.cl != nil
}

// Problem is why the engine isn't running although the network is allowed,
// or else the last internal error (a recovered panic) since the engine last
// started; "" when fine.
func (c *Client) Problem() (p string) {
	defer recoverTo(c, nil)
	c.mu.Lock()
	p = c.problem
	c.mu.Unlock()
	if p == "" {
		if s := c.lastPanic.Load(); s != nil {
			p = *s
		}
	}
	return p
}

// SetUploadLimit sets the upload limit in KB/s (0 = none).
func (c *Client) SetUploadLimit(kbps int) {
	defer recoverTo(c, nil)
	c.applyUploadLimit(kbps)
}

func (c *Client) applyUploadLimit(kbps int) {
	if b := uploadLimitBytes(kbps); b > 0 {
		if c.up.Burst() < 1<<20 {
			c.up.SetBurst(1 << 20)
		}
		c.up.SetLimit(rate.Limit(b))
	} else {
		c.up.SetLimit(rate.Inf)
	}
}

// SaveState stores the DHT routing table, so the next start doesn't begin from the bootstrap hosts.
func (c *Client) SaveState() {
	defer recoverTo(c, nil)
	c.mu.Lock()
	defer c.mu.Unlock()
	c.saveDhtLocked()
}

// Close stops everything. Data and metadata stay on disk.
func (c *Client) Close() {
	defer recoverTo(c, nil)
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return
	}
	c.closed = true
	c.cancelFetchesLocked(errClientClosed)
	c.stopLocked()
	for _, t := range c.torrents {
		t.markClosed()
	}
	c.torrents = map[metainfo.Hash]*Torrent{}
}

// Open adds a torrent (or returns the one already open) and never waits for
// the network. Give a magnet link, or the bytes of a .torrent file, or both.
// trackers: extra announce URLs, one per line.
func (c *Client) Open(magnet string, torrentBytes []byte, trackers string) (t *Torrent, err error) {
	defer recoverTo(c, &err)
	src, err := parseSource(magnet, torrentBytes, splitTrackers(trackers))
	if err != nil {
		return nil, err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return nil, errClientClosed
	}
	if old := c.torrents[src.hash]; old != nil {
		old.mergeTrackers(src.trackers)
		old.mergePeers(src.peers)
		// A later open may bring the metadata the first one lacked (a magnet
		// first, its .torrent a moment later): install it like a first open would
		if src.infoBytes != nil {
			if err := old.addInfoBytes(src.infoBytes, "torrent"); err != nil {
				return nil, err
			}
		}
		old.retain()
		return old, nil
	}
	t = newTorrent(c, src)
	if t.src.infoBytes == nil && c.cfg.MetaDir != "" {
		if b := loadSavedInfo(c.metaPath(src.hash), src.hash); b != nil {
			t.src.infoBytes = b
			t.metaFrom = "cache"
		}
	}
	if t.src.infoBytes != nil {
		if _, err := t.setInfoBytes(t.src.infoBytes, t.metaFrom); err != nil {
			return nil, err
		}
		if t.metaFrom == "torrent" && c.cfg.MetaDir != "" {
			saveInfo(c.metaPath(src.hash), t.src.infoBytes, src.trackers)
		}
	}
	c.torrents[src.hash] = t
	c.byHash.Store(src.hash, t)
	if c.cl != nil {
		t.attach(c.cl)
	}
	return t, nil
}

func (c *Client) metaPath(h metainfo.Hash) string {
	return filepath.Join(c.cfg.MetaDir, hex.EncodeToString(h[:])+".torrent")
}

func (c *Client) dhtPath() string {
	if c.cfg.StateDir == "" {
		return ""
	}
	return filepath.Join(c.cfg.StateDir, "dht.nodes")
}

// restartLocked brings the library client in line with netOK/bind: stop it,
// and start a new one if the network is allowed.
func (c *Client) restartLocked() {
	c.stopLocked()
	c.problem = ""
	c.lastPanic.Store(nil)
	if !c.netOK || c.closed {
		return
	}
	cl, err := c.newLibClient()
	if err != nil {
		// Typically: the bind address is gone (VPN just dropped). Stay stopped; nothing leaks.
		c.problem = err.Error()
		slog.Warn("torrentengine: engine not started", "err", err)
		return
	}
	c.cl = cl
	for _, t := range c.torrents {
		t.attach(cl)
	}
}

func (c *Client) stopLocked() {
	if c.cl == nil {
		return
	}
	c.saveDhtLocked()
	for _, t := range c.torrents {
		t.detach()
	}
	cl := c.cl
	c.cl = nil
	cl.Close()
}

func (c *Client) saveDhtLocked() {
	path := c.dhtPath()
	if c.cl == nil || path == "" {
		return
	}
	var nodes []krpc.NodeInfo
	for _, s := range c.cl.DhtServers() {
		if w, ok := s.(torrent.AnacrolixDhtServerWrapper); ok {
			nodes = append(nodes, w.Nodes()...)
		}
	}
	if len(nodes) == 0 {
		return
	}
	tmp := path + ".tmp"
	if err := dht.WriteNodesToFile(nodes, tmp); err == nil {
		_ = os.Rename(tmp, path)
	}
}

// newLibClient builds the anacrolix client for the current bind addresses.
func (c *Client) newLibClient() (*torrent.Client, error) {
	cfg := torrent.NewDefaultClientConfig()
	cfg.DataDir = c.cfg.DataDir
	cfg.DefaultStorage = c.store
	cfg.ListenPort = 0
	// Safety: no router ports, no LAN broadcast, no WebRTC
	cfg.NoDefaultPortForwarding = true
	cfg.LocalServiceDiscovery = nil
	cfg.DisableWebtorrent = true
	// No seeding beyond what streaming needs: peers are served while we
	// download, and a complete torrent stops uploading
	cfg.Seed = false
	cfg.NoUpload = false
	cfg.UploadRateLimiter = c.up
	cfg.EstablishedConnsPerTorrent = c.cfg.MaxConnections
	cfg.HalfOpenConnsPerTorrent = c.cfg.MaxConnections / 2
	level := slog.LevelWarn
	if c.cfg.Debug {
		level = slog.LevelDebug
	}
	cfg.Slogger = slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: level}))
	cfg.Callbacks.CompletedHandshake = func(_ *torrent.PeerConn, ih torrent.InfoHash) {
		// Runs on a library goroutine: a panic here would end the process
		defer recoverTo(c, nil)
		if t, ok := c.byHash.Load(ih); ok {
			t.(*Torrent).markPeer()
		}
	}

	v4, v6, bound := bindHosts(c.bind)
	if bound {
		if v4 == "" && v6 == "" {
			return nil, fmt.Errorf("no usable bind address in %q", c.bind)
		}
		cfg.DisableIPv4 = v4 == ""
		cfg.DisableIPv6 = v6 == ""
		cfg.ListenHost = func(network string) (host string) {
			defer recoverTo(c, nil)
			if strings.HasSuffix(network, "6") {
				return v6
			}
			return v4
		}
		// Outgoing TCP: the library's own dialer can't be given a local
		// address, so it is replaced below by bound ones
		cfg.DialForPeerConns = false
		b := binder{v4: v4, v6: v6, c: c}
		cfg.TrackerDialContext = b.dialContext
		cfg.HTTPDialContext = b.dialContext
		cfg.TrackerListenPacket = b.listenPacket
	}

	saved := loadDhtNodes(c.dhtPath())
	cfg.DhtStartingNodes = func(network string) dht.StartingNodesGetter {
		return func() (out []dht.Addr, err error) {
			defer recoverTo(c, &err)
			for _, a := range saved {
				if (a.IP.To4() != nil) == !strings.HasSuffix(network, "6") {
					out = append(out, dht.NewAddr(a))
				}
			}
			global, err := dht.GlobalBootstrapAddrs(network)
			out = append(out, global...)
			if len(out) > 0 {
				err = nil
			}
			return out, err
		}
	}

	cl, err := torrent.NewClient(cfg)
	if err != nil {
		return nil, err
	}
	if bound {
		b := binder{v4: v4, v6: v6, c: c}
		// uTP dials from the bound UDP sockets the client listens on
		for _, l := range cl.Listeners() {
			if d, ok := l.(torrent.Dialer); ok && strings.HasPrefix(l.Addr().Network(), "udp") {
				cl.AddDialer(d)
			}
		}
		if v4 != "" {
			cl.AddDialer(torrent.NetworkDialer{Network: "tcp4", Dialer: b.peerDialer(v4)})
		}
		if v6 != "" {
			cl.AddDialer(torrent.NetworkDialer{Network: "tcp6", Dialer: b.peerDialer(v6)})
		}
	}
	return cl, nil
}

func loadDhtNodes(path string) []*net.UDPAddr {
	if path == "" {
		return nil
	}
	nodes, err := dht.ReadNodesFromFile(path)
	if err != nil {
		return nil
	}
	var out []*net.UDPAddr
	for _, n := range nodes {
		if a := n.Addr.UDP(); a != nil && a.Port != 0 {
			out = append(out, a)
		}
	}
	return out
}

// binder makes sockets bound to the VPN's addresses. Its functions run on
// library goroutines, so they recover from panics (c: where to report them).
type binder struct {
	v4, v6 string
	c      *Client
}

func (b binder) peerDialer(host string) *net.Dialer {
	return &net.Dialer{
		LocalAddr:     &net.TCPAddr{IP: net.ParseIP(host)},
		FallbackDelay: -1,
		KeepAlive:     -1,
	}
}

// dialContext dials TCP from a bound address: IPv4 first, then IPv6.
func (b binder) dialContext(ctx context.Context, network, addr string) (conn net.Conn, err error) {
	defer recoverTo(b.c, &err)
	if !strings.HasPrefix(network, "tcp") {
		return nil, fmt.Errorf("torrentengine: unbound %s dial refused", network)
	}
	var lastErr error = errors.New("torrentengine: no bind address")
	try := func(host, family string) (net.Conn, error) {
		d := net.Dialer{LocalAddr: &net.TCPAddr{IP: net.ParseIP(host)}, FallbackDelay: -1}
		return d.DialContext(ctx, family, addr)
	}
	if b.v4 != "" && network != "tcp6" {
		conn, err := try(b.v4, "tcp4")
		if err == nil {
			return conn, nil
		}
		lastErr = err
	}
	if b.v6 != "" && network != "tcp4" {
		conn, err := try(b.v6, "tcp6")
		if err == nil {
			return conn, nil
		}
		lastErr = err
	}
	return nil, lastErr
}

// listenPacket opens the UDP socket of the UDP trackers on a bound address.
func (b binder) listenPacket(network, _ string) (pc net.PacketConn, err error) {
	defer recoverTo(b.c, &err)
	host, family := b.v4, "udp4"
	if network == "udp6" || host == "" {
		host, family = b.v6, "udp6"
	}
	if host == "" {
		return nil, errors.New("torrentengine: no bind address for " + network)
	}
	return net.ListenPacket(family, net.JoinHostPort(host, "0"))
}

// source is what a torrent is opened from.
type source struct {
	hash     metainfo.Hash
	name     string
	trackers []string
	webseeds []string
	// Peers named by the magnet ("x.pe"), "ip:port"; added on every attach
	peers     []string
	infoBytes []byte
}

func parseSource(magnet string, torrentBytes []byte, extraTrackers []string) (*source, error) {
	src := &source{}
	haveHash := false
	if len(torrentBytes) > 0 {
		mi, err := metainfo.Load(strings.NewReader(string(torrentBytes)))
		if err != nil {
			return nil, fmt.Errorf("torrentengine: bad .torrent: %w", err)
		}
		src.hash = mi.HashInfoBytes()
		src.infoBytes = mi.InfoBytes
		for _, tier := range mi.UpvertedAnnounceList() {
			src.trackers = append(src.trackers, tier...)
		}
		src.webseeds = mi.UrlList
		haveHash = true
	}
	if strings.TrimSpace(magnet) != "" {
		m, err := metainfo.ParseMagnetV2Uri(strings.TrimSpace(magnet))
		if err != nil {
			return nil, fmt.Errorf("torrentengine: bad magnet: %w", err)
		}
		if !m.InfoHash.Ok {
			return nil, errors.New("torrentengine: the magnet has no v1 info hash")
		}
		if haveHash && m.InfoHash.Value != src.hash {
			return nil, errors.New("torrentengine: the .torrent is not the magnet's torrent")
		}
		src.hash = m.InfoHash.Value
		src.name = m.DisplayName
		src.trackers = append(src.trackers, m.Trackers...)
		src.webseeds = append(src.webseeds, m.Params["ws"]...)
		src.peers = parsePeerAddrs(m.Params["x.pe"])
		haveHash = true
	}
	if !haveHash {
		return nil, errors.New("torrentengine: nothing to open")
	}
	src.trackers = splitTrackers(strings.Join(append(src.trackers, extraTrackers...), "\n"))
	return src, nil
}

// loadSavedInfo returns the info dictionary of a saved .torrent if it is really that torrent's.
func loadSavedInfo(path string, want metainfo.Hash) []byte {
	mi, err := metainfo.LoadFromFile(path)
	if err != nil || mi.HashInfoBytes() != want {
		return nil
	}
	return mi.InfoBytes
}

func saveInfo(path string, infoBytes []byte, trackers []string) {
	mi := metainfo.MetaInfo{InfoBytes: infoBytes}
	if len(trackers) > 0 {
		mi.AnnounceList = [][]string{trackers}
	}
	tmp := path + ".tmp"
	f, err := os.Create(tmp)
	if err != nil {
		return
	}
	err = mi.Write(f)
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		os.Remove(tmp)
		return
	}
	_ = os.Rename(tmp, path)
}

// recoverTo turns a panic into an error (or drops it) and reports it through
// c.Problem (c may be nil). Every exported call, every goroutine of ours and
// every function of ours the library calls (callbacks, dialers, storage)
// defers it, so a bug there can't end the app's process. Use it only as
// "defer recoverTo(...)": recover works only in a deferred call. A panic in
// one of the library's own goroutines, outside our functions, still ends the
// process (README, "Safety").
func recoverTo(c *Client, err *error) {
	r := recover()
	if r == nil {
		return
	}
	slog.Error("torrentengine: panic", "panic", r, "stack", string(debug.Stack()))
	e := fmt.Errorf("torrentengine: internal error (panic): %v", r)
	if err != nil {
		*err = e
	}
	if c != nil {
		msg := e.Error()
		c.lastPanic.Store(&msg)
	}
}

func msSince(t time.Time) int64 { return time.Since(t).Milliseconds() }
