# torrent-engine

A BitTorrent **streaming** engine for Android apps. Open any torrent (magnet,
.torrent bytes or file, .torrent URL, bare info hash), list its files, and
read any allowed file at any position while it downloads, either through a
seekable reader or through a `http://127.0.0.1` URL that any player
(ExoPlayer/Media3, VLC, ...) can play and seek.

- Core: [anacrolix/torrent](https://github.com/anacrolix/torrent) (Go, upstream and unmodified) with a thin
  streaming layer of our own (`go/torrentengine`), bound to Android with gomobile.
- API: Kotlin, coroutine-friendly (`suspend`, `Flow`), no Compose, no app-specific types.
- Artifact: `io.github.shikaban33:torrent-engine:<version>` on GitHub Packages
  (`https://maven.pkg.github.com/Shikaban33/project-packages`). minSdk 26.

## 1. Add it to an app

GitHub Packages needs a token even to download, and this repository is private, so the account must be able to
read `Shikaban33/project-packages`.

1. Make a GitHub **personal access token (classic)** with the `read:packages` scope (GitHub → Settings →
   Developer settings → Personal access tokens). For publishing by hand also `write:packages`.
2. Put it in `~/.gradle/gradle.properties` (your user folder, **not** the project):

   ```properties
   gpr.user=Shikaban33
   gpr.key=ghp_xxxxxxxxxxxxxxxxxxxx
   ```

   (or set the environment variables `GITHUB_ACTOR` and `GITHUB_TOKEN`; CI does that).
3. `settings.gradle.kts` of the app:

   ```kotlin
   dependencyResolutionManagement {
       repositories {
           google()
           mavenCentral()
           maven {
               name = "GitHubPackages"
               url = uri("https://maven.pkg.github.com/Shikaban33/project-packages")
               credentials {
                   username = providers.gradleProperty("gpr.user").orElse(providers.environmentVariable("GITHUB_ACTOR")).orNull
                   password = providers.gradleProperty("gpr.key").orElse(providers.environmentVariable("GITHUB_TOKEN")).orNull
               }
               // Only this library comes from here: other lookups don't hit GitHub
               content { includeGroup("io.github.shikaban33") }
           }
       }
   }
   ```
4. `app/build.gradle.kts`:

   ```kotlin
   dependencies {
       implementation("io.github.shikaban33:torrent-engine:0.2.0")
   }
   ```

The library brings its own R8/ProGuard keep rules (`consumer-rules.pro`) and the `INTERNET` permission.
`kotlinx-coroutines-android` comes with it as an `api` dependency.

## 2. Minimal use: magnet → URL → ExoPlayer

```kotlin
// Once per process (e.g. in Application)
val engine = TorrentEngine.create(
    TorrentEngineConfig(
        cacheDir = File(context.cacheDir, "torrents"),     // piece data
        stateDir = File(context.filesDir, "torrent-state"), // saved metadata, DHT nodes
        // fileFilter = FileFilter.VIDEO (default) | FileFilter.ANY | FileFilter.extensions("mkv", "mp4", "srt")
    ),
)

// In a coroutine
val session = engine.open(TorrentSource.Magnet("magnet:?xt=urn:btih:..."))
if (!session.awaitMetadata(timeoutMs = 60_000)) error("no metadata")
val file = session.largestStreamableFile() ?: error("no video in this torrent")
session.preload(file.index, headBytes = 8L shl 20)         // optional: start fetching before the player asks
val url = session.streamUrl(file.index)                     // http://127.0.0.1:<port>/<token>/<hash>/<index>/<name>

val player = ExoPlayer.Builder(context).build()
player.setMediaItem(MediaItem.fromUri(url))
player.prepare()
player.play()

// When done
player.release()
session.close()                 // or session.close(deleteData = true)
```

VLC: `Media(libVlc, Uri.parse(url))`: the URL is already fully percent-encoded (spaces, brackets,
non-ASCII names), so pass it as it is.

### The rest of the API (`io.github.shikaban33.torrentengine`)

| Type | What |
|---|---|
| `TorrentEngine.create(config)` | The engine. `open(source, trackers)` (suspend) / `openBlocking`, `setNetwork(NetworkPolicy)`, `setUploadLimit(kbps)`, `isRunning`, `problem` (why the core isn't running, or the last internal error it recovered from), `saveState()`, `close()`. |
| `TorrentEngineConfig` | `cacheDir`, `stateDir`, `fileFilter`, `network`, `networkUpdates: Flow<NetworkPolicy>?`, `uploadLimitKbps`, `maxConnectionsPerTorrent`, `readAheadBytes`, `extraTrackers`, `debugLogging`, `verifiedReads`. |
| `TorrentSource` | `Magnet(uri, metadata?)`, `TorrentBytes(bytes)`, `TorrentFile(file)`, `TorrentUrl(url, timeoutMs)`, `InfoHash(hash)`; `TorrentSource.parse(text)` guesses. |
| `TorrentSession` | `infoHash`, `name`, `hasMetadata`, `awaitMetadata()`, `files()`, `streamableFiles()`, `largestStreamableFile()`, `openStream(index)`, `preload(index, head, tail, resumeAt, resumeBytes, background)`, `stats()`, `statsFlow()`, `fileBytesCompleted(index)`, `reannounce()`, `cacheEntry`, `streamUrl(index)`, `close(deleteData)`. |
| `TorrentStream` | Seekable blocking reader: `read(position, buffer, offset, length)` (−1 at the end; interrupt → `InterruptedIOException`), `readSuspending(...)`, `inputStream(start)`, `setReadAhead(bytes)`, `setReadAheadSeconds(s, durationMs)`, `close()`. For a Media3 `DataSource` of your own, read from it directly. |
| `Preload` | `totalBytes`, `doneBytes`, `headBytes`, `isDone`, `cancel()`. |
| `TorrentStats` | Peers, seeds, speed, bytes done, metadata source and stage times (metadata, first peer, first data). |
| `NetworkPolicy` / `FileFilter` | See below. |

Errors are `TorrentEngineException` (an `IOException`); `TorrentClosedException` when a session/stream is closed.

Threads: the suspend functions move to `Dispatchers.IO` themselves; `openBlocking`, `awaitMetadataBlocking` and
`TorrentStream.read` block and must not run on the main thread.

The cache is yours to prune: each torrent is one folder `<cacheDir>/<infohash>.go`. Keep the `cacheEntry` of open
sessions when you delete old ones.

## Desktop (sidecar)

Desktop apps that can't load the gomobile `.aar` (e.g. a Python app on Windows) run the same Go
engine as a separate process: `torrentengine-server` (`go/cmd/torrentengine-server`), one pure-Go binary
(`torrentengine.exe` on Windows, ~14 MB). It serves a JSON control API and Range-capable stream URLs on
`127.0.0.1` behind a random token, prints `{"port", "token", "version"}` as one line on stdout when ready, and
exits when its stdin closes. **The wire protocol is in
[`go/cmd/torrentengine-server/PROTOCOL.md`](go/cmd/torrentengine-server/PROTOCOL.md).** The safety rules below
apply unchanged (the extension filter is the `-extensions` flag; `-no-network` and `-bind` are the VPN gate at
start-up).

Build (no C compiler needed, `CGO_ENABLED=0`): `bash torrent-engine/go/build-desktop.sh` runs vet and the tests
(`SKIP_GO_TESTS=1` skips them) and writes `go/build/desktop/torrentengine.exe`; pass other `GOOS/GOARCH` targets
as arguments (`linux/amd64 darwin/arm64`). A `torrent-engine-v*` tag also attaches `torrentengine.exe` to the
GitHub Release of that tag.

### Python

Python apps (Windows x64, Python 3.10+) take the sidecar as a normal dependency instead of downloading the exe:
the wheel `torrent_engine-<version>-py3-none-win_amd64.whl` on the tag's GitHub Release holds `torrentengine.exe`
and finds it for you (stdlib only, no protocol client: the app speaks [`PROTOCOL.md`](go/cmd/torrentengine-server/PROTOCOL.md)).

```bash
uv add "torrent-engine @ https://github.com/Shikaban33/project-packages/releases/download/torrent-engine-v0.3.0/torrent_engine-0.3.0-py3-none-win_amd64.whl"
```

(in `pyproject.toml`: `"torrent-engine @ https://github.com/.../torrent_engine-0.3.0-py3-none-win_amd64.whl"`).
The repository is public, so downloading the wheel needs no token.

```python
import subprocess
import torrent_engine

exe = torrent_engine.exe_path()   # pathlib.Path of the bundled torrentengine.exe
torrent_engine.__version__        # == the release version (also ENGINE_VERSION, what the handshake reports)
proc = subprocess.Popen([str(exe), ...], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
```

`exe_path()` raises `FileNotFoundError` when the binary isn't there (a source checkout or an editable install).

Build the wheel locally (the exe first; `TORRENT_ENGINE_EXE=<path>` picks another exe):

```bash
bash torrent-engine/go/build-desktop.sh                   # go/build/desktop/torrentengine.exe
cd torrent-engine/python && uv build --wheel --out-dir dist
```

The build backend is hatchling; `python/hatch_build.py` adds the exe to the wheel as
`torrent_engine/bin/torrentengine.exe` and sets the platform tag `py3-none-win_amd64`. Build the wheel only
(`--wheel`): an sdist can't carry the exe, and a wheel build without the exe fails. `version` in
`python/pyproject.toml` must equal the tag (`torrent-engine-v0.3.0` ↔ `0.3.0`); the workflow checks it before
anything is published.

## 3. Safety

- **Network gate and VPN binding.** `NetworkPolicy(allowed = false)` closes the Go client itself: no socket exists,
  so nothing can be sent (sessions stay open and reads wait). With `bindAddresses` (e.g. the VPN interface's
  addresses), every socket is bound to them: listening TCP/uTP, outgoing TCP peers, DHT, UDP and HTTP trackers,
  web seeds, and `TorrentSource.TorrentUrl` downloads (a download still running when the gate closes, or when
  the bind addresses change, is cut off and fails). A family (IPv4/IPv6) with no address is switched off; an
  address the device doesn't have keeps the engine stopped (`problem` says why) rather than falling back to "any".
  Feed `networkUpdates` from your VPN monitor. DNS lookups still use the system resolver.
- **No LAN discovery, no UPnP/NAT-PMP, no WebRTC/WebTorrent** (compiled out with the `nowebtorrent` tag).
- **Nothing is fetched unasked.** Only a stream or a preload downloads, and both refuse files the `FileFilter`
  doesn't allow (checked again in Go; only the last extension counts, so `x.mkv.exe` is not a video). Default:
  videos only. `FileFilter.ANY` allows everything: use it only if your app wants that.
- **No `.parts` files, no file of the torrent on disk.** Each torrent is one sparse blob
  `<cacheDir>/<infohash>.go/data` addressed by torrent offset, plus a bitmap of verified pieces. A piece on a file
  boundary still carries a neighbour's bytes (BitTorrent can't avoid that), but they never become a file under
  their own name, so a small `.exe` next to the video is never a file you could open.
- **No seeding.** Uploads happen only while downloading, under `uploadLimitKbps`; a complete torrent stops uploading.
- **The HTTP server** listens on 127.0.0.1 only, and every URL carries a random token.
- **Unverified reads by default.** Bytes are returned as their 16 KiB blocks arrive, before the piece's hash
  check: a bad peer can cause a glitch in playback (not a crash). `verifiedReads = true` returns only hash-checked
  pieces instead. It is off by default because a stream then waits for a whole piece (up to 16 MB on big
  torrents) before its first byte and after every seek, and the risk it removes is a glitch, not a safety issue:
  the bytes only go to the player. A piece that fails its check is fetched again either way.
- **Crashes.** A Go panic is turned into an error (or a dropped call) and reported through `problem`, instead of
  ending the app, wherever the code is ours: every exported call, our own goroutines (metadata watch, preloads,
  delayed data delete, the piece-bitmap flush timer), and every function of ours the library calls (the blob
  storage, dialers and UDP sockets for bound addresses, DHT bootstrap nodes, the handshake callback, the
  read-ahead function). A panic inside the library's own code on its own goroutines (peer connections, request
  scheduling, hashing, trackers, DHT, web seeds, uTP) can't be recovered from outside and still ends the
  process.

## 4. Size per ABI

`libgojni.so` per ABI (built with `nowebtorrent nosqlite`, `-s -w`):

| ABI | `libgojni.so` | compressed in the .aar |
|---|---|---|
| arm64-v8a | 14.1 MB | 5.4 MB |
| armeabi-v7a | 13.6 MB | 5.6 MB |
| x86_64 | 15.3 MB | 5.8 MB |
| x86 | 13.8 MB | 6.0 MB |

Native libraries are stored uncompressed in the APK, so each per-ABI APK grows by the first column. Use ABI splits
(or an App Bundle) so a phone gets only its own. Kotlin code is small (tens of KB).

**Only one gomobile library per app.** gomobile's runtime classes are always `go.Seq` and friends, and its native
library is always `libgojni.so`: two gomobile-built libraries in one APK clash.

## 5. Licences (not legal advice)

The Go core links 49 packages, none with a copyleft licence stronger than MPL-2.0 (`go-licenses report`
for the full list):

| Licence | Modules (main ones) |
|---|---|
| MPL-2.0 | anacrolix/torrent, dht/v2, generics, log, mmsg, multiless, sync, upnp |
| MIT | anacrolix/chansync, go-libutp (bundles libutp), go-utp, missinggo, stm, ...; go.etcd.io/bbolt; lukechampine.com/blake3; ... |
| BSD-3-Clause | golang.org/x/* (crypto, net, sys, time, mobile, ...), RoaringBitmap/roaring/v2, bits-and-blooms/bitset, ... |
| Apache-2.0 | anacrolix/btree, google/btree, mschoch/smat (and roaring, dual) |
| BSD-2-Clause, ISC | pkg/errors; davecgh/go-spew |

Duties for an app that ships it: show these notices (an in-app licences screen), say where the MPL-2.0 sources are
(upstream on GitHub; none is modified), and publish any MPL file you modify.

**Keep the `nosqlite` build tag.** Without it the build pulls `github.com/go-llsqlite/adapter`, which has no
licence file, plus SQLite's C code. Keep `nowebtorrent` too (no pion WebRTC stack, no `-checklinkname=0` hack).

## 6. Building and publishing

### Layout

```
torrent-engine/
  build.gradle.kts         Android library, maven-publish (GitHub Packages)
  consumer-rules.pro       keep rules for apps (gomobile JNI classes)
  src/main/java/...        Kotlin API (io.github.shikaban33.torrentengine)
  go/                      Go core: go.mod, torrentengine/*.go (+ tests), build.sh, env.sh
  go/build/                gomobile output (git-ignored)
  python/                  Python wheel of the desktop sidecar: pyproject.toml, hatch_build.py, src/torrent_engine
```

The Gradle task `:torrent-engine:buildGoAar` runs `go/build.sh` (gomobile bind, four ABIs, Java package
`io.github.shikaban33.torrentengine.gobind`) when the Go sources changed; `unpackGoAar` puts its `classes.jar`
and `jni/<abi>/libgojni.so` into this library. So a fresh checkout builds with plain Gradle **if Go, gomobile,
gobind and the NDK are installed**:

- Go (version in `go/go.mod`), then in `torrent-engine/go`:
  `go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind` (same x/mobile version as go.mod).
- NDK 28.2.13676358 (`sdkmanager "ndk;28.2.13676358"`), with `ANDROID_HOME`/`ANDROID_NDK_HOME` set.
- Windows: Git Bash (found next to `git.exe` on PATH, or `-PtorrentEngine.bash=C:/path/to/bash.exe`).
  On the Windows dev machine, `go/env.sh` points at the user-local toolchain in `%LOCALAPPDATA%\trixx-toolchain`.

Gradle builds skip the Go tests (`-PtorrentEngine.goTests=true` runs them); run them with
`bash torrent-engine/go/build.sh` (vet, test, bind).

**Fallback without Go:** pass a gomobile .aar built elsewhere (e.g. the CI artifact, or `go/build/torrentengine.aar`
from another machine): `-PtorrentEngine.goAar=/path/to/torrentengine.aar`. Nothing Go-related runs then.

### Publish a version

By tag (CI, `.github/workflows/torrent-engine-publish.yml` at the repository root):

```bash
git tag torrent-engine-v0.1.0
git push origin torrent-engine-v0.1.0
```

The workflow first checks that the tag matches `version` in `python/pyproject.toml`, then runs `go vet` and
`go test` on `go/./...` (job `go-test`). After that two independent jobs run: `sidecar` builds
`torrentengine.exe` and the Python wheel (kept as artifacts, both attached to the tag's GitHub Release) and
`publish` runs `go/build.sh` (bind) and publishes `io.github.shikaban33:torrent-engine:0.1.0` with the job's
`GITHUB_TOKEN`. A failed Maven publish doesn't stop the exe. It can also be started by hand
(Actions → "torrent-engine: publish" → version). A version can't be published twice: bump it.

By hand (credentials from `gpr.user`/`gpr.key` or `GITHUB_ACTOR`/`GITHUB_TOKEN`, never in the repo):

```bash
./gradlew :torrent-engine:publishReleasePublicationToGitHubPackagesRepository -PtorrentEngine.version=0.1.1
```

`./gradlew :torrent-engine:publishToMavenLocal` puts it in `~/.m2` for trying it in another app first
(add `mavenLocal()` there).
