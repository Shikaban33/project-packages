package io.github.shikaban33.releasepicker

// Anime naming on top of the built-in parser: "Show - 05", "Show S2 - 05", "Show Season 3 - 12", "[05]",
// underscores for spaces, "01 ~ 12" ranges and "Batch". The Python port is anime_names.py (same rules).

private const val NOT_GLUED_LEFT = """(?<![\p{L}\p{N}])"""
private const val NOT_GLUED_RIGHT = """(?![\p{L}\p{N}])"""
private const val EP = """(\d{1,4})(?:v\d{1,2})?"""

/** "Show - 3-nen Z-gumi - 11": a number glued to a word by "-" is part of the title. */
private const val NOT_WORD_AFTER = """(?!-\p{L})"""

/** "Show - 05", "Show - 05v2", "Show - 01 ~ 12", "Show - 01-12" (a range is a batch). */
private val DASH_EPISODE = Regex("""\s-\s+$EP(?:\s*[-~]\s*$EP)?$NOT_GLUED_RIGHT$NOT_WORD_AFTER""")

/**
 * "Show S2 - 05", "Show S2 - 01-12", "Show Season 3 - 12 [1080p]": that season's episode 5 (or 1-12). The
 * built-in parser reads "S2 - 05" and "Season 3 - 12 [" as season ranges, scene forms anime names don't use.
 */
private val SEASON_DASH_EPISODE = Regex(
    """$NOT_GLUED_LEFT(?:s|season ?)(\d{1,2})\s+-\s+$EP(?:\s*[-~]\s*$EP)?$NOT_GLUED_RIGHT$NOT_WORD_AFTER""",
    RegexOption.IGNORE_CASE,
)

/** "[05]", "[05v2]". Three digits at most: "[2024]" is a year. */
private val BRACKET_EPISODE = Regex("""\[(\d{1,3})(?:v\d{1,2})?\]""")

/** "[01-12]", "(01 ~ 24)": a batch. */
private val BRACKET_RANGE = Regex("""[\[(](\d{1,3})\s*[-~]\s*(\d{1,3})[\])]""")

/** Words that make a release a batch whatever numbers it names. */
private val BATCH = Regex("$NOT_GLUED_LEFT(?:batch|complete)$NOT_GLUED_RIGHT", RegexOption.IGNORE_CASE)

/** Longest episode range taken as a batch ("01-12"); anything wider is not a range. */
const val MAX_EPISODE_RANGE = 2000

private fun episodeSpan(first: Int, last: Int?): List<Int> =
    if (last != null && last > first && last - first <= MAX_EPISODE_RANGE) (first..last).toList() else listOf(first)

private fun animeEpisodes(text: String, year: Int?): List<Int> {
    DASH_EPISODE.find(text)?.let { m ->
        val first = m.groupValues[1].toInt()
        // "Movie - 2019": a year, not episode 2019
        if (!(m.groupValues[1].length == 4 && first == year)) {
            return episodeSpan(first, m.groupValues[2].toIntOrNull())
        }
    }
    BRACKET_RANGE.find(text)?.let { m ->
        return episodeSpan(m.groupValues[1].toInt(), m.groupValues[2].toInt())
    }
    BRACKET_EPISODE.find(text)?.let { return listOf(it.groupValues[1].toInt()) }
    return emptyList()
}

/**
 * The built-in parser ([ReleaseInfo.parse]) plus anime naming. Used where the built-in parser names no
 * episode; its answer stands otherwise ("S01E05", "E05", "Episode 5", "Season 2 - 05 - Title").
 */
object AnimeReleaseParser : ReleaseParser {
    override fun parse(name: String): ReleaseInfo {
        val base = ReleaseInfo.parse(name)
        val text = name.take(MAX_NAME_CHARS).replace('_', ' ')
        val batch = BATCH.containsMatchIn(text)
        val seasonEpisode = if (base.episodes.isEmpty()) SEASON_DASH_EPISODE.find(text) else null
        if (seasonEpisode != null) {
            val season = seasonEpisode.groupValues[1].toInt()
            val episodes = episodeSpan(seasonEpisode.groupValues[2].toInt(), seasonEpisode.groupValues[3].toIntOrNull())
            return base.copy(
                season = season,
                seasons = listOf(season),
                episodes = episodes,
                isPack = batch || episodes.size > 1,
            )
        }
        val episodes = if (base.episodes.isEmpty()) animeEpisodes(text, base.year) else emptyList()
        return when {
            episodes.isNotEmpty() -> base.copy(episodes = episodes, isPack = batch || episodes.size > 1)
            batch && !base.isPack -> base.copy(isPack = true)
            else -> base
        }
    }
}
