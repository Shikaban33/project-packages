"""Hatchling build hook: puts the desktop sidecar exe into the wheel and tags the wheel for Windows x64.

The exe is not in git. It comes from ``../go/build/desktop/torrentengine.exe`` (what
``go/build-desktop.sh`` writes for windows/amd64), or from the path in ``TORRENT_ENGINE_EXE``.
A normal wheel build fails without it, so a wheel never ships without the engine. Editable installs
don't need it (``exe_path()`` then raises a clear error).
"""

from __future__ import annotations

import os
from pathlib import Path

from hatchling.builders.hooks.plugin.interface import BuildHookInterface

WHEEL_TAG = "py3-none-win_amd64"
EXE_IN_WHEEL = "torrent_engine/bin/torrentengine.exe"
# What go/build-desktop.sh writes for windows/amd64, relative to torrent-engine/
DEFAULT_EXE = Path("go", "build", "desktop", "torrentengine.exe")


class CustomBuildHook(BuildHookInterface):
    def initialize(self, version: str, build_data: dict) -> None:
        if self.target_name != "wheel" or version == "editable":
            return
        override = os.environ.get("TORRENT_ENGINE_EXE")
        if override:
            exe = Path(override)
        else:
            exe = Path(self.root).parent / DEFAULT_EXE
        exe = exe.resolve()
        if not exe.is_file():
            raise FileNotFoundError(
                f"torrentengine.exe not found at {exe}. Build it first "
                "(bash torrent-engine/go/build-desktop.sh) or set TORRENT_ENGINE_EXE, "
                "and build the wheel straight from the source folder (uv build --wheel)."
            )
        build_data["force_include"][str(exe)] = EXE_IN_WHEEL
        build_data["pure_python"] = False
        build_data["tag"] = WHEEL_TAG
