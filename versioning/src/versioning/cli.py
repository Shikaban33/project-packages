"""versioning command line.

    versioning version [--prefix v] [--code] [--root .]
    versioning publish [--prefix v] [--asset FILE[=NAME]]... [--apk-dir DIR]
                   [--apk-glob "*-release.apk"] [--title "{tag}"] [--checksums]
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from versioning.release import Asset, Release, ReleaseError
from versioning.version import DEFAULT_FALLBACK, DEFAULT_PREFIX, current, version_code


def _asset(spec: str) -> Asset:
    path, _, name = spec.partition("=")
    return Asset(Path(path), name)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="versioning", description=__doc__.split("\n")[0])
    sub = parser.add_subparsers(dest="command", required=True)

    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--prefix", default=DEFAULT_PREFIX, help="tag prefix (v)")
    common.add_argument("--root", type=Path, default=Path("."), help="the git repo")

    v = sub.add_parser("version", parents=[common], help="print the version")
    v.add_argument("--code", action="store_true", help="print the version code")
    v.add_argument("--fallback", default=DEFAULT_FALLBACK)

    p = sub.add_parser("publish", parents=[common], help="publish a GitHub release")
    p.add_argument("--asset", action="append", default=[], type=_asset,
                   metavar="FILE[=NAME]", help="a file to upload (repeatable)")
    p.add_argument("--apk-dir", type=Path, help="Gradle's APK output folder")
    p.add_argument("--apk-glob", default="*-release.apk")
    p.add_argument("--title", default="{tag}", help="release name ({tag}, {version})")
    p.add_argument("--checksums", action="store_true", help="add SHA256SUMS.txt")

    args = parser.parse_args(argv)
    if args.command == "version":
        version = current(args.root, args.prefix, args.fallback)
        print(version_code(version) if args.code else version)
        return 0

    release = Release(
        root=args.root,
        prefix=args.prefix,
        assets=args.asset,
        apk_dir=args.apk_dir,
        apk_glob=args.apk_glob,
        title=args.title,
        checksums=args.checksums,
    )
    try:
        release.publish(log=lambda line: print(line, flush=True))
    except ReleaseError as e:
        print(e, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
