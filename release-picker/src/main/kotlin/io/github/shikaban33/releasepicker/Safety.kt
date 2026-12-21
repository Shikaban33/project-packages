package io.github.shikaban33.releasepicker

// Release safety: a size that fits the resolution and runtime, and no red-flag words in the name.

// ── Size sanity ──────────────────────────────────────────────────────────────

/** Result of the size-vs-resolution-and-runtime check. */
enum class SizeVerdict {
    /** Plausible size (or above the floor). */
    OK,

    /** Below the floor: amber badge, never auto-picked. */
    TOO_SMALL,

    /** Below 25 % of the floor, or a movie under 50 MB: hidden unless "Show all". */
    FAKE,

    /** Not enough information (size 0, unknown runtime, unknown episode count). */
    UNKNOWN,
}

/** "MB" in the size rules is a mebibyte. */
const val SAFETY_MB: Long = 1024L * 1024L

/** A movie below this is FAKE whatever the runtime or resolution. */
const val MIN_MOVIE_BYTES: Long = 50L * SAFETY_MB

/** Below this fraction of the floor a release is FAKE rather than TOO_SMALL. */
const val FAKE_FRACTION: Double = 0.25

/** With a guessed (default) runtime the FAKE tier is this fraction of the floor: short films and cartoons pass. */
const val GUESSED_FAKE_FRACTION: Double = 0.10

/**
 * Typical runtimes to assume when the catalog has none. With an unknown runtime
 * [sizeVerdict] uses them for the FAKE tier only (never TOO_SMALL); a caller may also pass them.
 */
const val DEFAULT_MOVIE_RUNTIME_MIN: Int = 100
const val DEFAULT_EPISODE_RUNTIME_MIN: Int = 40

/** Minimum plausible MB per minute of video: conservative floors below efficient HEVC/AV1 encodes. */
fun minMbPerMinute(r: Resolution): Double = when (r) {
    Resolution.UHD -> 20.0
    Resolution.FHD -> 7.0
    Resolution.HD -> 3.5
    Resolution.SD, Resolution.UNKNOWN -> 1.5
}

/**
 * Size sanity of a release.
 *
 * - `sizeBytes <= 0` (unknown) → UNKNOWN.
 * - A movie under 50 MB → FAKE, whatever else is known.
 * - Runtime unknown (null or ≤ 0) → FAKE when the per-item size is under 10 % of the floor
 *   for the default runtime (movie 100 min, episode 40 min), else UNKNOWN.
 * - Series: per-episode size = `sizeBytes / episodesInPack` (1 for a single episode);
 *   `episodesInPack` null (unknown count) → UNKNOWN. Ignored for movies.
 * - floor = `runtimeMin × minMbPerMinute(r)` MB; per-item size < 25 % of the floor → FAKE,
 *   < floor → TOO_SMALL, else OK. Comparisons are strict: exactly the floor is OK.
 */
fun sizeVerdict(
    sizeBytes: Long,
    r: Resolution,
    runtimeMin: Int?,
    isMovie: Boolean,
    episodesInPack: Int?,
): SizeVerdict {
    if (sizeBytes <= 0) return SizeVerdict.UNKNOWN
    if (isMovie && sizeBytes < MIN_MOVIE_BYTES) return SizeVerdict.FAKE
    val perItem: Double = if (isMovie) {
        sizeBytes.toDouble()
    } else {
        val count = episodesInPack ?: return SizeVerdict.UNKNOWN
        sizeBytes.toDouble() / maxOf(1, count)
    }
    if (runtimeMin == null || runtimeMin <= 0) {
        // Runtime unknown: only the FAKE tier, at 10 % of the typical runtime's floor (an episode
        // under 28 MB or a movie under 70 MB at 1080p). Never TOO_SMALL on a guessed runtime.
        val assumed = if (isMovie) DEFAULT_MOVIE_RUNTIME_MIN else DEFAULT_EPISODE_RUNTIME_MIN
        val assumedFloor = assumed * minMbPerMinute(r) * SAFETY_MB
        return if (perItem < assumedFloor * GUESSED_FAKE_FRACTION) SizeVerdict.FAKE else SizeVerdict.UNKNOWN
    }
    val floor = runtimeMin * minMbPerMinute(r) * SAFETY_MB
    return when {
        perItem < floor * FAKE_FRACTION -> SizeVerdict.FAKE
        perItem < floor -> SizeVerdict.TOO_SMALL
        else -> SizeVerdict.OK
    }
}

// ── Name red flags ───────────────────────────────────────────────────────────

/**
 * Red-flag words in a release name. Word-aware: a word must not be glued to other
 * letters/digits on its left ("Crackle", "Firecracker" are fine); English words allow
 * only plural/past endings on the right; Russian words allow any case ending
 * ("Пароль", "пароля", "кодеки") but not "кодекс" (a legal code, a common title word).
 */
private val SUSPICIOUS_NAME_FLAGS: List<Regex> = listOf(
    """(?<![\p{L}\p{N}])passwords?(?![\p{L}\p{N}])""",
    """(?<![\p{L}\p{N}])codecs?(?![\p{L}\p{N}])""",
    """(?<![\p{L}\p{N}])keygens?(?![\p{L}\p{N}])""",
    """(?<![\p{L}\p{N}])crack(s|ed)?(?![\p{L}\p{N}])""",
    """(?<![\p{L}\p{N}])парол[\p{L}]*""",
    """(?<![\p{L}\p{N}])кодек(?!с)[\p{L}]*""",
    """\.(exe|scr|apk)(?![\p{L}\p{N}])""",
    // Bounded: an unbounded `readme.*pass` is quadratic on "readme readme readme ..."
    """(?<![\p{L}\p{N}])readme.{0,80}pass""",
).map { Regex(it) }

/** Longest release name (or title) looked at; real names are far shorter, and the regexes stay cheap. */
private const val MAX_FLAG_CHARS = 512

/** Unicode bidi / direction marks and zero-width characters (they hide or break up a word). */
private fun isBidiChar(c: Char): Boolean =
    c == '\u061C' || c in '\u200B'..'\u200F' || c in '\u202A'..'\u202E' || c == '\u2060' ||
        c in '\u2066'..'\u2069' || c == '\uFEFF'

/**
 * [text] with bidi/zero-width characters removed, cut to [MAX_FLAG_CHARS] kept characters, lower case.
 * Strips while copying, so the cost is bounded by the kept characters (and the invisible ones between them),
 * not by the full length (F2-L1).
 */
private fun flagText(text: String): String {
    val out = StringBuilder(minOf(text.length, MAX_FLAG_CHARS))
    for (c in text) {
        if (out.length >= MAX_FLAG_CHARS) break
        if (!isBidiChar(c)) out.append(c)
    }
    return out.toString().lowercase()
}

/**
 * True when a release name carries a red flag: password/пароль, codec/кодек, .exe/.scr/.apk, keygen, crack.
 * The catalog [title] ("Пароль «Рыба-меч»", "Crack: Cocaine...") is not a flag: zero-width and bidi
 * characters are stripped from both first, the title text is removed from the name once, and only
 * what is left is tested. So "Password (2019) [password: 123]" with title "Password" still flags.
 */
fun suspiciousName(name: String, title: String = ""): Boolean = suspiciousName(name, listOf(title))

/** As above with several titles (the Russian and the original name): each is removed once, at word boundaries. */
fun suspiciousName(name: String, titles: List<String>): Boolean {
    var text = flagText(name)
    for (title in titles) {
        if (title.isBlank()) continue
        text = withoutTitleOnce(text, flagText(title).trim())
    }
    return SUSPICIOUS_NAME_FLAGS.any { it.containsMatchIn(text) }
}

/**
 * [text] with the first occurrence of [title] that stands as whole words (not glued to a letter or digit on
 * either side) replaced by a space; [text] unchanged for a blank title.
 */
private fun withoutTitleOnce(text: String, title: String): String {
    if (title.isEmpty()) return text
    var from = 0
    while (true) {
        val at = text.indexOf(title, from)
        if (at < 0) return text
        val end = at + title.length
        val leftOk = at == 0 || !text[at - 1].isLetterOrDigit()
        val rightOk = end == text.length || !text[end].isLetterOrDigit()
        if (leftOk && rightOk) return text.substring(0, at) + " " + text.substring(end)
        from = at + 1
    }
}
