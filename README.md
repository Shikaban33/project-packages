# project-packages

Shared packages used by several of my projects (NyaaTorrent, Trixx, ...).
Each package lives in its own folder, is self-contained, and is released on
its own.

| Package | What it is | Used by |
|---|---|---|
| [`torrent-engine/`](torrent-engine/) | Streaming torrent engine: Go core, Android library (Maven `io.github.shikaban33:torrent-engine`), desktop sidecar | NyaaTorrent, Trixx |
| [`versioning/`](versioning/) | Versions from git tags (`vX.Y.Z`) for Python and Gradle builds, and GitHub releases of the tagged builds | NyaaTorrent, Trixx |
| [`release-picker/`](release-picker/) | Release-name parsing, ranking and the "Watch" pick for torrent apps: plain Kotlin/JVM (Maven `io.github.shikaban33:release-picker`) | Trixx (NyaaTorrent later, with its own name parser) |

## Conventions

- **One folder per package**, with its own README, build files and tests. A
  package that needs another depends on the other's published release, not on
  its files.
- **Tags are per package:** `<package>-vX.Y.Z`, e.g. `torrent-engine-v0.3.0`,
  `versioning-v0.1.0`. A package's workflow runs only for its own prefix
  (`.github/workflows/<package>-*.yml`, `on: push: tags: ["<package>-v*"]`).
- **Versions** follow [semantic versioning](https://semver.org): the last number
  for fixes, the middle one for new features, the first for breaking changes.

## Layout of the Gradle build

The Android/Kotlin packages are modules of one root Gradle build (packages in other languages, such as
Python, keep their own build files in their folder):

```
settings.gradle.kts         include(":<package>"), one line per Android/Kotlin package
build.gradle.kts            plugins only (apply false)
gradle/libs.versions.toml   versions shared by all modules (same as the apps')
gradle.properties           pins org.gradle.java.home to Android Studio's JDK (CI overrides it)
gradlew, gradle/wrapper/    the Gradle wrapper (run from the repository root)
<package>/                  one folder per package, with its own README.md
.github/workflows/<package>-publish.yml   one publish workflow per package
```

`local.properties` (with `sdk.dir=...`) is not committed: create it, or let Android Studio do it.

## Use an Android package in an app

Maven packages go to GitHub Packages as `io.github.shikaban33:<package>:<version>`
(`https://maven.pkg.github.com/Shikaban33/project-packages`). GitHub Packages needs a token even to download.

1. Make a GitHub **personal access token (classic)** with `read:packages` (and `write:packages` to publish
   by hand). Put it in `~/.gradle/gradle.properties` (your user folder, **not** a project):

   ```properties
   gpr.user=Shikaban33
   gpr.key=ghp_xxxxxxxxxxxxxxxxxxxx
   ```

   CI sets the environment variables `GITHUB_ACTOR` and `GITHUB_TOKEN` instead.
2. The app's `settings.gradle.kts`:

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
               content { includeGroup("io.github.shikaban33") }
           }
       }
   }
   ```
3. `implementation("io.github.shikaban33:torrent-engine:0.2.0")` (or through the version catalog).

A CI workflow in another repository reads the package with its own `GITHUB_TOKEN` only after the package
allows it: package page on GitHub → Package settings → **Manage Actions access** → add that repository (Read).

## Release a package

Push a tag `<package>-v<version>`:

```bash
git tag torrent-engine-v0.2.1
git push origin torrent-engine-v0.2.1
```

The package's workflow (`.github/workflows/<package>-publish.yml`) tests, builds and publishes that version
(it can also be started by hand from the Actions tab). A version can't be published twice: bump it. Then raise
the version in the apps (Trixx: `gradle/libs.versions.toml`).

## Local development: work on a package and an app at once

Apps use the published artifact by default. To build an app against this checkout instead (nothing
published), the app includes this repository as a Gradle **composite build** and Gradle substitutes
`io.github.shikaban33:<package>` with the module built from source. It is opt-in, through Gradle properties
(`~/.gradle/gradle.properties`, or `-P...` on the command line):

```properties
packages.useLocal=true
# optional, default ../project-packages (relative to the app's root)
packages.local=../project-packages
```

The app's `settings.gradle.kts` (Trixx has this):

```kotlin
if (providers.gradleProperty("packages.useLocal").orNull == "true") {
    includeBuild(providers.gradleProperty("packages.local").getOrElse("../project-packages"))
}
```

Substitution works because each module sets `group = "io.github.shikaban33"` and its project name is the
artifact id. Building `torrent-engine` from source needs its Go toolchain (see its README), or
`-PtorrentEngine.goAar=<prebuilt torrentengine.aar>` (path relative to `torrent-engine/`).
