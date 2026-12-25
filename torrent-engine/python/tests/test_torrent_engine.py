"""torrent_engine: finding the bundled sidecar exe, the package version, and the wheel build hook.

Runs in two set-ups, and each test says which one it needs:

- a source checkout (``PYTHONPATH=src python -m unittest discover -s tests -v``): there is no exe, so
  ``exe_path()`` must raise a clear error; the tests of the bundled exe skip.
- an installed wheel (``uv run --no-project --with <wheel> python -m unittest discover -s tests -v``):
  the exe must be there, start, and report the package's version in its handshake.

The build-hook tests need hatchling (``--with hatchling``) and skip without it. Nothing here uses the
network: the exe is started with ``-no-network``.
"""

import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import unittest
from importlib import metadata
from pathlib import Path
from unittest import mock

import torrent_engine

PYTHON_DIR = Path(__file__).resolve().parent.parent
BUNDLED = Path(torrent_engine.__file__).resolve().parent / "bin" / "torrentengine.exe"


def installed_version():
    try:
        return metadata.version("torrent-engine")
    except metadata.PackageNotFoundError:
        return None


def pyproject_version():
    text = (PYTHON_DIR / "pyproject.toml").read_text(encoding="utf-8")
    return re.search(r'^version *= *"(.*)"', text, re.M).group(1)


class Version(unittest.TestCase):
    def test_version_is_the_installed_one_or_unknown(self):
        expected = installed_version() or "0+unknown"
        self.assertEqual(torrent_engine.__version__, expected)

    def test_engine_version_is_the_package_version(self):
        self.assertEqual(torrent_engine.ENGINE_VERSION, torrent_engine.__version__)

    @unittest.skipUnless(installed_version(), "torrent-engine is not installed (source checkout)")
    def test_installed_version_is_pyproject_version(self):
        self.assertEqual(torrent_engine.__version__, pyproject_version())

    def test_public_names(self):
        self.assertEqual(sorted(torrent_engine.__all__), ["ENGINE_VERSION", "__version__", "exe_path"])


class ExePath(unittest.TestCase):
    def test_missing_exe_raises_with_the_path_and_the_version(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp) / "bin" / "torrentengine.exe"
            with mock.patch.object(torrent_engine, "_EXE", missing):
                with self.assertRaises(FileNotFoundError) as caught:
                    torrent_engine.exe_path()
        message = str(caught.exception)
        self.assertIn(str(missing), message)
        self.assertIn(torrent_engine.__version__, message)

    def test_a_folder_named_like_the_exe_is_not_the_exe(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "torrentengine.exe"
            folder.mkdir()
            with mock.patch.object(torrent_engine, "_EXE", folder):
                with self.assertRaises(FileNotFoundError):
                    torrent_engine.exe_path()

    def test_existing_exe_is_returned(self):
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / "torrentengine.exe"
            exe.write_bytes(b"MZ")
            with mock.patch.object(torrent_engine, "_EXE", exe):
                self.assertEqual(torrent_engine.exe_path(), exe)

    def test_exe_is_looked_for_next_to_the_package(self):
        self.assertEqual(torrent_engine._EXE, BUNDLED)

    @unittest.skipIf(BUNDLED.is_file(), "the exe is bundled (installed wheel)")
    def test_source_checkout_has_no_exe(self):
        with self.assertRaises(FileNotFoundError):
            torrent_engine.exe_path()


@unittest.skipUnless(BUNDLED.is_file(), "no bundled exe (source checkout): install the wheel to run these")
class BundledExe(unittest.TestCase):
    def test_exe_path_is_an_absolute_file(self):
        exe = torrent_engine.exe_path()
        self.assertIsInstance(exe, Path)
        self.assertTrue(exe.is_absolute())
        self.assertTrue(exe.is_file())
        self.assertGreater(exe.stat().st_size, 1_000_000)

    @unittest.skipUnless(sys.platform == "win32", "the bundled exe is a Windows binary")
    def test_exe_starts_and_reports_the_package_version(self):
        """PROTOCOL.md "Start": one JSON line {"port", "token", "version"}, and it exits when stdin closes."""
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            proc = subprocess.Popen(
                [str(torrent_engine.exe_path()), "-data", tmp, "-no-network"],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            killer = threading.Timer(30, proc.kill)  # a hung exe must not hang the suite
            killer.start()
            try:
                line = proc.stdout.readline()
                proc.stdin.close()
                code = proc.wait(timeout=30)
            finally:
                killer.cancel()
                if proc.poll() is None:
                    proc.kill()
                    proc.wait()
                proc.stdout.close()
        hello = json.loads(line)
        self.assertIsInstance(hello["port"], int)
        self.assertRegex(hello["token"], r"^[0-9a-f]{32}$")
        self.assertEqual(code, 0)
        # A wheel built by the release workflow carries the exe of its own tag. A wheel built by hand around
        # another exe (TORRENT_ENGINE_EXE) doesn't: TORRENT_ENGINE_TEST_ANY_EXE_VERSION=1 skips this check.
        if os.environ.get("TORRENT_ENGINE_TEST_ANY_EXE_VERSION") != "1":
            self.assertEqual(hello["version"], torrent_engine.ENGINE_VERSION)


def load_hook():
    try:
        import hatchling.builders.hooks.plugin.interface  # noqa: F401
    except ImportError:
        return None
    import importlib.util

    spec = importlib.util.spec_from_file_location("torrent_engine_hatch_build", PYTHON_DIR / "hatch_build.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


HOOK = load_hook()


@unittest.skipUnless(HOOK, "hatchling is not installed (run with: uv run --no-project --with hatchling ...)")
class BuildHook(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        # <tmp>/torrent-engine/python is the project root, as in the repository
        self.root = Path(tmp.name) / "torrent-engine" / "python"
        self.root.mkdir(parents=True)
        self.default_exe = self.root.parent / "go" / "build" / "desktop" / "torrentengine.exe"
        self.other_exe = Path(tmp.name) / "other" / "engine.exe"
        self.other_exe.parent.mkdir()
        self.other_exe.write_bytes(b"MZ other")

    def run_hook(self, version="standard", target="wheel", env=None):
        hook = HOOK.CustomBuildHook(str(self.root), {}, None, None, str(self.root / "dist"), target)
        build_data = {"force_include": {}, "pure_python": True, "tag": None}
        environ = {k: v for k, v in os.environ.items() if k != "TORRENT_ENGINE_EXE"}
        environ.update(env or {})
        with mock.patch.dict(os.environ, environ, clear=True):
            hook.initialize(version, build_data)
        return build_data

    def test_no_exe_fails_and_says_where_it_looked(self):
        with self.assertRaises(FileNotFoundError) as caught:
            self.run_hook()
        message = str(caught.exception)
        self.assertIn(str(self.default_exe.resolve()), message)
        self.assertIn("TORRENT_ENGINE_EXE", message)
        self.assertIn("build-desktop.sh", message)

    def test_default_exe_goes_into_the_wheel_with_the_windows_tag(self):
        self.default_exe.parent.mkdir(parents=True)
        self.default_exe.write_bytes(b"MZ default")
        data = self.run_hook()
        self.assertEqual(
            data["force_include"], {str(self.default_exe.resolve()): "torrent_engine/bin/torrentengine.exe"}
        )
        self.assertEqual(data["tag"], "py3-none-win_amd64")
        self.assertIs(data["pure_python"], False)

    def test_env_var_picks_another_exe(self):
        self.default_exe.parent.mkdir(parents=True)
        self.default_exe.write_bytes(b"MZ default")
        data = self.run_hook(env={"TORRENT_ENGINE_EXE": str(self.other_exe)})
        self.assertEqual(
            data["force_include"], {str(self.other_exe.resolve()): "torrent_engine/bin/torrentengine.exe"}
        )

    def test_env_var_pointing_nowhere_fails_even_with_a_default_exe(self):
        self.default_exe.parent.mkdir(parents=True)
        self.default_exe.write_bytes(b"MZ default")
        with self.assertRaises(FileNotFoundError):
            self.run_hook(env={"TORRENT_ENGINE_EXE": str(self.other_exe.with_name("nope.exe"))})

    def test_editable_install_needs_no_exe(self):
        data = self.run_hook(version="editable")
        self.assertEqual(data, {"force_include": {}, "pure_python": True, "tag": None})

    def test_wheel_path_in_the_package_matches_exe_path(self):
        self.assertEqual(HOOK.EXE_IN_WHEEL, "torrent_engine/bin/torrentengine.exe")
        self.assertEqual(BUNDLED.relative_to(BUNDLED.parents[2]).as_posix(), HOOK.EXE_IN_WHEEL)


if __name__ == "__main__":
    unittest.main()
