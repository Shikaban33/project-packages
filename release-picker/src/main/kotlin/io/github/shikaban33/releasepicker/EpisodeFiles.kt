package io.github.shikaban33.releasepicker

// Files inside a torrent: which one holds an episode (samples and extras folders skipped).

private const val EXTRA_WORDS =
    "extras?|featurettes?|bonus(?:es)?|samples?|trailers?|behind[ ._-]the[ ._-]scenes|deleted[ ._-]scenes|" +
        "interviews?|special[ ._-]features|доп\\.?[ ._-]*материалы|дополнительные[ ._-]материалы|бонусы|допы|трейлеры"
private val EXTRA_DIR = Regex("(?:$EXTRA_WORDS)", RegexOption.IGNORE_CASE)

/** "Season 1 Extras", "Breaking Bad S01 - Bonus": a folder name ending in an extras word. */
private val EXTRA_DIR_END = Regex("[ ._\\-\\[(](?:$EXTRA_WORDS)[\\])]?$", RegexOption.IGNORE_CASE)

/** Season / disc numbers in a folder name ("Extras Season 1", "Бонусы (Сезон 2)"). */
private val SEASON_IN_DIR = Regex(
    "${B}(?:seasons?|сезоны?|disc|disk|диск)[ ._-]*\\d{1,2}$E|$B\\d{1,2}[ ._-]*(?:сезон|season)$E|${B}s\\d{1,2}$E",
    RegexOption.IGNORE_CASE,
)

/**
 * A folder of extras. The first folder (usually the torrent's own name, e.g. "Show Complete Season 1-5 + Extras")
 * counts only when it is exactly an extras word; deeper folders also when the name ends in one or is
 * one plus a season / disc number.
 */
private fun isExtraDir(dir: String, isRoot: Boolean): Boolean {
    val d = dir.trim().lowercase()
    if (EXTRA_DIR.matches(d)) return true
    if (isRoot) return false
    if (EXTRA_DIR_END.containsMatchIn(d)) return true
    val rest = d.replace(SEASON_IN_DIR, " ").trim(' ', '.', '_', '-', '(', ')', '[', ']')
    return rest != d && EXTRA_DIR.matches(rest)
}
private val SAMPLE = word("sample")
private val LEADING_NUMBER = Regex("^\\s*(?:e|ep|episode)?[ .]?(\\d{1,3})$E")
private val DASH_NUMBER = Regex("\\s-\\s(\\d{1,3})$E")

private fun pathParts(path: String): List<String> = path.split('/', '\\').filter { it.isNotBlank() }

/** File name without a short extension ("Show.S01E05.mkv" → "Show.S01E05"). */
private fun stemOf(name: String): String {
    val ext = name.substringAfterLast('.', "")
    val strip = ext.length in 2..4 && ext.all { it.isLetterOrDigit() } && !ext.all { it.isDigit() }
    return if (strip) name.substringBeforeLast('.') else name
}

/**
 * (season, episodes) of a file in a torrent, from its [path] ("/" or "\" separated); the season may come
 * from a folder ("Season 1/05.mkv"). [parser] reads the file and folder names.
 */
fun fileEpisode(path: String, parser: ReleaseParser = DefaultReleaseParser): Pair<Int?, List<Int>> {
    val parts = pathParts(path)
    val name = parts.lastOrNull() ?: return null to emptyList()
    val stem = stemOf(name).take(MAX_NAME_CHARS)
    val info = parser.parse(stem)
    var episodes = info.episodes
    if (episodes.isEmpty()) {
        val lower = stem.lowercase()
        val m = LEADING_NUMBER.find(lower) ?: DASH_NUMBER.find(lower)
        if (m != null) episodes = listOf(m.groupValues[1].toInt())
    }
    var season = info.season
    if (season == null && info.seasons.isEmpty()) {
        season = parts.dropLast(1).asReversed().firstNotNullOfOrNull { parser.parse(it).season }
    }
    return season to episodes
}

/** Whether [path] is a sample or lies in an extras folder (never an episode). */
fun isExtraFile(path: String): Boolean {
    val parts = pathParts(path)
    val name = parts.lastOrNull() ?: return true
    if (SAMPLE.containsMatchIn(name.lowercase())) return true
    return parts.dropLast(1).withIndex().any { (i, dir) -> isExtraDir(dir, isRoot = i == 0) }
}

/**
 * The file of [files] holding [episode] of [season] ([path] and [size] read each file): skips samples and
 * extras folders, prefers a file whose season is known and matches over one with no season, then the largest.
 */
fun <T> findEpisodeFile(
    files: List<T>,
    season: Int,
    episode: Int,
    path: (T) -> String,
    size: (T) -> Long,
    parser: ReleaseParser = DefaultReleaseParser,
): T? {
    val exact = mutableListOf<T>()
    val unknownSeason = mutableListOf<T>()
    for (file in files) {
        val p = path(file)
        if (isExtraFile(p)) continue
        val (fileSeason, episodes) = fileEpisode(p, parser)
        if (episode !in episodes) continue
        when (fileSeason) {
            season -> exact += file
            null -> unknownSeason += file
            else -> Unit
        }
    }
    return exact.ifEmpty { unknownSeason }.maxByOrNull { size(it) }
}
