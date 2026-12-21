# Working rules for agents (project-packages)

This repository holds Shikaban33's reusable packages. Read `README.md`
first, then the README of the package you work on.

## Packages live here

- Every reusable package lives in this repository, never inside an app repo. To change a package or create
  a new one, work here; then release it and raise the version the apps use.
- **Each package is its own folder** (`<package>/`) with its own `README.md`, build files and tests, its own
  tag `<package>-v<version>` and its own workflow `.github/workflows/<package>-publish.yml` that runs only for
  that tag prefix. Add a new package to the table in `README.md`.
- Android/Kotlin packages are modules of the root Gradle build: one `include(":<package>")` line in
  `settings.gradle.kts`, versions in `gradle/libs.versions.toml` (keep AGP/Kotlin in step with the apps),
  `group = "io.github.shikaban33"`, artifact id = folder name (so the apps' composite-build override works).
  Packages in other languages keep their own build files in their folder.
- Don't touch another package's folder, workflow or tags unless the task is about it; several sessions add
  packages here. Stage files by name, never `git add -A` / `git add .`.
- **Never write which apps use a package**: no "Used by" column, no app names in READMEs, docs, comments,
  examples or release notes. Describe a package by what it does, and use neutral examples (`app-v1.0.0`).
- Apps use packages as published artifacts (GitHub Packages, `https://maven.pkg.github.com/Shikaban33/project-packages`);
  for work on a package and an app at once use the composite-build override (`README.md`), don't copy code
  back into the app.

## Agents: builders don't test, Fable agents do

- **Builders** (always Opus 5.5 at medium effort: `model: "opus"`, `effort: "medium"`) write production code
  and config only. They run no Gradle, no `go test`, no emulator, and don't write tests (`gofmt`/`go vet` are
  fine). They end with a report: files changed, public API changed, assumptions, anything unsure. A builder
  that removes code also deletes the tests that only tested that code.
- **Testers** run on Fable (`model: "fable"`), after all builders of the round have finished. They verify,
  they don't fix. They own the package tests (Kotlin unit tests in `<package>/src/test`, Go tests next to the
  Go code): run the existing suites first and extend them; every check becomes a kept test. Light by default.
- **Repeated runs** (flaky-test checks, benchmarks, stability loops): preferably 2, never more than 4
  (e.g. `go test -count=2`).
- At most 10 agents running at the same time.
- **No git commits, tags or pushes unless the user asks.**

## Build

- JDK: `C:\USER\Programs\AndroidStudio\jbr` (`gradle.properties` pins `org.gradle.java.home` to it; CI passes
  `-Dorg.gradle.java.home="$JAVA_HOME"`). Run `gradlew` from the repository root, e.g.
  `gradlew.bat :torrent-engine:testDebugUnitTest`.
- `local.properties` (`sdk.dir=...`) is not committed.

## Go toolchain (torrent-engine)

- The Go core is in `torrent-engine/go` (Go version in `go.mod`). `go/build.sh` runs `go vet`, `go test` and
  `gomobile bind` (four ABIs, `-androidapi 26`) into `go/build/torrentengine.aar`; `SKIP_GO_TESTS=1` skips
  vet/test. `go/build-desktop.sh` builds the desktop sidecar `torrentengine.exe`.
- Needs Go, `gomobile` + `gobind` (same `golang.org/x/mobile` version as go.mod:
  `go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind` in `torrent-engine/go`) and
  NDK 28.2.13676358.
- On this Windows machine `go/env.sh` (sourced by build.sh) points at the user-local toolchain in
  `%LOCALAPPDATA%\trixx-toolchain` (GOROOT, GOPATH, caches), sets `ANDROID_HOME`/`ANDROID_NDK_HOME` from
  `%LOCALAPPDATA%\Android\Sdk`, and `JAVA_HOME` to Android Studio's JDK. Run the scripts with Git Bash, not
  WSL's `bash.exe` (Gradle finds Git Bash next to `git.exe`, or `-PtorrentEngine.bash=<path>`).
- Always keep the build tags `nowebtorrent nosqlite` (licences and safety, `torrent-engine/README.md` §5).
- `-PtorrentEngine.goAar=<prebuilt .aar>` builds the module without Go.
- Known flaky on CI: `TestCacheSurvivesReopenAndDeleteRemovesIt` can time out.
