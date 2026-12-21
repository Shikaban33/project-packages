"""Versions from git tags.

A project tags its releases <prefix>X.Y.Z (e.g. v2.1.0, or trixx-v1.0.0 when a
repo holds several things with their own tags). Every build then gets:

- "2.1.0" on the tagged commit,
- "2.1.0-dev.5" five commits after it (a test build of what comes next),
- the fallback ("0.0.0" by default) when there is no such tag or no git.

version_code() turns that into an always-growing integer (Android's
versionCode): 2.1.0 -> 2010000, 2.1.0-dev.5 -> 2010005, 2.1.1 -> 2010100.
"""

from __future__ import annotations

import re
import subprocess
from pathlib import Path

DEFAULT_PREFIX = "v"
DEFAULT_FALLBACK = "0.0.0"
_VERSION = re.compile(r"^(\d+)\.(\d+)\.(\d+)(?:-dev\.(\d+))?$")


def describe_pattern(prefix: str) -> re.Pattern[str]:
    return re.compile(rf"^{re.escape(prefix)}(\d+)\.(\d+)\.(\d+)-(\d+)-g[0-9a-f]+$")


def parse_describe(described: str, prefix: str = DEFAULT_PREFIX) -> str | None:
    """`git describe --long` output (v2.1.0-5-gabc1234) -> "2.1.0-dev.5"."""
    m = describe_pattern(prefix).match(described.strip())
    if not m:
        return None
    major, minor, patch, ahead = (int(g) for g in m.groups())
    base = f"{major}.{minor}.{patch}"
    return base if ahead == 0 else f"{base}-dev.{ahead}"


def is_release(version: str) -> bool:
    """True for "2.1.0", False for "2.1.0-dev.5" (or anything else)."""
    m = _VERSION.match(version)
    return bool(m) and m.group(4) is None


def version_code(version: str) -> int:
    """major*1_000_000 + minor*10_000 + patch*100 + dev count (at most 99).
    Minor and patch must stay below 100. 1 for anything unparsable."""
    m = _VERSION.match(version)
    if not m:
        return 1
    major, minor, patch, ahead = (int(g or 0) for g in m.groups())
    if minor >= 100 or patch >= 100:
        raise ValueError(f"minor and patch must be below 100: {version}")
    return max(1, major * 1_000_000 + minor * 10_000 + patch * 100 + min(ahead, 99))


def from_git(
    root: str | Path = ".",
    prefix: str = DEFAULT_PREFIX,
) -> str | None:
    """The version of the commit checked out in `root`, None without a tag."""
    try:
        out = subprocess.run(
            ["git", "describe", "--tags", "--long", "--match", f"{prefix}[0-9]*"],
            cwd=root,
            capture_output=True,
            text=True,
            timeout=10,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except (OSError, subprocess.SubprocessError):
        return None
    return parse_describe(out.stdout, prefix) if out.returncode == 0 else None


def current(
    root: str | Path = ".",
    prefix: str = DEFAULT_PREFIX,
    fallback: str = DEFAULT_FALLBACK,
) -> str:
    return from_git(root, prefix) or fallback


def write_version_file(path: str | Path, version: str) -> Path:
    """Bake the version into a Python module (VERSION = "x.y.z") for programs
    that can't ask git when they run, e.g. a PyInstaller exe."""
    path = Path(path)
    path.write_text(f'VERSION = "{version}"\n', encoding="utf-8")
    return path
