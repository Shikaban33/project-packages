# release-picker

Picks which torrent release to play, and groups a search's results by release group. Plain Kotlin/JVM (no Android), so any Android or JVM app can use it
and all of it is covered by JVM unit tests. Maven: `io.github.shikaban33:release-picker`.

A Python port with the same rules lives in [`python/`](python/) (see [Python](#python)), for desktop apps.
One tag releases both at the same version.

An app maps its own search results to `ReleaseCandidate` and its settings to `PickPrefs` with a thin adapter.

## What's in it

| File | What |
|---|---|
| `ReleaseInfo.kt` | `ReleaseInfo.parse(name)`: resolution, source, codec, 10-bit, HDR / Dolby Vision, audio format, seasons and episodes, packs, year, CAM, Russian audio and its voiceover kind. `ReleaseParser` (pluggable) and `DefaultReleaseParser`. `isRussianAudioLabel` / `audioLabelVoiceover` for a provider's audio labels. |
| `EpisodeFiles.kt` | `fileEpisode(path)`: (season, episodes) of a file in a torrent. `findEpisodeFile(files, season, episode, path, size)`: the file holding an episode (samples and extras skipped). |
| `Safety.kt` | `sizeVerdict(...)`: size vs resolution and runtime (OK / TOO_SMALL / FAKE / UNKNOWN). `suspiciousName(name, titles)`: red-flag words (password, codec, .exe, keygen, crack...). |
| `Pick.kt` | `rankReleases(...)`: the list order. `pickWatchCandidates(...)` / `pickWatchRelease(...)`: what Watch plays first and its fallbacks (safe, seeded, decodable, quality tiers, trusted uploaders). `infoHashOf(magnet)`, `decodableOn(info, caps)`. |
| `DeviceCaps.kt` | `DeviceCaps` (hardware decoders) and `capsFrom(List<DecoderEntry>)`: the app reads Android's `MediaCodecList` into `DecoderEntry`s. |
| `Probe.kt` | `probeScore` / `pickProbed` / `probeClear`: choosing among candidates opened side by side for a few seconds. |
| `AnimeNames.kt` | `AnimeReleaseParser`: the built-in parser plus anime naming ("Show - 05", "Show S2 - 05", "Show Season 3 - 12", "[05]", "(01-12)", "01 ~ 12", "Batch", underscores for spaces). |
| `ReleaseGroups.kt` | `releaseGroup(name)` (`[Group]`, `【Group】`, `(Group)`, scene `-GROUP`) and `releaseGroupKey`; `releaseTitle(name)`; `variantKey(name, parser)`: one release apart from its quality; `variantLabel(name)`: a variant's short text ("1080p · CR · HEVC"); `groupReleases(...)` / `mergeVariants(...)`: results by group, the same release in several qualities merged into one card. |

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

- `ReleaseCandidate.languageMatch` / `audioRank`: the app's audio-language check (e.g. Russian audio and
  its voiceover kind). Leave the defaults when the language doesn't matter; `PickPrefs.languageOnly`
  drops candidates without a match.
- An app with its own naming passes `parser = ReleaseParser { name -> ... }` to the functions that read names
  (`rankReleases`, `pickWatchCandidates`, `fileEpisode`, `findEpisodeFile`, `variantKey`, `groupReleases`);
  `AnimeReleaseParser` is the one for anime naming.

### Release groups and merged variants

```kotlin
val groups = groupReleases(
    results, name = { it.name }, seeders = { it.seeders }, leechers = { it.leechers }, key = { it.infoHash },
    parser = AnimeReleaseParser,
)
for (g in groups) {               // by the best card's seeders, then leechers; g.group == null (no group) last
    for (card in g.variants) {    // one release; card.members most seeded first
        card.members.zip(card.labels).forEach { (result, label) -> } // label: "1080p · NF · DUAL", "720p"
    }
}
```

- A list of `ReleaseCandidate`s can be passed as is: `groupReleases(candidates, parser = AnimeReleaseParser)`.
  `mergeVariants(...)` gives the same cards as one flat list, without group headers.
- Order: seeders, then leechers, then input order (cards, the variants in a card, and groups by their best
  card). Nothing is dropped; the same torrent (`key`) is listed once; each name is parsed once.
- The variant key ignores resolution, codec, bit depth, HDR, audio, streaming service, DUAL/MULTi, dub, CRC,
  REPACK/v2, the episode's title and a scene name's trailing alt titles. Group, title, season, episodes,
  pack, disc (BD/DVD) vs web, Vol/BOX/Part/Cour numbers and extras (NCOP/NCED, OP/ED, OST, PV, SP, OVA,
  movie, bonus) keep releases apart. A name with no group is never merged. In doubt, two cards.
- `aliases = mapOf("emberencodes" to "ember")` merges two group keys; the package ships no alias list.

Add it to an app like the other packages (root README: GitHub Packages repository and token), e.g.
`implementation("io.github.shikaban33:release-picker:0.3.0")`.

## Python

`python/` is a port of the Kotlin library to Python 3.10+ (standard library only), for desktop and other
Python apps. It follows the same rules: same regexes, branches, defaults and arithmetic, and both
are held to the same fixtures (`src/test/resources/release/names.tsv` and `anime.tsv`, read in place by the
Python tests, never copied). A rule changed on one side must be changed on the other.

Install the wheel from the tag's GitHub Release (or the source from the tag):

```bash
uv add "release-picker @ https://github.com/Shikaban33/project-packages/releases/download/release-picker-v0.3.0/release_picker-0.3.0-py3-none-any.whl"
# or
uv add "release-picker @ git+https://github.com/Shikaban33/project-packages@release-picker-v0.3.0#subdirectory=release-picker/python"
```

```python
from release_picker import (
    DeviceCaps, PickPrefs, ReleaseCandidate, Resolution, pick_watch_candidates, rank_releases,
)

candidates = [
    ReleaseCandidate(
        item=r, name=r.name, key=r.info_hash, magnet=r.magnet,
        size_bytes=r.size_bytes, seeders=r.seeders, leechers=r.leechers, trusted=r.trusted,
    )
    for r in results
]
prefs = PickPrefs(preferred=Resolution.FHD, titles=["Show name"])
ranked = rank_releases(candidates, prefs, season=1, episode=5)
watch = pick_watch_candidates(ranked, prefs, season=1, episode=5, caps=DeviceCaps.ANY, skip=failed_hashes)
to_play = watch[0].item if watch else None
```

Names are the Kotlin ones in snake_case (`rankReleases` → `rank_releases`, `sizeBytes` → `size_bytes`,
`ReleaseInfo.isPack` → `is_pack`...). Differences: `pickWatchCandidates(max = …)` is `max_count`;
`suspiciousName(name, title)` and `suspiciousName(name, titles)` are one `suspicious_name(name, titles)`
taking a string or a list; list fields (`episodes`, `seasons`, `PickPrefs.titles`) are tuples; `fileEpisode`
returns `(season, episodes)`; a `parser` may be a `ReleaseParser` (an object with `parse(name)`) or a plain
function; `AnimeReleaseParser` also has `parse_anime(name)`. `group_releases` / `merge_variants` take the items
themselves and read `name`, `seeders` and `leechers` attributes unless `name=`, `seeders=`, `leechers=` give
other accessors; `key=` (default: a `ReleaseCandidate`'s `key`) lists the same torrent once. Their results
hold tuples (`members`, `labels`, `variants`).

| Module | Kotlin file | What |
|---|---|---|
| `release_info.py` | `ReleaseInfo.kt` | `ReleaseInfo`, `parse(name)`, `ReleaseParser`, `DefaultReleaseParser`, `Resolution`, `Voiceover`, `DolbyVision`, `contains`, `is_russian_audio_label`, `audio_label_voiceover` |
| `episode_files.py` | `EpisodeFiles.kt` | `file_episode`, `is_extra_file`, `find_episode_file` |
| `safety.py` | `Safety.kt` | `SizeVerdict`, `size_verdict`, `min_mb_per_minute`, `suspicious_name` |
| `pick.py` | `Pick.kt` | `ReleaseCandidate`, `PickPrefs`, `resolution_score`, `rank_releases`, `pick_watch_release`, `pick_watch_candidates`, `info_hash_of`, `decodable_on` |
| `device_caps.py` | `DeviceCaps.kt` | `DeviceCaps` (`DeviceCaps.ANY` on a desktop), `DecoderEntry`, `is_software_codec_name`, `caps_from` |
| `probe.py` | `Probe.kt` | `probe_score`, `probe_bytes`, `pick_probed`, `probe_clear` |
| `anime_names.py` | `AnimeNames.kt` | `AnimeReleaseParser`, `parse_anime`, `MAX_EPISODE_RANGE` |
| `release_groups.py` | `ReleaseGroups.kt` | `ReleaseGroup`, `release_group`, `release_group_key`, `release_title`, `variant_key`, `variant_label`, `ReleaseVariants`, `GroupedReleases`, `group_releases`, `merge_variants` |
| `_jvm.py` | | Java regex and Kotlin string semantics (`\d`, `\s`, `.`, `$`, `\p{L}`, UTF-16 `take`, Kotlin `trim`) |

Tests (from `release-picker/python`; they read `../src/test/resources/release/names.tsv` and `anime.tsv`):

```bash
PYTHONPATH=src python -m unittest discover -s tests -v
```

## Build, test, release

From the repository root:

```
./gradlew :release-picker:test
./gradlew :release-picker:publishMavenPublicationToGitHubPackagesRepository -PreleasePicker.version=0.1.0
```

Release: set `version` in `python/pyproject.toml` to the new version, then push a tag
`release-picker-v<version>`. `.github/workflows/release-picker-publish.yml` checks that the two match, runs
the Python tests (3.10 and 3.13) and builds the wheel and sdist, runs the Kotlin tests, attaches the Python
files to the tag's GitHub Release, then publishes the jar to GitHub Packages. Run by hand with a version,
it publishes the Kotlin library and keeps the Python files as a workflow artifact only.

Test fixtures, shared by the Kotlin and the Python tests: `src/test/resources/release/names.tsv` (real release
names and how they must parse) and `src/test/resources/release/anime.tsv` (real anime names: their group,
episodes, variant label, which of them are one release in several qualities, and a few exact variant keys).
