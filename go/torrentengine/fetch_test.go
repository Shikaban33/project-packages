package torrentengine

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

// A .torrent download (OpenURL) that is still running when the VPN gate closes
// is cut off at once with the gate's error, not left to finish or time out.
// The server is on 127.0.0.1: it sends the headers and then never the body.
func TestTorrentURLFetchIsCutOffWhenTheGateCloses(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/x-bittorrent")
		w.WriteHeader(http.StatusOK)
		w.(http.Flusher).Flush()
		close(started)
		select {
		case <-release:
		case <-r.Context().Done():
		}
	}))
	defer srv.Close()
	defer close(release)

	c, _ := newTestClient(t, nil)
	type result struct {
		tr  *Torrent
		err error
	}
	done := make(chan result, 1)
	go func() {
		tr, err := c.OpenURL(srv.URL+"/a.torrent", "", 60000)
		done <- result{tr, err}
	}()
	select {
	case <-started:
	case res := <-done:
		t.Fatalf("the download ended before the server answered: %v", res.err)
	case <-time.After(10 * time.Second):
		t.Fatal("the download never reached the server")
	}

	cut := time.Now()
	c.SetNetwork(false, "127.0.0.1")
	select {
	case res := <-done:
		if res.err == nil || res.tr != nil {
			t.Fatal("a download cut off by the gate opened a torrent")
		}
		if !errors.Is(res.err, errNetworkNotAllowed) {
			t.Fatalf("error = %v, want the network-not-allowed error", res.err)
		}
		if took := time.Since(cut); took > 5*time.Second {
			t.Fatalf("cut off only after %v", took)
		}
	case <-time.After(15 * time.Second):
		t.Fatal("the download kept running with the gate closed")
	}

	// And with the gate closed a new download is refused before any request
	if _, err := c.OpenURL(srv.URL+"/b.torrent", "", 5000); !errors.Is(err, errNetworkNotAllowed) {
		t.Fatalf("download with the gate closed: %v", err)
	}
}
