"""versioning: versions from git tags, and the release checks (no network:
nothing here talks to GitHub). Uses throwaway git repos in a temp folder."""

import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from versioning import cli
from versioning.release import Asset, Release, ReleaseError, apk_version
from versioning.version import (
    current,
    from_git,
    is_release,
    parse_describe,
    version_code,
    write_version_file,
)


def git(root, *args):
    subprocess.run(
        ["git", "-c", "user.name=t", "-c", "user.email=t@t", *args],
        cwd=root, check=True, capture_output=True,
    )


class Repo:
    def __init__(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        git(self.root, "init", "-q")
        self.n = 0

    def commit(self):
        self.n += 1
        (self.root / "f.txt").write_text(str(self.n))
        git(self.root, "add", "f.txt")
        git(self.root, "commit", "-q", "-m", f"c{self.n}")

    def tag(self, name):
        git(self.root, "tag", name)

    def close(self):
        self._tmp.cleanup()


class Parse(unittest.TestCase):
    def test_describe(self):
        self.assertEqual(parse_describe("v2.1.0-0-gc11d01b\n"), "2.1.0")
        self.assertEqual(parse_describe("v2.1.0-5-gabc1234"), "2.1.0-dev.5")
        self.assertEqual(
            parse_describe("trixx-v1.0.0-2-gabc", prefix="trixx-v"), "1.0.0-dev.2"
        )
        self.assertIsNone(parse_describe("torrent-engine-v0.2.0-0-gabc"))
        self.assertIsNone(parse_describe(""))

    def test_is_release(self):
        self.assertTrue(is_release("2.1.0"))
        self.assertFalse(is_release("2.1.0-dev.3"))
        self.assertFalse(is_release("nonsense"))

    def test_version_code_grows(self):
        order = ["0.1.0", "1.1.2", "2.0.0", "2.1.0", "2.1.0-dev.5", "2.1.1", "3.0.0"]
        codes = [version_code(v) for v in order]
        self.assertEqual(codes, sorted(set(codes)))
        self.assertEqual(version_code("2.1.0"), 2010000)
        self.assertLess(version_code("2.1.0-dev.500"), version_code("2.1.1"))
        self.assertEqual(version_code("junk"), 1)
        with self.assertRaises(ValueError):
            version_code("1.100.0")

    def test_write_version_file(self):
        with tempfile.TemporaryDirectory() as d:
            path = write_version_file(Path(d) / "_v.py", "2.1.0")
            self.assertEqual(path.read_text(), 'VERSION = "2.1.0"\n')


class FromGit(unittest.TestCase):
    def setUp(self):
        self.repo = Repo()
        self.addCleanup(self.repo.close)

    def test_tags_and_dev_builds(self):
        r = self.repo
        r.commit()
        self.assertIsNone(from_git(r.root))
        self.assertEqual(current(r.root, fallback="0.1.0"), "0.1.0")
        r.tag("v1.0.0")
        self.assertEqual(from_git(r.root), "1.0.0")
        r.commit()
        r.commit()
        self.assertEqual(from_git(r.root), "1.0.0-dev.2")

    def test_other_prefixes_dont_count(self):
        r = self.repo
        r.commit()
        r.tag("trixx-v1.0.0")
        r.commit()
        r.tag("torrent-engine-v0.2.0")  # newer, but another prefix
        self.assertEqual(from_git(r.root, prefix="trixx-v"), "1.0.0-dev.1")
        self.assertIsNone(from_git(r.root))  # no plain v tags

    def test_not_a_repo(self):
        with tempfile.TemporaryDirectory() as d:
            self.assertIsNone(from_git(d))

    def test_cli_version(self):
        r = self.repo
        r.commit()
        r.tag("v2.1.0")
        with mock.patch("builtins.print") as out:
            cli.main(["version", "--root", str(r.root)])
            cli.main(["version", "--root", str(r.root), "--code"])
        self.assertEqual([c.args[0] for c in out.call_args_list], ["2.1.0", 2010000])


class ReleaseChecks(unittest.TestCase):
    def setUp(self):
        self.repo = Repo()
        self.addCleanup(self.repo.close)
        self.repo.commit()

    def test_refuses_untagged_dev_and_dirty(self):
        r = self.repo
        rel = Release(root=r.root)
        with self.assertRaisesRegex(ReleaseError, "not a release"):
            rel.version()
        r.tag("v1.0.0")
        self.assertEqual(rel.version(), "1.0.0")
        (r.root / "f.txt").write_text("changed")
        with self.assertRaisesRegex(ReleaseError, "uncommitted"):
            rel.version()
        r.commit()
        with self.assertRaisesRegex(ReleaseError, "1.0.0-dev.1"):
            rel.version()

    def test_files_and_names(self):
        exe = self.repo.root / "App_V1.0.0.exe"
        rel = Release(root=self.repo.root, assets=[Asset(exe, "App.exe")])
        with self.assertRaisesRegex(ReleaseError, "not found"):
            rel.files("1.0.0")
        exe.write_bytes(b"x")
        self.assertEqual([a.name for a in rel.files("1.0.0")], ["App.exe"])
        rel.assets.append(Asset(exe, "App.exe"))
        with self.assertRaisesRegex(ReleaseError, "same name"):
            rel.files("1.0.0")

    def test_apks_must_match_the_version(self):
        apk_dir = self.repo.root / "apk"
        apk_dir.mkdir()
        rel = Release(root=self.repo.root, apk_dir=apk_dir)
        with self.assertRaisesRegex(ReleaseError, "unknown, not 1.0.0"):
            rel.files("1.0.0")
        meta = {"elements": [{"versionName": "0.9.0"}, {"versionName": "0.9.0"}]}
        (apk_dir / "output-metadata.json").write_text(json.dumps(meta))
        self.assertEqual(apk_version(apk_dir), "0.9.0")
        with self.assertRaisesRegex(ReleaseError, "0.9.0, not 1.0.0"):
            rel.files("1.0.0")

    def test_debug_signed_apk_is_refused(self):
        apk_dir = self.repo.root / "apk"
        apk_dir.mkdir()
        meta = {"elements": [{"versionName": "1.0.0"}]}
        (apk_dir / "output-metadata.json").write_text(json.dumps(meta))
        (apk_dir / "App-arm64-v8a-release.apk").write_bytes(b"apk")
        fake = mock.Mock(returncode=0, stdout="Signer #1 certificate DN: CN=Android Debug")
        rel = Release(root=self.repo.root, apk_dir=apk_dir, sdk_dir=self.repo.root)
        with (
            mock.patch("versioning.release.apksigner", return_value=Path("apksigner")),
            mock.patch("versioning.release.subprocess.run", return_value=fake),
        ):
            with self.assertRaisesRegex(ReleaseError, "isn't signed with a release key"):
                rel.files("1.0.0")
        good = mock.Mock(returncode=0, stdout="Signer #1 certificate DN: CN=App")
        with (
            mock.patch("versioning.release.apksigner", return_value=Path("apksigner")),
            mock.patch("versioning.release.subprocess.run", return_value=good),
        ):
            names = [a.name for a in rel.files("1.0.0")]
        self.assertEqual(names, ["App-arm64-v8a-release.apk"])


if __name__ == "__main__":
    unittest.main()
