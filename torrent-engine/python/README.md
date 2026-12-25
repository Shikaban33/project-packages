# torrent-engine (Python)

The desktop sidecar of [torrent-engine](../README.md) (`torrentengine.exe`, Windows x64) as a Python package.
The wheel holds the exe; the package only tells you where it is:

```python
import torrent_engine

exe = torrent_engine.exe_path()   # pathlib.Path of the bundled torrentengine.exe
torrent_engine.__version__        # equals the torrent-engine release (tag torrent-engine-v<version>)
```

Start the exe as a child process and talk to it over the sidecar protocol
([`../go/cmd/torrentengine-server/PROTOCOL.md`](../go/cmd/torrentengine-server/PROTOCOL.md)).
`exe_path()` raises `FileNotFoundError` when the binary is missing (a source checkout or an editable install).

Install, build and release: see "Python" in [`../README.md`](../README.md).
