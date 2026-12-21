"""Publish a GitHub release for the tagged commit, with its build files.

Checks first and publishes nothing when one fails:
- the commit is tagged <prefix>X.Y.Z (not a -dev build) and has no uncommitted
  changes,
- every file exists; Android APKs were built with that version (their
  output-metadata.json) and are signed with a release key (not the debug key,
  not unsigned), checked with the SDK's apksigner,
- the release doesn't exist yet.

Then it pushes the tag, creates the release (notes: GitHub's list of changes
since the previous <prefix> tag) and uploads the files, plus SHA256SUMS.txt if
asked. It signs in with the GitHub login Git already has (Git Credential
Manager) or GITHUB_TOKEN, and never prints it.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

from versioning.version import DEFAULT_PREFIX, from_git, is_release

API = "https://api.github.com"


class ReleaseError(Exception):
    """A check failed: nothing was published."""


@dataclass
class Asset:
    path: Path
    name: str = ""  # the download's name; the file's own name when empty

    def __post_init__(self) -> None:
        self.path = Path(self.path)
        self.name = self.name or self.path.name


@dataclass
class Release:
    root: Path = Path(".")
    prefix: str = DEFAULT_PREFIX
    assets: list[Asset] = field(default_factory=list)
    apk_dir: Path | None = None  # all APKs there matching apk_glob are uploaded
    apk_glob: str = "*-release.apk"
    title: str = "{tag}"  # {tag} and {version} are filled in
    checksums: bool = False
    sdk_dir: Path | None = None  # Android SDK, for apksigner; found if None

    # ── checks ──

    def version(self) -> str:
        version = from_git(self.root, self.prefix)
        if version is None or not is_release(version):
            raise ReleaseError(
                f"This commit is version {version or 'unknown'}, not a release: tag "
                f"it first (git tag {self.prefix}X.Y.Z), then build again."
            )
        if _git(self.root, "status", "--porcelain", "--untracked-files=no"):
            raise ReleaseError(
                "There are uncommitted changes: commit them, tag, and rebuild."
            )
        return version

    def files(self, version: str) -> list[Asset]:
        files = list(self.assets)
        for asset in files:
            if not asset.path.is_file():
                raise ReleaseError(f"{asset.path} not found: build it first.")
        if self.apk_dir is not None:
            built = apk_version(self.apk_dir)
            if built != version:
                raise ReleaseError(
                    f"The APKs are version {built or 'unknown'}, not {version}: "
                    "build them again."
                )
            apks = sorted(Path(self.apk_dir).glob(self.apk_glob))
            if not apks:
                raise ReleaseError(f"No signed APKs in {self.apk_dir}: build them.")
            check_signed(apks, self.sdk_dir or find_sdk(self.root))
            files += [Asset(p) for p in apks]
        names = [a.name for a in files]
        if len(set(names)) != len(names):
            raise ReleaseError(f"Two files would get the same name: {names}")
        if not files:
            raise ReleaseError("Nothing to upload.")
        return files

    # ── publishing ──

    def publish(self, log=print) -> str:
        """Check, then publish. Returns the release's web address."""
        version = self.version()
        files = self.files(version)
        tag = f"{self.prefix}{version}"
        gh = GitHub(repo_slug(self.root), github_token())
        if gh.release_exists(tag):
            raise ReleaseError(f"Release {tag} already exists on GitHub.")

        log(f"Pushing tag {tag}...")
        subprocess.run(["git", "push", "origin", tag], cwd=self.root, check=True)
        body = {
            "tag_name": tag,
            "name": self.title.format(tag=tag, version=version),
            "generate_release_notes": True,
        }
        previous = previous_tag(self.root, self.prefix, tag)
        if previous:  # not some other prefix's tags in between
            body["previous_tag_name"] = previous
        rel = gh.call(f"{API}/repos/{gh.slug}/releases", json.dumps(body).encode())
        log(f"Release created: {rel['html_url']}")
        upload = rel["upload_url"].split("{")[0]
        for asset in files:
            size = asset.path.stat().st_size / 1e6
            log(f"Uploading {asset.name} ({size:.0f} MB)...")
            gh.call(
                f"{upload}?name={asset.name}",
                asset.path.read_bytes(),
                "application/octet-stream",
            )
        if self.checksums:
            sums = "".join(
                f"{hashlib.sha256(a.path.read_bytes()).hexdigest()}  {a.name}\n"
                for a in files
            )
            gh.call(f"{upload}?name=SHA256SUMS.txt", sums.encode(), "text/plain")
        log("Done.")
        return rel["html_url"]


# ── git ──


def _git(root: Path, *args: str) -> str:
    out = subprocess.run(
        ["git", *args], cwd=root, capture_output=True, text=True, check=True
    )
    return out.stdout.strip()


def previous_tag(root: Path, prefix: str, tag: str) -> str | None:
    tags = _git(root, "tag", "--list", f"{prefix}[0-9]*", "--sort=-v:refname")
    older = [t for t in tags.split() if t != tag]
    return older[0] if older else None


def repo_slug(root: Path) -> str:
    url = _git(root, "remote", "get-url", "origin")
    m = re.search(r"github\.com[:/](.+?)(?:\.git)?/?$", url)
    if not m:
        raise ReleaseError(f"origin is not a GitHub repo: {url}")
    return m.group(1)


def github_token() -> str:
    if os.environ.get("GITHUB_TOKEN"):
        return os.environ["GITHUB_TOKEN"]
    out = subprocess.run(
        ["git", "credential", "fill"],
        input="protocol=https\nhost=github.com\n\n",
        capture_output=True,
        text=True,
    ).stdout
    for line in out.splitlines():
        if line.startswith("password="):
            return line.split("=", 1)[1]
    raise ReleaseError("No GitHub login found: sign in with Git, or set GITHUB_TOKEN.")


# ── Android ──


def apk_version(apk_dir: Path) -> str | None:
    """versionName the APKs in `apk_dir` were built with (Gradle's
    output-metadata.json), None if missing or mixed."""
    meta = Path(apk_dir) / "output-metadata.json"
    if not meta.is_file():
        return None
    elements = json.loads(meta.read_text(encoding="utf-8")).get("elements", [])
    names = {e.get("versionName") for e in elements}
    return names.pop() if len(names) == 1 else None


def find_sdk(root: Path) -> Path | None:
    """ANDROID_HOME / ANDROID_SDK_ROOT, else sdk.dir from a local.properties in
    `root` or one folder below it."""
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(var):
            return Path(os.environ[var])
    for props in [Path(root) / "local.properties", *Path(root).glob("*/local.properties")]:
        if props.is_file():
            for line in props.read_text(encoding="utf-8").splitlines():
                if line.startswith("sdk.dir="):
                    value = line.split("=", 1)[1]
                    return Path(value.replace("\\:", ":").replace("\\\\", "\\"))
    return None


def apksigner(sdk: Path | None) -> Path | None:
    if sdk is None:
        return None
    name = "apksigner.bat" if sys.platform == "win32" else "apksigner"
    tools = sorted(Path(sdk).glob(f"build-tools/*/{name}"))
    return tools[-1] if tools else None


def check_signed(apks: list[Path], sdk: Path | None) -> None:
    """Every APK must carry a release key: never the debug key, never none."""
    tool = apksigner(sdk)
    if tool is None:
        raise ReleaseError("apksigner not found (Android SDK build-tools).")
    for apk in apks:
        out = subprocess.run(
            [str(tool), "verify", "--print-certs", str(apk)],
            capture_output=True,
            text=True,
        )
        if out.returncode != 0 or "CN=Android Debug" in out.stdout:
            raise ReleaseError(f"{apk.name} isn't signed with a release key.")


# ── GitHub API ──


class GitHub:
    def __init__(self, slug: str, token: str) -> None:
        self.slug = slug
        self._headers = {
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "User-Agent": "versioning",
        }

    def call(
        self, url: str, data: bytes, content_type: str = "application/json"
    ) -> dict:
        headers = {**self._headers, "Content-Type": content_type}
        req = urllib.request.Request(url, data=data, method="POST", headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=3600) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            raise ReleaseError(f"GitHub refused {url}: {e.code} {e.read()[:300]!r}")

    def release_exists(self, tag: str) -> bool:
        url = f"{API}/repos/{self.slug}/releases/tags/{tag}"
        req = urllib.request.Request(url, headers=self._headers)
        try:
            urllib.request.urlopen(req, timeout=60).close()
            return True
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return False
            raise ReleaseError(f"GitHub: {e.code} checking {tag}")
