"""torrent-engine: the streaming torrent engine's desktop sidecar for Python apps.

The wheel carries ``torrentengine.exe`` (Windows x64). Start it as a child process and talk to it over the
sidecar protocol (``torrent-engine/go/cmd/torrentengine-server/PROTOCOL.md`` in the source repository); this
package only finds the binary, it has no protocol client.

    import subprocess
    import torrent_engine

    proc = subprocess.Popen([str(torrent_engine.exe_path()), ...], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
"""

from __future__ import annotations

from importlib.metadata import PackageNotFoundError, version
from pathlib import Path

__all__ = ["ENGINE_VERSION", "__version__", "exe_path"]

try:
    __version__: str = version("torrent-engine")
except PackageNotFoundError:  # a source checkout that isn't installed
    __version__ = "0+unknown"

# The bundled exe is built from the same tag as this package, so it reports this version in its handshake.
ENGINE_VERSION: str = __version__

_EXE = Path(__file__).resolve().parent / "bin" / "torrentengine.exe"


def exe_path() -> Path:
    """Return the path of the bundled ``torrentengine.exe``.

    Raises ``FileNotFoundError`` when the binary isn't there, e.g. a source checkout or an editable
    install (the exe is only added when the wheel is built).
    """
    if not _EXE.is_file():
        raise FileNotFoundError(
            f"torrent-engine {__version__}: the sidecar binary is missing ({_EXE}). "
            "Install the released wheel (torrent_engine-<version>-py3-none-win_amd64.whl), "
            "or build one with the exe (torrent-engine/README.md, 'Python')."
        )
    return _EXE
