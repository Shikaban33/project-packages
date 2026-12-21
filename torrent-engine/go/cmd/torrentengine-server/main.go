// Command torrentengine-server runs the torrent engine (../../torrentengine) as
// a separate local process with a loopback HTTP API, for desktop apps that
// can't load the gomobile .aar (e.g. the NyaaTorrent Windows app). The wire
// protocol is in PROTOCOL.md next to this file.
//
// Build (pure Go, no C compiler):
//
//	CGO_ENABLED=0 go build -tags "nowebtorrent nosqlite" ./cmd/torrentengine-server
package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"time"

	"torrentengine/torrentengine"
)

// version is set at build time: -ldflags "-X main.version=0.2.0".
var version = "dev"

// defaultExtensions is the video list of PROTOCOL.md.
const defaultExtensions = "3gp,avi,flv,m2ts,m4v,mkv,mov,mp4,mpeg,mpg,ogm,ts,webm,wmv"

func main() {
	os.Exit(run(os.Args[1:], os.Stdin, os.Stdout, os.Stderr, nil))
}

// handshake is the one line printed to stdout when the server is ready.
type handshake struct {
	Port    int    `json:"port"`
	Token   string `json:"token"`
	Version string `json:"version"`
}

// run is the whole program. stdin EOF (unless -no-stdin-watch), POST
// /shutdown, an interrupt signal or stop (tests; may be nil) end it.
func run(args []string, stdin io.Reader, stdout, stderr io.Writer, stop <-chan struct{}) int {
	fs := flag.NewFlagSet("torrentengine-server", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dataDir := fs.String("data", "", "piece data folder (the stream cache), required")
	metaDir := fs.String("meta", "", "saved .torrent files folder (optional)")
	stateDir := fs.String("state", "", "state folder: DHT nodes (optional)")
	exts := fs.String("extensions", defaultExtensions, "comma separated extensions that may be streamed or preloaded; * = any file")
	uploadKbps := fs.Int("upload-kbps", 0, "upload limit in KB/s, 0 = none")
	maxConns := fs.Int("max-conns", 50, "peer connections per torrent")
	readahead := fs.Int64("readahead", 32<<20, "upper bound of the read-ahead after the reading position, bytes")
	verified := fs.Bool("verified", false, "reads return only hash-checked pieces")
	debug := fs.Bool("debug", false, "debug logging")
	noStdin := fs.Bool("no-stdin-watch", false, "don't exit when stdin reaches EOF")
	noNetwork := fs.Bool("no-network", false, "start with the network gate closed (open it with POST /network)")
	bind := fs.String("bind", "", "local addresses every socket is bound to, comma separated (\"\" = any)")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if *dataDir == "" || fs.NArg() > 0 {
		fmt.Fprintln(stderr, "torrentengine-server: -data is required (and no positional arguments)")
		fs.Usage()
		return 2
	}

	level := slog.LevelInfo
	if *debug {
		level = slog.LevelDebug
	}
	log := slog.New(slog.NewTextHandler(stderr, &slog.HandlerOptions{Level: level}))
	slog.SetDefault(log)

	cfg := torrentengine.NewConfig()
	cfg.DataDir = *dataDir
	cfg.MetaDir = *metaDir
	cfg.StateDir = *stateDir
	cfg.UploadLimitKbps = *uploadKbps
	cfg.MaxConnections = *maxConns
	cfg.ReadaheadBytes = *readahead
	cfg.VerifiedReads = *verified
	cfg.Debug = *debug
	cfg.NetworkAllowed = !*noNetwork
	cfg.BindAddresses = *bind
	cfg.AllowedExtensions = extensionsFlag(*exts)

	client, err := torrentengine.NewClient(cfg)
	if err != nil {
		fmt.Fprintln(stderr, "torrentengine-server:", err)
		return 1
	}
	token, err := newToken()
	if err != nil {
		client.Close()
		fmt.Fprintln(stderr, "torrentengine-server:", err)
		return 1
	}
	s := newServer(client, cfg.AllowedExtensions, token)

	// Loopback only
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		client.Close()
		fmt.Fprintln(stderr, "torrentengine-server:", err)
		return 1
	}
	hs := &http.Server{
		Handler:           s.handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       2 * time.Minute,
		ErrorLog:          slog.NewLogLogger(log.Handler(), slog.LevelDebug),
	}
	served := make(chan error, 1)
	go func() { served <- hs.Serve(ln) }()

	line, _ := json.Marshal(handshake{Port: ln.Addr().(*net.TCPAddr).Port, Token: token, Version: version})
	if _, err := fmt.Fprintf(stdout, "%s\n", line); err != nil {
		slog.Error("torrentengine-server: handshake not written", "err", err)
	}
	slog.Info("torrentengine-server: ready", "port", ln.Addr().(*net.TCPAddr).Port, "version", version)

	if !*noStdin {
		go func() {
			_, _ = io.Copy(io.Discard, stdin)
			slog.Info("torrentengine-server: stdin closed")
			s.requestShutdown()
		}()
	}
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, os.Interrupt)
	defer signal.Stop(sig)

	select {
	case <-s.shutdown:
	case <-sig:
	case <-stop:
	case err := <-served:
		slog.Error("torrentengine-server: HTTP server stopped", "err", err)
	}

	// Clean shutdown: no new requests, end the streams, then save state and close the engine
	s.beginClose()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	if err := hs.Shutdown(ctx); err != nil {
		_ = hs.Close()
	}
	cancel()
	client.SaveState()
	client.Close()
	slog.Info("torrentengine-server: stopped")
	return 0
}

// extensionsFlag turns the -extensions flag into Config.AllowedExtensions ("" = any file).
func extensionsFlag(v string) string {
	v = strings.TrimSpace(v)
	if v == "*" || v == "" {
		return ""
	}
	return v
}

func newToken() (string, error) {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		return "", errors.New("no random token: " + err.Error())
	}
	return hex.EncodeToString(b), nil
}
