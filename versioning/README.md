# versioning

Versions from git tags, so a project never edits a version number by hand, and
GitHub releases of the tagged builds. One rule for Python and for Gradle
(Android), so an app's exe and its APKs always carry the same version.

## The rule

A project tags its releases `<prefix>X.Y.Z`, e.g. `v2.1.0`, or `app-v1.0.0`
when a repo holds several things tagged separately. Tags with another prefix
are ignored.

| Commit you build | Version | Version code |
|---|---|---|
| tagged `v2.1.0` | `2.1.0` | 2010000 |
| 5 commits after it | `2.1.0-dev.5` | 2010005 |
| tagged `v2.1.1` | `2.1.1` | 2010100 |
| no tag (or no git) | the fallback, `0.0.0` | 1 |

The version code (Android's `versionCode`) is
`major*1_000_000 + minor*10_000 + patch*100 + dev count` (at most 99), so it
grows with every release and every dev build after one. Minor and patch must
stay below 100.

## Python

No dependencies (standard library only), Python 3.10+.

Install from this repo:

```bash
uv add "versioning @ git+https://github.com/Shikaban33/project-packages@versioning-v0.1.1#subdirectory=versioning"
```

```python
from versioning import current, version_code, write_version_file

version = current(prefix="v", fallback="0.0.0")   # "2.1.0" or "2.1.0-dev.5"
code = version_code(version)                      # 2010000

# A program that can't run git later (e.g. a PyInstaller exe): bake it in
write_version_file("myapp/_build_version.py", version)
```

Command line:

```bash
versioning version                      # 2.1.0
versioning version --code               # 2010000
versioning version --prefix app-v --fallback 0.1.0
```

## Gradle (Android)

Copy [`gradle/versioning.gradle.kts`](gradle/versioning.gradle.kts) into the
project (e.g. `gradle/versioning.gradle.kts`), then in the app module:

```kotlin
apply(from = rootProject.file("gradle/versioning.gradle.kts"))
val tagVersionName = extra["tagVersionName"] as String
val tagVersionCode = extra["tagVersionCode"] as Int

android {
    defaultConfig {
        versionName = tagVersionName
        versionCode = tagVersionCode
    }
}
```

Settings, in `gradle.properties` or with `-P`:

| Property | Default | |
|---|---|---|
| `versioning.prefix` | `v` | the tag prefix, e.g. `app-v` |
| `versioning.fallback` | `0.0.0` | the version without a tag |
| `versioning.version` | | use this instead of the tags (e.g. in CI) |

## Releasing

```bash
git tag v2.2.0                      # tag last, on the commit to release
# build everything (the builds pick up 2.2.0)
versioning publish --asset dist/MyApp_V2.2.0.exe=MyApp.exe \
                   --apk-dir android/app/build/outputs/apk/release \
                   --title "MyApp {version}" --checksums
```

`publish` checks everything first and publishes nothing if a check fails:

- The commit must be tagged (not a `-dev` build) and committed.
- Every file must exist, and no two downloads can share a name.
- The APKs must be that version (Gradle's `output-metadata.json`).
- Every APK must be signed with a release key, never the debug key and never
  unsigned. This uses the Android SDK's `apksigner`; the SDK is found from
  `ANDROID_HOME` or `sdk.dir` in a `local.properties`.
- The release must not exist yet.

Then it pushes the tag, creates the GitHub release and uploads the files, plus
`SHA256SUMS.txt` with `--checksums`. The release notes are GitHub's list of
changes since the previous tag with the same prefix. It signs in with the
GitHub login Git already has (Git Credential Manager), or `GITHUB_TOKEN`, and
never prints it.

Upload a file under a fixed name (`--asset dist/MyApp_V2.2.0.exe=MyApp.exe`)
to get a link that always gives the newest one:
`https://github.com/<owner>/<repo>/releases/latest/download/MyApp.exe`.

## Tests

```bash
PYTHONPATH=src python -m unittest discover -s tests
```

They use throwaway git repos and never talk to GitHub.

## Releasing this package

Tag `versioning-vX.Y.Z` and push it. Projects install that tag, so update
`version` in `pyproject.toml` to match first.
