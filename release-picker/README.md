# release-picker

Picks which torrent release to play. Plain Kotlin/JVM (no Android), so any Android or JVM app can use it
and all of it is covered by JVM unit tests. Maven: `io.github.shikaban33:release-picker`.

Moved out of Trixx (`app/src/main/java/com/trixx/data/Release.kt`, `Safety.kt`, `player/DeviceCodecs.kt`,
`torrent/WatchProbe.kt`). Trixx adapts it to its own types in `data/Release.kt`.

## What's in it

| File | What |
|---|---|
| `ReleaseInfo.kt` | `ReleaseInfo.parse(name)`: resolution, source, codec, 10-bit, HDR / Dolby Vision, audio format, seasons and episodes, packs, year, CAM, Russian audio and its voiceover kind. `ReleaseParser` (pluggable) and `DefaultReleaseParser`. `isRussianAudioLabel` / `audioLabelVoiceover` for a provider's audio labels. |
| `EpisodeFiles.kt` | `fileEpisode(path)`: (season, episodes) of a file in a torrent. `findEpisodeFile(files, season, episode, path, size)`: the file holding an episode (samples and extras skipped). |
| `Safety.kt` | `sizeVerdict(...)`: size vs resolution and runtime (OK / TOO_SMALL / FAKE / UNKNOWN). `suspiciousName(name, titles)`: red-flag words (password, codec, .exe, keygen, crack...). |
| `Pick.kt` | `rankReleases(...)`: the list order. `pickWatchCandidates(...)` / `pickWatchRelease(...)`: what Watch plays first and its fallbacks (safe, seeded, decodable, quality tiers, trusted uploaders). `infoHashOf(magnet)`, `decodableOn(info, caps)`. |
| `DeviceCaps.kt` | `DeviceCaps` (hardware decoders) and `capsFrom(List<DecoderEntry>)`: the app reads Android's `MediaCodecList` into `DecoderEntry`s. |
| `Probe.kt` | `probeScore` / `pickProbed` / `probeClear`: choosing among candidates opened side by side for a few seconds. |

## Use

```kotlin
val candidates = results.map {
    ReleaseCandidate(
        item = it, name = it.name, key = it.infoHash, magnet = it.magnet,
        sizeBytes = it.sizeBytes, seeders = it.seeders, leechers = it.leechers, trusted = it.trusted,
    )
}
val prefs = PickPrefs(preferred = Resolution.FHD, titles = listOf("Show name"))
val ranked = rankReleases(candidates, prefs, season = 1, episode = 5)
val watch = pickWatchCandidates(ranked, prefs, season = 1, episode = 5, caps = deviceCaps, skip = failedHashes)
val toPlay = watch.firstOrNull()?.item
```

- `ReleaseCandidate.languageMatch` / `audioRank`: the app's audio-language check (Trixx: Russian audio and
  its voiceover kind). Leave the defaults when the language doesn't matter; `PickPrefs.languageOnly`
  drops candidates without a match.
- An app with its own naming (e.g. anime) passes `parser = ReleaseParser { name -> ... }` to the functions
  that read names (`rankReleases`, `pickWatchCandidates`, `fileEpisode`, `findEpisodeFile`).

Add it to an app like the other packages (root README: GitHub Packages repository and token), e.g.
`implementation("io.github.shikaban33:release-picker:0.1.0")`.

## Build, test, release

From the repository root:

```
./gradlew :release-picker:test
./gradlew :release-picker:publishMavenPublicationToGitHubPackagesRepository -PreleasePicker.version=0.1.0
```

Release: push a tag `release-picker-v<version>` (`.github/workflows/release-picker-publish.yml` tests and
publishes it), or run that workflow by hand with a version.

Test fixtures: `src/test/resources/release/names.tsv` (real release names and how they must parse).
