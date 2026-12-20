package torrentengine

import (
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// maxTorrentFileBytes caps a downloaded .torrent file (real ones are far smaller).
const maxTorrentFileBytes = 16 << 20

// OpenURL downloads a .torrent file from an http(s) URL and opens it (see
// Open). The download uses the same rules as every other socket of the
// engine: it is refused while the network is not allowed, and with bind
// addresses set its connection is bound to them. A redirect to a magnet link
// opens that magnet instead. trackers: extra announce URLs, one per line.
// Blocks up to timeoutMs: call it off the main thread.
func (c *Client) OpenURL(rawURL string, trackers string, timeoutMs int) (t *Torrent, err error) {
	defer recoverTo(&err)
	body, magnet, err := c.fetchTorrent(rawURL, time.Duration(timeoutMs)*time.Millisecond)
	if err != nil {
		return nil, err
	}
	return c.Open(magnet, body, trackers)
}

// fetchTorrent returns the .torrent bytes at rawURL, or the magnet link it redirects to.
func (c *Client) fetchTorrent(rawURL string, timeout time.Duration) (body []byte, magnet string, err error) {
	u, err := url.Parse(strings.TrimSpace(rawURL))
	if err != nil || !httpScheme(u.Scheme) || u.Host == "" {
		return nil, "", errors.New("torrentengine: not an http(s) URL")
	}
	c.mu.Lock()
	allowed, bind, closed := c.netOK, c.bind, c.closed
	c.mu.Unlock()
	if closed {
		return nil, "", errors.New("torrentengine: client closed")
	}
	if !allowed {
		return nil, "", errors.New("torrentengine: the network is not allowed")
	}
	dial := (&net.Dialer{Timeout: 30 * time.Second}).DialContext
	if v4, v6, bound := bindHosts(bind); bound {
		if v4 == "" && v6 == "" {
			return nil, "", fmt.Errorf("torrentengine: no usable bind address in %q", bind)
		}
		dial = binder{v4: v4, v6: v6}.dialContext
	}
	if timeout <= 0 {
		timeout = 30 * time.Second
	}
	transport := &http.Transport{
		Proxy:               nil, // no proxy from the environment: the connection must stay bound
		DialContext:         dial,
		TLSHandshakeTimeout: 15 * time.Second,
		ForceAttemptHTTP2:   true,
	}
	defer transport.CloseIdleConnections()
	client := &http.Client{
		Timeout:   timeout,
		Transport: transport,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if strings.EqualFold(req.URL.Scheme, "magnet") {
				magnet = req.URL.String()
				return http.ErrUseLastResponse
			}
			if !httpScheme(req.URL.Scheme) {
				return fmt.Errorf("torrentengine: redirect to %q refused", req.URL.Scheme)
			}
			if len(via) >= 10 {
				return errors.New("torrentengine: too many redirects")
			}
			return nil
		},
	}
	resp, err := client.Get(u.String())
	if err != nil {
		return nil, "", fmt.Errorf("torrentengine: download failed: %w", err)
	}
	defer resp.Body.Close()
	if magnet != "" {
		return nil, magnet, nil
	}
	if resp.StatusCode != http.StatusOK {
		return nil, "", fmt.Errorf("torrentengine: download failed: HTTP %d", resp.StatusCode)
	}
	body, err = io.ReadAll(io.LimitReader(resp.Body, maxTorrentFileBytes+1))
	if err != nil {
		return nil, "", fmt.Errorf("torrentengine: download failed: %w", err)
	}
	if len(body) > maxTorrentFileBytes {
		return nil, "", errors.New("torrentengine: the .torrent file is too large")
	}
	if len(body) == 0 {
		return nil, "", errors.New("torrentengine: the .torrent file is empty")
	}
	return body, "", nil
}

func httpScheme(s string) bool {
	return strings.EqualFold(s, "http") || strings.EqualFold(s, "https")
}
