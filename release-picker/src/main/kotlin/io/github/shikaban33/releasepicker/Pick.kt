package io.github.shikaban33.releasepicker

import kotlin.math.log2

// Ranking a search's releases, and the "Watch" pick: which release to play first, and the fallbacks.

/**
 * One release to rank or pick: what the picker reads of it, and the app's own object in [item]
 * (rankReleases and pickWatchCandidates hand the candidates back, so the app gets [item] back).
 */
data class ReleaseCandidate<out T>(
    val item: T,
    /** The release (torrent) name, read by the [ReleaseParser]. */
    val name: String,
    /** Identifies the torrent (e.g. its info hash): the same torrent is picked once, and a skip set may name it. */
    val key: String,
    /** Magnet link: its info hash is matched against a skip set too ([infoHashOf]). */
    val magnet: String = "",
    /** Total size in bytes, 0 = unknown. */
    val sizeBytes: Long = 0,
    val seeders: Int = 0,
    val leechers: Int = 0,
    /** The provider marks the uploader as trusted. */
    val trusted: Boolean = false,
    /** The file inside the torrent this release points at, if known: fills in what the name lacks. */
    val fileName: String = "",
    /** Has the audio language the app wants (Trixx: Russian). Leave true when the app doesn't care. */
    val languageMatch: Boolean = true,
    /** How good that audio is (higher first, e.g. dubbing over a single voice); only counts with [languageMatch]. */
    val audioRank: Int = 0,
)

/**
 * Settings that steer [rankReleases] and [pickWatchCandidates]. [maxBytes] 0 = no limit. [runtimeMin]: the
 * title's (or episode's) runtime in minutes, for the size sanity check ([sizeVerdict]); null = unknown.
 * [showAll] keeps FAKE-sized results. [languageOnly] drops candidates without [ReleaseCandidate.languageMatch].
 */
data class PickPrefs(
    val preferred: Resolution = Resolution.FHD,
    val hideCam: Boolean = true,
    val maxBytes: Long = 0,
    val languageOnly: Boolean = false,
    val runtimeMin: Int? = null,
    val showAll: Boolean = false,
    /** Every name of the title searched for: each is excused from the name red flags ([suspiciousName]). */
    val titles: List<String> = emptyList(),
)

/** Exact +3, one step lower +2, any higher +1, else 0. */
fun resolutionScore(resolution: Resolution, preferred: Resolution): Int {
    if (resolution == Resolution.UNKNOWN || preferred == Resolution.UNKNOWN) return 0
    val diff = resolution.rank - preferred.rank
    return when {
        diff == 0 -> 3
        diff == -1 -> 2
        diff > 0 -> 1
        else -> 0
    }
}

private class Ranked<T>(
    val c: ReleaseCandidate<T>,
    val info: ReleaseInfo,
    val size: SizeVerdict,
    /** TOO_SMALL or a suspicious name: listed, but ranked after everything else (never the best pick). */
    val flagged: Boolean,
)

/** Size sanity ([sizeVerdict]): a movie when neither the request nor the name speaks of seasons/episodes. */
private fun sizeVerdictOf(sizeBytes: Long, info: ReleaseInfo, season: Int?, prefs: PickPrefs): SizeVerdict {
    val isMovie = season == null && info.seasons.isEmpty() && info.episodes.isEmpty() && !info.isPack
    val episodesInPack = if (isMovie || info.episodes.isEmpty()) null else info.episodes.size
    return sizeVerdict(sizeBytes, info.resolution, prefs.runtimeMin, isMovie, episodesInPack)
}

/** The release name's info; season/episodes and resolution fall back to the file name when the name lacks them. */
private fun infoOf(c: ReleaseCandidate<*>, parser: ReleaseParser): ReleaseInfo {
    val info = parser.parse(c.name)
    if (c.fileName.isBlank()) return info
    val knowsEpisodes = info.seasons.isNotEmpty() || info.episodes.isNotEmpty() || info.isPack
    if (knowsEpisodes && info.resolution != Resolution.UNKNOWN) return info
    val file = parser.parse(c.fileName)
    var merged = info
    if (!knowsEpisodes) {
        merged = merged.copy(season = file.season, episodes = file.episodes, seasons = file.seasons, isPack = file.isPack)
    }
    if (merged.resolution == Resolution.UNKNOWN) merged = merged.copy(resolution = file.resolution)
    return merged
}

private fun matchesRequest(info: ReleaseInfo, season: Int, episode: Int?): Boolean =
    if (episode == null) info.seasons.isEmpty() || season in info.seasons else info.contains(season, episode)

private fun excused(prefs: PickPrefs): List<String> = prefs.titles.filter { it.isNotBlank() }.distinct()

/**
 * [candidates] best first, for [season]/[episode] (null = a movie, or a whole season). Drops: FAKE-sized
 * results unless [PickPrefs.showAll], candidates without [ReleaseCandidate.languageMatch] when
 * [PickPrefs.languageOnly], CAM when [PickPrefs.hideCam], over [PickPrefs.maxBytes], releases known not to hold
 * the requested season/episode, and 0-seeder results unless nothing else is left. TOO_SMALL sizes and
 * suspicious names go last, FAKE sizes (kept by showAll) after them. Then: resolution match
 * ([resolutionScore]), audio ([ReleaseCandidate.audioRank] with a language match), log2(seeders+1) (+1 for a
 * single-episode release when an episode is asked), seeders.
 */
fun <T> rankReleases(
    candidates: List<ReleaseCandidate<T>>,
    prefs: PickPrefs = PickPrefs(),
    season: Int? = null,
    episode: Int? = null,
    parser: ReleaseParser = DefaultReleaseParser,
): List<ReleaseCandidate<T>> {
    val excusedTitles = excused(prefs)
    var pool = candidates.map { c ->
        val info = infoOf(c, parser)
        val size = sizeVerdictOf(c.sizeBytes, info, season, prefs)
        val flagged = size == SizeVerdict.TOO_SMALL || suspiciousName(c.name, titles = excusedTitles)
        Ranked(c, info, size, flagged)
    }
    if (!prefs.showAll) pool = pool.filter { it.size != SizeVerdict.FAKE }
    if (prefs.languageOnly) pool = pool.filter { it.c.languageMatch }
    if (prefs.hideCam) pool = pool.filter { !it.info.isCam }
    if (prefs.maxBytes > 0) pool = pool.filter { it.c.sizeBytes <= prefs.maxBytes }
    if (season != null) pool = pool.filter { matchesRequest(it.info, season, episode) }
    val seeded = pool.filter { it.c.seeders > 0 }
    if (seeded.isNotEmpty()) pool = seeded

    fun health(r: Ranked<T>): Double {
        val bonus = if (episode != null && r.info.episodes.size == 1 && !r.info.isPack) 1.0 else 0.0
        return log2(r.c.seeders.coerceAtLeast(0) + 1.0) + bonus
    }
    // FAKE (only here with showAll) after TOO_SMALL / suspicious, which come after everything else
    fun tier(r: Ranked<T>): Int = when {
        r.size == SizeVerdict.FAKE -> 2
        r.flagged -> 1
        else -> 0
    }
    return pool.sortedWith(
        compareBy<Ranked<T>> { tier(it) }
            .thenByDescending { resolutionScore(it.info.resolution, prefs.preferred) }
            .thenByDescending { if (it.c.languageMatch) it.c.audioRank + 1 else 0 }
            .thenByDescending { health(it) }
            .thenByDescending { it.c.seeders },
    ).map { it.c }
}

/** A trusted release is "close enough" to the most-seeded one at this share of its seeders or more. */
const val TRUSTED_SEED_RATIO: Double = 0.7

/** ...and only with at least this many seeders (a 3-vs-4 race is not worth trusting over). */
const val TRUSTED_MIN_SEEDERS: Int = 5

/** The preferred resolution's best release is "weak" below this many seeders (weight)... */
const val WATCH_WEAK_SEEDERS: Int = 10

/** ...and then loses to the next tier only when that tier's best has at least this many times its seeders. */
const val WATCH_LOWER_TIER_FACTOR: Int = 3

/**
 * The release Watch plays: the first of [pickWatchCandidates] (same arguments), or the first of [ranked]
 * when there is no candidate. The on-screen order stays rankReleases'; only this pick differs.
 */
fun <T> pickWatchRelease(
    ranked: List<ReleaseCandidate<T>>,
    prefs: PickPrefs = PickPrefs(),
    season: Int? = null,
    episode: Int? = null,
    caps: DeviceCaps = DeviceCaps.ANY,
    skip: Set<String> = emptySet(),
    parser: ReleaseParser = DefaultReleaseParser,
): ReleaseCandidate<T>? =
    pickWatchCandidates(ranked, prefs, season, episode, caps, skip, max = 1, parser = parser).firstOrNull()
        ?: ranked.firstOrNull()

/** "urn:btih:<hash>" in a magnet: 40 hex or 32 base32 characters. */
private val MAGNET_BTIH = Regex("urn:btih:([0-9a-zA-Z]{32,40})(?![0-9a-zA-Z])", RegexOption.IGNORE_CASE)
private val HEX40 = Regex("[0-9a-f]{40}")
private val BASE32_32 = Regex("[a-z2-7]{32}")

/** [magnet]'s v1 info hash as lower-case 40-hex (a base32 one is converted), or null when it has none. */
fun infoHashOf(magnet: String): String? {
    val raw = MAGNET_BTIH.find(magnet.take(4096))?.groupValues?.get(1)?.lowercase() ?: return null
    if (HEX40.matches(raw)) return raw
    if (!BASE32_32.matches(raw)) return null
    // base32: 32 chars × 5 bits = 160 bits = 20 bytes
    val out = StringBuilder(40)
    var buffer = 0L
    var bits = 0
    for (c in raw) {
        val v = if (c in 'a'..'z') c - 'a' else c - '2' + 26
        buffer = (buffer shl 5) or v.toLong()
        bits += 5
        while (bits >= 4) {
            bits -= 4
            out.append("0123456789abcdef"[((buffer shr bits) and 0xF).toInt()])
        }
        buffer = buffer and ((1L shl bits) - 1)
    }
    return out.toString()
}

/**
 * Whether this device can play [info] smoothly (Watch's pick, [pickWatchCandidates]):
 * - Dolby Vision only (no HDR layer named) needs a DV decoder, at any resolution;
 * - up to 720p anything else goes (a software decoder copes);
 * - 1080p, 2160p and unknown resolution need a hardware decoder: HEVC → [DeviceCaps.hevc], and
 *   [DeviceCaps.hevc10bit] when 10-bit / HDR / DV; AV1 → [DeviceCaps.av1]; VP9 → [DeviceCaps.vp9];
 *   10-bit H.264 → [DeviceCaps.h264_10bit] (almost no device has it);
 * - an unknown codec is allowed.
 */
fun decodableOn(info: ReleaseInfo, caps: DeviceCaps): Boolean {
    if (info.dolbyVision == DolbyVision.ONLY && !caps.dolbyVision) return false
    if (info.resolution == Resolution.HD || info.resolution == Resolution.SD) return true
    val deep = info.tenBit || info.hdr.isNotEmpty() || info.dolbyVision != DolbyVision.NONE
    return when (info.codec) {
        "x265" -> caps.hevc && (!deep || caps.hevc10bit)
        "AV1" -> caps.av1
        "VP9" -> caps.vp9
        "x264" -> !info.tenBit || caps.h264_10bit
        else -> true
    }
}

/** [info] with the video format from [fileName] when the release name names no codec. */
private fun withFileVideo(info: ReleaseInfo, fileName: String, parser: ReleaseParser): ReleaseInfo {
    if (info.codec.isNotEmpty() || fileName.isBlank()) return info
    val file = parser.parse(fileName)
    return info.copy(
        codec = file.codec,
        tenBit = info.tenBit || file.tenBit,
        hdr = info.hdr.ifEmpty { file.hdr },
        hdr10 = info.hdr10 || file.hdr10,
        dolbyVision = if (info.dolbyVision != DolbyVision.NONE) info.dolbyVision else file.dolbyVision,
    )
}

/**
 * Up to [max] releases Watch may play, best first, out of [ranked] (rankReleases' output with the same
 * [prefs], [season], [episode]). The first is Watch's pick; the others are fallbacks for when it fails.
 *
 * Candidates: the safe ones only, i.e. not FAKE or TOO_SMALL sized, no suspicious name, no CAM when
 * [PickPrefs.hideCam]; among those, the seeded ones (0 seeders count only when every candidate has 0).
 * Among those, in this order, the first group that isn't empty:
 * 1. playable on this device ([decodableOn] with [caps]) and not in [skip];
 * 2. not in [skip] (the pick as if every codec played);
 * 3. all of them.
 * [skip] holds info hashes (lower-case 40-hex, [infoHashOf]) or [ReleaseCandidate.key]s of releases that failed.
 * No safe candidate → [ranked] in its order, narrowed the same way (skip / codec).
 *
 * Weight = seeders, doubled for a single-episode release when one episode is asked (the same preference
 * rankReleases gives with its +1 on log2(seeders)).
 *
 * Quality tiers, with P = [PickPrefs.preferred]:
 * - preferred: resolution == P;
 * - step down: one step below P (720p for 1080p);
 * - higher: anything above P (2160p for 1080p: big, slower to stream), tried only after step down;
 * - lower: known resolutions further below (SD for 1080p);
 * - unknown: UNKNOWN resolution, the last resort.
 * Preferred comes first, except when its best weight is under [WATCH_WEAK_SEEDERS] and the step-down tier's best
 * weight is ≥ [WATCH_LOWER_TIER_FACTOR] × that (1080p with 5 seeders vs 720p with 15 or more → 720p; vs 720p
 * with 14 → 1080p); only if step down doesn't qualify, the higher tier gets the same test. With no
 * preferred release: step down, then higher, then lower, then unknown. P == UNKNOWN: one tier.
 * After the first tier, the others follow in the order preferred, step down, higher, lower, unknown.
 *
 * Within a tier, one at a time out of what is left of it: top = its highest weight. A trusted candidate is
 * close when its weight ≥ [TRUSTED_SEED_RATIO] × top and it has ≥ [TRUSTED_MIN_SEEDERS] seeders. If any trusted
 * candidate is close, pick among those; otherwise among the whole tier. Pick the highest weight; ties → more
 * leechers, then the earlier place in [ranked] (rankReleases' audio preference).
 * The same torrent ([ReleaseCandidate.key]) is listed once.
 */
fun <T> pickWatchCandidates(
    ranked: List<ReleaseCandidate<T>>,
    prefs: PickPrefs = PickPrefs(),
    season: Int? = null,
    episode: Int? = null,
    caps: DeviceCaps = DeviceCaps.ANY,
    skip: Set<String> = emptySet(),
    max: Int = 3,
    parser: ReleaseParser = DefaultReleaseParser,
): List<ReleaseCandidate<T>> {
    if (ranked.isEmpty() || max <= 0) return emptyList()
    val skipKeys = skip.map { it.trim().lowercase() }.toSet()
    val excusedTitles = excused(prefs)
    class Candidate(
        val index: Int,
        val result: ReleaseCandidate<T>,
        val resolution: Resolution,
        val weight: Long,
        val safe: Boolean,
        val playable: Boolean,
        val skipped: Boolean,
    )
    val all = ranked.mapIndexed { index, r ->
        val info = infoOf(r, parser)
        val size = sizeVerdictOf(r.sizeBytes, info, season, prefs)
        val unsafe = size == SizeVerdict.FAKE || size == SizeVerdict.TOO_SMALL ||
            suspiciousName(r.name, titles = excusedTitles) || (prefs.hideCam && info.isCam)
        val single = episode != null && info.episodes.size == 1 && !info.isPack
        val seeders = r.seeders.coerceAtLeast(0).toLong()
        val skipped = skipKeys.isNotEmpty() && (r.key in skipKeys || infoHashOf(r.magnet)?.let { it in skipKeys } == true)
        Candidate(
            index, r, info.resolution, if (single) seeders * 2 else seeders,
            safe = !unsafe,
            playable = decodableOn(withFileVideo(info, r.fileName, parser), caps),
            skipped = skipped,
        )
    }
    fun narrowed(pool: List<Candidate>): List<Candidate> =
        pool.filter { it.playable && !it.skipped }
            .ifEmpty { pool.filter { !it.skipped } }
            .ifEmpty { pool }
    fun distinctTake(list: List<Candidate>): List<ReleaseCandidate<T>> {
        val seen = HashSet<String>()
        val out = ArrayList<ReleaseCandidate<T>>(max)
        for (c in list) {
            if (out.size >= max) break
            if (seen.add(c.result.key)) out += c.result
        }
        return out
    }

    val safe = all.filter { it.safe }
    if (safe.isEmpty()) return distinctTake(narrowed(all))
    val seeded = safe.filter { it.result.seeders > 0 }
    val candidates = narrowed(seeded.ifEmpty { safe })

    fun bestOf(tier: List<Candidate>): Candidate {
        val top = tier.maxOf { it.weight }
        val closeTrusted = tier.filter {
            it.result.trusted && it.result.seeders >= TRUSTED_MIN_SEEDERS && it.weight >= top * TRUSTED_SEED_RATIO
        }
        return closeTrusted.ifEmpty { tier }.minWith(
            compareByDescending<Candidate> { it.weight }
                .thenByDescending { it.result.leechers }
                .thenBy { it.index },
        )
    }
    /** [tier] in pick order: the best of what is left, again and again. */
    fun ordered(tier: List<Candidate>): List<Candidate> {
        val left = tier.toMutableList()
        val out = ArrayList<Candidate>(tier.size)
        while (left.isNotEmpty()) {
            val best = bestOf(left)
            out += best
            left.remove(best)
        }
        return out
    }

    val preferred = prefs.preferred
    if (preferred == Resolution.UNKNOWN) return distinctTake(ordered(candidates))
    val (known, unknown) = candidates.partition { it.resolution != Resolution.UNKNOWN }
    val main = known.filter { it.resolution == preferred }
    // 720p (one step down) is tried before 2160p (above): 4K is big and slower to stream
    val stepDown = known.filter { it.resolution.rank == preferred.rank - 1 }
    val higher = known.filter { it.resolution.rank > preferred.rank }
    val lower = known.filter { it.resolution.rank < preferred.rank - 1 }
    val tiers = listOf(main, stepDown, higher, lower, unknown)
    val first: List<Candidate> = if (main.isEmpty()) {
        stepDown.ifEmpty { higher }.ifEmpty { lower }.ifEmpty { unknown }
    } else {
        val mainTop = main.maxOf { it.weight }
        // altTop > 0: with every candidate at 0 seeders the preferred resolution stays
        fun beatsWeakMain(tier: List<Candidate>): Boolean {
            if (tier.isEmpty()) return false
            val altTop = tier.maxOf { it.weight }
            return mainTop < WATCH_WEAK_SEEDERS && altTop > 0 && altTop >= mainTop * WATCH_LOWER_TIER_FACTOR
        }
        when {
            beatsWeakMain(stepDown) -> stepDown
            beatsWeakMain(higher) -> higher
            else -> main
        }
    }
    val order = ArrayList<Candidate>()
    order += ordered(first)
    for (tier in tiers) {
        if (tier === first) continue
        order += ordered(tier)
    }
    return distinctTake(order)
}
