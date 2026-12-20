# torrentengine-server: wire protocol (v1)

`torrentengine-server` runs the Go engine (`../../torrentengine`) as a separate local process. Desktop
apps that can't load the gomobile `.aar` use it, such as the NyaaTorrent Windows app (Python). It is a
single pure-Go binary (`CGO_ENABLED=0`, tags `nowebtorrent nosqlite`), for example `torrentengine.exe`.

## Start

```
torrentengine-server -data <dir> [-meta <dir>] [-state <dir>] [-extensions mkv,mp4,...|*]
                     [-upload-kbps N] [-max-conns N] [-readahead BYTES] [-verified] [-debug]
                     [-no-stdin-watch] [-no-network] [-bind <addrs>]
```

- `-extensions`: the default is the video list (`3gp,avi,flv,m2ts,m4v,mkv,mov,mp4,mpeg,mpg,ogm,ts,webm,wmv`).
  `*` means any file.
- `-no-network` starts with the network gate closed (no torrent socket exists until `POST /network`
  opens it), and `-bind 10.8.0.2,fd00::2` binds every socket to those addresses from the start. Use them
  for "torrents only over a VPN": otherwise the engine is already on the network (DHT on any interface)
  before the first `POST /network` arrives.
- When it is ready, it prints **one line** of JSON to stdout and nothing else there:
  `{"port": 51234, "token": "<32 hex chars>", "version": "<engine version>"}`. Logs go to stderr.
- It exits when its stdin reaches EOF. The parent keeps a pipe open, so the server can't outlive the app.
  `-no-stdin-watch` turns this off, for running it by hand.
- It also exits on `POST /<token>/shutdown`. Both ways save state (DHT nodes) first.
- It listens on `127.0.0.1` only. Every path starts with `/<token>/`. A wrong token gets 404.

## Control API (JSON)

Request bodies are JSON. Responses are JSON with status 200. On an error the server answers
4xx/5xx with `{"error": "..."}`: 404 for an unknown handle or file, 403 for a file type that isn't
allowed, 400 for a bad request, 503 when the engine is closed.

A **handle** (int) is one `open`. Opening the same torrent twice gives two handles on one torrent, which
is reference-counted. Every handle must be closed.

| Method, path | Body / query | Response |
|---|---|---|
| `POST /open` | `{"magnet": "...", "torrent": "<base64 .torrent bytes, optional>", "trackers": ["udp://..."]}` | `{"handle": 1, "info_hash": "<40 hex>", "cache_entry": "<infohash>.go"}` |
| `GET /t/{h}` | `?wait_ms=N`: wait up to N ms for metadata (default 0) | `{"info_hash", "name", "has_metadata", "cache_entry", "piece_length", "files": [{"index", "path", "size"}]}`. `files` is empty without metadata. `path` includes the torrent name as its first part (as in libtorrent). Lists all files, including ones not allowed. |
| `GET /t/{h}/stats` | `?file=N` (optional) | `{"has_metadata", "metadata_from", "peers", "seeds", "download_bps", "bytes_completed", "total_bytes", "metadata_ms", "first_peer_ms", "first_data_ms", "waiting_for_network", "problem", "file_bytes_completed"}`. The last field is present only with `file`. `bytes_completed` (whole torrent) also counts written blocks of pieces not hash-checked yet, so it moves as data arrives. `file_bytes_completed` counts hash-checked pieces only: that much of the file is in the cache and survives a close. |
| `POST /t/{h}/preload` | `{"file": N, "head": B, "tail": B, "resume_at": B, "resume_bytes": B, "background": false}` | `{"preload": id}` |
| `GET /p/{id}` | | `{"total", "done", "head", "finished"}` |
| `POST /p/{id}/cancel` | | `{}`. The preload is forgotten. |
| `POST /t/{h}/readahead` | `{"bytes": B}` | `{}`. The upper bound of the read-ahead for this handle's stream readers, both the current ones and future ones. |
| `POST /t/{h}/reannounce` | | `{}` |
| `POST /t/{h}/close` | `{"delete": false}` | `{}`. This also cancels the handle's preloads and ends its open streams. |
| `GET /status` | | `{"running", "problem", "network_allowed", "open_handles"}` |
| `POST /network` | `{"allowed": true, "bind": "10.8.0.2,fd00::2"}` | `{}` |
| `POST /upload-limit` | `{"kbps": N}` | `{}` |
| `POST /save-state` | | `{}` |
| `POST /shutdown` | | `{}`, then the process exits |

## Streams (for the player)

`GET|HEAD /<token>/stream/{h}/{file}/{name}[?client=<id>]`

- `{name}` is the file's base name, percent-encoded. It is ignored, and is only there so players can
  see the extension.
- Supports `Range` (`bytes=a-b`, `bytes=a-`, `bytes=-n`) with 206, 416 and `Accept-Ranges: bytes`. The
  `Content-Type` comes from the extension.
- A read waits for the data to download. Reads are responsive unless the server runs with `-verified`.
- `client` (optional) is a short id of the player making the request, such as `player` for the app's
  own player and `external` for an external one (VLC, mpv). Other query parameters are ignored.
- A newer request for the same `{h}/{file}` with the same `client` value ends the older one that is
  still running, because the player seeked. A request without `client` counts as its own value (the
  same as `client=`), so it only ends other requests without one. Requests with different `client`
  values never end each other: two players can stream the same file at once.
- Returns 404 for an unknown handle or file, or when there is no metadata yet, and 403 for a file
  type that isn't allowed.
