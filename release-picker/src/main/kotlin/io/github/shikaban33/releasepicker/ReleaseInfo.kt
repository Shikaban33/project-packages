package io.github.shikaban33.releasepicker

// Release-name parsing: resolution, source, codec, HDR / Dolby Vision, audio, seasons and
// episodes, CAM, year, and Russian audio tracks (Russian tracker names). Pure Kotlin.

/** Reads a release name into a [ReleaseInfo]. An app with its own naming (e.g. anime) passes its own. */
fun interface ReleaseParser {
    fun parse(name: String): ReleaseInfo
}

/** The built-in parser ([ReleaseInfo.parse]): scene and Russian tracker names of movies and TV series. */
object DefaultReleaseParser : ReleaseParser {
    override fun parse(name: String): ReleaseInfo = ReleaseInfo.parse(name)
}

/** Video height class of a release. [rank] orders them (higher = sharper). */
enum class Resolution(val label: String, val rank: Int) {
    UHD("2160p", 4),
    FHD("1080p", 3),
    HD("720p", 2),
    SD("SD", 1),
    UNKNOWN("", 0),
    ;

    companion object {
        /** "1080p", "FHD", "4K", "720", "sd"... → the matching value; anything else → [UNKNOWN]. */
        fun fromLabel(label: String?): Resolution {
            val text = label?.trim()?.lowercase() ?: return UNKNOWN
            if (text.isEmpty()) return UNKNOWN
            entries.firstOrNull { it != UNKNOWN && (it.name.lowercase() == text || it.label.lowercase() == text) }
                ?.let { return it }
            return when (text) {
                "2160", "4k" -> UHD
                "1080", "1080i" -> FHD
                "720" -> HD
                "480", "480p", "576", "576p", "360p" -> SD
                else -> detectResolution(text)
            }
        }
    }
}

/** Kind of Russian voice track; ranking prefers dubbing > multi-voice > two-voice > single-voice. */
enum class Voiceover(val rank: Int) {
    DUB(4),
    MVO(3),
    DVO(2),
    AVO(1),
    UNKNOWN(0),
}

/** Dolby Vision in a release: none, with an HDR10/HLG base layer to fall back on ("DV HDR"), or DV only. */
enum class DolbyVision { NONE, WITH_FALLBACK, ONLY }

/** What a release name says about a torrent. */
data class ReleaseInfo(
    val resolution: Resolution = Resolution.UNKNOWN,
    /** "Remux", "BluRay", "BDRip", "WEB-DL", "WEB-DLRip", "WEBRip", "HDTV", "HDRip", "DVDRip", "DVD", "TVRip", "CAM", "TS", "TC", "SCR" or "". */
    val source: String = "",
    /** "x265" (HEVC), "x264" (AVC), "AV1", "VP9", "XviD", "MPEG2" or "". */
    val codec: String = "",
    /** "10bit", "Hi10P", "Main10" named (HDR and DV imply 10-bit too, but don't set this). */
    val tenBit: Boolean = false,
    /** Dolby Vision, and whether an HDR layer is named next to it ("DV HDR10" plays as HDR10 without DV). */
    val dolbyVision: DolbyVision = DolbyVision.NONE,
    /** An HDR10 / HDR10+ / HLG layer is named (also next to DV). */
    val hdr10: Boolean = false,
    /** "DV", "HDR10+", "HDR" or "". */
    val hdr: String = "",
    /** Best audio format named: "Atmos", "TrueHD", "DTS-HD", "DTS", "DDP5.1", "DD5.1", "AC3", "AAC", "FLAC"... or "". */
    val audio: String = "",
    /** The one season this release is about, null if none or several. */
    val season: Int? = null,
    /** Episodes named (S01E02E03 → [2, 3], [01x01-09] → 1..9); empty for a whole-season pack or a movie. */
    val episodes: List<Int> = emptyList(),
    /** Every season covered (S01E02 → [1], S01-S03 → [1, 2, 3]); empty = unknown. */
    val seasons: List<Int> = emptyList(),
    val isPack: Boolean = false,
    val year: Int? = null,
    /** Camera/telesync/screener source, or sound taken from one ("Звук с TS"). */
    val isCam: Boolean = false,
    /** A Russian audio track is named (or the name is Cyrillic and says nothing else). */
    val russianAudio: Boolean = false,
    /** The Russian voiceover kind named; [Voiceover.UNKNOWN] without Russian audio. */
    val voiceover: Voiceover = Voiceover.UNKNOWN,
) {
    companion object {
        /** The built-in parser ([DefaultReleaseParser]). */
        fun parse(name: String): ReleaseInfo {
            // B16: a provider name is untrusted; real names are far shorter, and the regexes stay cheap
            val lower = name.take(MAX_NAME_CHARS).lowercase()
            val camSound = CAM_SOUND.containsMatchIn(lower)
            val forSource = lower.replace(CAM_SOUND, " ").replace(FILE_EXT_TS, " ")
            val source = SOURCES.firstOrNull { it.first.containsMatchIn(forSource) }?.second ?: ""
            var resolution = detectResolution(lower)
            if (resolution == Resolution.UNKNOWN && source in SD_SOURCES) resolution = Resolution.SD
            val codec = CODECS.firstOrNull { it.first.containsMatchIn(lower) }?.second ?: ""
            val hdr = HDRS.firstOrNull { it.first.containsMatchIn(lower) }?.second ?: ""
            val hdrLayer = HDR_LAYER.containsMatchIn(lower)
            val dv = when {
                !DV_RE.containsMatchIn(lower) -> DolbyVision.NONE
                hdrLayer -> DolbyVision.WITH_FALLBACK
                else -> DolbyVision.ONLY
            }
            val episodeInfo = parseEpisodes(lower)
            val audio = guessAudio(lower, labelMode = false)
            return ReleaseInfo(
                resolution = resolution,
                source = source,
                codec = codec,
                hdr = hdr,
                tenBit = TEN_BIT.containsMatchIn(lower),
                dolbyVision = dv,
                hdr10 = hdrLayer,
                audio = detectAudioFormat(lower),
                season = episodeInfo.seasons.singleOrNull(),
                episodes = episodeInfo.episodes,
                seasons = episodeInfo.seasons,
                isPack = episodeInfo.complete || episodeInfo.episodes.size > 1 ||
                    (episodeInfo.seasons.isNotEmpty() && episodeInfo.episodes.isEmpty()),
                year = detectYear(lower.replace(DIMENSIONS, " ")),
                isCam = camSound || source in CAM_SOURCES,
                russianAudio = audio.russian,
                voiceover = if (audio.russian) audio.voice else Voiceover.UNKNOWN,
            )
        }
    }
}

/**
 * Whether this release has [episode] of [season]: a single or multi-episode release naming it,
 * or a pack of that season. When the name says nothing about seasons, it can't be ruled out (true).
 */
fun ReleaseInfo.contains(season: Int, episode: Int): Boolean {
    if (seasons.isEmpty()) return episodes.isEmpty() || episode in episodes
    if (season !in seasons) return false
    if (episodes.isEmpty() || seasons.size > 1) return true
    return episode in episodes
}

// ── Building blocks ──────────────────────────────────────────────────────────

/** Text the parser reads of one name, path part or label (B16: long hostile names). */
const val MAX_NAME_CHARS = 500

/** Not preceded / followed by a letter or digit (Unicode-aware, unlike \b on newer JDKs). */
internal const val B = "(?<![\\p{L}\\p{N}])"
internal const val E = "(?![\\p{L}\\p{N}])"

/** [pattern] as a whole word; input is lowercased by the callers. */
internal fun word(pattern: String) = Regex("$B(?:$pattern)$E", RegexOption.IGNORE_CASE)

/** "1080p", "720i", also glued to a word: "BD1080P", "BDRip720p", "m720p" (but not to a digit). */
private val EXPLICIT_RES = Regex("(?<!\\d)(2160|1080|720|576|480|360)[pi]$E", RegexOption.IGNORE_CASE)

/** Frame size "1920x1080", "1920 x 1080", "720×576". */
private val DIMENSIONS = Regex("$B(\\d{3,4})\\s?[x×х]\\s?(\\d{3,4})$E", RegexOption.IGNORE_CASE)

/** Only used when no explicit "NNNNp" / frame size is given: "UHD BDRip 1080p" is a 1080p rip. */
private val UHD_WORDS = word("2160|4k|uhd")
private val FHD_WORDS = word("fhd|full ?hd")
private val SD_WORDS = word("sd")

private fun dimensionClass(width: Int, height: Int): Resolution = when {
    width >= 3800 || height >= 2000 -> Resolution.UHD
    width >= 1900 || height >= 1000 -> Resolution.FHD
    width >= 1200 || height >= 700 -> Resolution.HD
    else -> Resolution.SD
}

/** An explicit "NNNNp" or frame size wins over "UHD"/"4K"/"FHD" words; among explicit ones the highest. */
internal fun detectResolution(lower: String): Resolution {
    var best = Resolution.UNKNOWN
    for (m in EXPLICIT_RES.findAll(lower)) {
        val r = when (m.groupValues[1]) {
            "2160" -> Resolution.UHD
            "1080" -> Resolution.FHD
            "720" -> Resolution.HD
            else -> Resolution.SD
        }
        if (r.rank > best.rank) best = r
    }
    for (m in DIMENSIONS.findAll(lower)) {
        val r = dimensionClass(m.groupValues[1].toInt(), m.groupValues[2].toInt())
        if (r.rank > best.rank) best = r
    }
    if (best != Resolution.UNKNOWN) return best
    return when {
        UHD_WORDS.containsMatchIn(lower) -> Resolution.UHD
        FHD_WORDS.containsMatchIn(lower) -> Resolution.FHD
        SD_WORDS.containsMatchIn(lower) -> Resolution.SD
        else -> Resolution.UNKNOWN
    }
}

/** A ".ts" extension after a video one ("Movie.480p.BDRip.mkv.ts") is a file name, not a telesync. */
private val FILE_EXT_TS = Regex("\\.(?:mkv|mp4|avi|m4v|mov|wmv|m2ts)\\.ts$")

/** Sound taken from a cinema recording, in an otherwise clean release. */
private val CAM_SOUND = Regex("звук\\s+с\\s+(?:ts|cam|тс|экранки|camrip)$E", RegexOption.IGNORE_CASE)

/** In priority order: the first that matches names the source. */
private val SOURCES: List<Pair<Regex, String>> = listOf(
    word("hd-?cam|cam-?rip|cam|экранка") to "CAM",
    word("hd-?ts|telesync|ts|ts-?rip|pdvd") to "TS",
    word("hd-?tc|telecine|tc") to "TC",
    word("dvd-?scr|bd-?scr|web-?scr|scr|screener") to "SCR",
    word("bd-?remux|remux") to "Remux",
    word("bd-?rip|br-?rip") to "BDRip",
    word("blu-?ray|bdmv|bd(?:25|50|66|100)") to "BluRay",
    word("web-?dl-?rip") to "WEB-DLRip",
    word("web-?dl|web") to "WEB-DL",
    word("web-?rip") to "WEBRip",
    word("hdtv(?:-?rip)?") to "HDTV",
    word("hd-?rip") to "HDRip",
    word("dvd-?rip") to "DVDRip",
    word("dvd(?:5|9)?|dvd-?r") to "DVD",
    word("tv-?rip|sat-?rip|dvb") to "TVRip",
)
private val CAM_SOURCES = setOf("CAM", "TS", "TC", "SCR")

/** Sources that are standard definition when the name gives no resolution. */
private val SD_SOURCES = setOf("BDRip", "WEB-DLRip", "DVDRip", "DVD", "HDRip", "TVRip")

private val CODECS: List<Pair<Regex, String>> = listOf(
    word("x\\.?265|h\\.?265|hevc") to "x265",
    word("x\\.?264|h\\.?264|avc") to "x264",
    word("av1") to "AV1",
    word("xvid|divx") to "XviD",
    word("vp9") to "VP9",
    word("mpeg-?2|h\\.?262") to "MPEG2",
)

/** "10bit", "10-bit", "10 bit", "10бит", "Hi10P", "Main10". */
private val TEN_BIT = word("10[ .-]?(?:bits?|бит)|hi10p?|main ?10")
private val DV_RE = word("dv|dovi|dolby ?vision")
/** An HDR layer a player without Dolby Vision can show instead ("DV HDR", "DoVi.HDR10+", "DV HLG"). */
private val HDR_LAYER = word("hdr10\\+|hdr10p|hdr10 ?plus|hdr10|hdr|hlg")

private val HDRS: List<Pair<Regex, String>> = listOf(
    word("dv|dovi|dolby ?vision") to "DV",
    word("hdr10\\+|hdr10p|hdr10 ?plus") to "HDR10+",
    word("hdr10|hdr|hlg") to "HDR",
)

private val DDP_RE = Regex("$B(?:ddp|dd\\+|e-?ac-?3)(?:\\s?(\\d)[ .](\\d))?$E", RegexOption.IGNORE_CASE)
private val DD_RE = Regex("$B(dd|ac-?3)(?:\\s?(\\d)[ .](\\d))?$E", RegexOption.IGNORE_CASE)

private val ATMOS_RE = word("atmos")
private val TRUEHD_RE = word("true-?hd")
private val DTSHD_RE = word("dts-?hd(?:[ .-]?ma)?|dts-?x|dts:x")
private val DTS_RE = word("dts")
private val LATER_AUDIO: List<Pair<Regex, String>> = listOf(
    word("aac(?:\\s?\\d[ .]\\d)?") to "AAC",
    word("flac") to "FLAC",
    word("mp3") to "MP3",
    word("opus") to "Opus",
)

private fun detectAudioFormat(lower: String): String {
    if (ATMOS_RE.containsMatchIn(lower)) return "Atmos"
    if (TRUEHD_RE.containsMatchIn(lower)) return "TrueHD"
    if (DTSHD_RE.containsMatchIn(lower)) return "DTS-HD"
    if (DTS_RE.containsMatchIn(lower)) return "DTS"
    val ddp = DDP_RE.find(lower)
    if (ddp != null) {
        val a = ddp.groupValues[1]
        val b = ddp.groupValues[2]
        return if (a.isNotEmpty()) "DDP$a.$b" else "DDP"
    }
    val dd = DD_RE.find(lower)
    if (dd != null) {
        if (dd.groupValues[1] != "dd") return "AC3"
        val a = dd.groupValues[2]
        val b = dd.groupValues[3]
        return if (a.isNotEmpty()) "DD$a.$b" else "DD"
    }
    return LATER_AUDIO.firstOrNull { it.first.containsMatchIn(lower) }?.second ?: ""
}

private val YEAR_IN_BRACKETS = Regex("[(\\[]\\s*((?:19|20)\\d{2})(?!\\d)")
private val YEAR = Regex("$B((?:19|20)\\d{2})$E")

/** "(1994)" or "[2022]" first; otherwise the last bare year (scene names put it after the title). */
private fun detectYear(lower: String): Int? {
    YEAR_IN_BRACKETS.find(lower)?.let { return it.groupValues[1].toInt() }
    return YEAR.findAll(lower).lastOrNull()?.groupValues?.get(1)?.toInt()
}

// ── Seasons and episodes ─────────────────────────────────────────────────────

private class EpisodeInfo(val seasons: List<Int>, val episodes: List<Int>, val complete: Boolean)

/** S01E02, S1E2, S01.E02, S01E02E03, S01E02-E05, S01E02-05. */
private val SXE = Regex("${B}s(\\d{1,3})[ .]?e(\\d{1,4})((?:-?e\\d{1,4}){0,40})(?:-(\\d{1,4}))?$E")
private val SXE_CHAIN = Regex("(-?)e(\\d{1,4})")

/** S01E01-S05E13: from one season's episode to another's. */
private val SXE_CROSS = Regex("${B}s(\\d{1,2})[ .]?e(\\d{1,4})\\s?-\\s?s(\\d{1,2})[ .]?e(\\d{1,4})$E")

/** 1x05, [01x01-09 из 09]; not audio channels glued to a codec ("DTS.5.1x265"). */
private val X_NOTATION = Regex("$B(?<!\\d[.,])(\\d{1,2})x(\\d{1,3})(?:\\s?-\\s?(\\d{1,3}))?$E")

/** S01-S03, S01-03, S01-S02-S03-S04-S05. */
private val SEASON_RANGE = Regex("${B}s(\\d{1,2})((?:\\s?-\\s?s?\\d{1,2}){1,40})$E")
private val NUMBER = Regex("\\d{1,4}")

/** A lone S01 / [S01]. */
private val SEASON_TOKEN = Regex("${B}s(\\d{1,2})$E")

/** A list item must not be glued to letters/digits nor be the "5" of "5.1". */
private const val LIST_END = "(?![\\p{L}\\p{N}])(?![.,]\\d)"

/**
 * A number that counts something ("10 bit", "10-bit", "12 Episodes", "10 серий"), not a season (B15, B19).
 * Not when the word labels numbers after it ("Season 1-2 Episodes 1-24": "2" is a season, B21).
 */
private const val NOT_A_COUNT =
    "(?![ .\\-]*+(?:bits?|episodes?|eps?|серий|серии|серия|эпизод\\p{L}*|parts?|частей|части)(?![\\p{L}\\p{N}])" +
        "(?![ .:]*+\\d{1,4}(?:\\s*+[-–]\\s*+\\d{1,4})?(?![\\p{L}\\p{N}])))"

/** Season 1, Seasons 1-3, Season 1 to 8, Season 1 2 & 3, Seasons 1, 2, 3 (B16: at most 40 items). */
private val SEASON_EN = Regex(
    "${B}seasons?[ .:]*+(\\d{1,2})$E" +
        "((?:\\s*+(?:-|–|to|,|&|and|\\+)\\s*+\\d{1,2}$LIST_END$NOT_A_COUNT|\\s++\\d{1,2}$LIST_END$NOT_A_COUNT){0,40})",
)

/** "Season 2 - 05 - Title", "Season 2 - 10 - Title", "Season 1 - 2" (file stem): an episode of that season (B20). */
private val SEASON_DASH_EPISODE = Regex("${B}season[ .]?(\\d{1,2}) - (\\d{1,3})(?= - |\\s*$)")
private val LIST_ITEM = Regex("(-|–|to|,|&|and|\\+)?\\s*(\\d{1,2})")

/** "1 сезон", "1-3 сезоны", "2-й сезон". */
private val SEASON_RU_BEFORE = Regex("$B(\\d{1,2})(?:\\s*+[-–]\\s*+(\\d{1,2}))?\\s*+(?:-?(?:й|ый|ой))?\\s*+сезон")

/** "Сезон 1", "Сезоны 1-3", "сезон: 2". */
private val SEASON_RU_AFTER = Regex("${B}сезон\\p{L}*+[:\\s]*+(\\d{1,2})(?:\\s*+[-–]\\s*+(\\d{1,2}))?$E")

/** "Серия 5", "Серии 1-5", "серии: 1-8". */
private val EPISODE_RU_AFTER = Regex("${B}сери[яиюй]\\p{L}*+[:\\s]*+(\\d{1,4})(?:\\s*+[-–]\\s*+(\\d{1,4}))?$E")

/**
 * "5 серия", "1-5 серии", "5-я серия". A single number before plural "серий"/"серии"
 * ("16 серий из 16", "33 серии из 33", "(13 серий)") is an episode COUNT, not an episode.
 */
private val EPISODE_RU_BEFORE = Regex("$B(\\d{1,4})(?:\\s*+[-–]\\s*+(\\d{1,4}))?\\s*+(-?(?:я|й|ая))?\\s*+(сери[яиюй])")

private fun isEpisodeCount(m: MatchResult): Boolean =
    m.groupValues[2].isEmpty() && m.groupValues[3].isEmpty() && (m.groupValues[4] == "серий" || m.groupValues[4] == "серии")

/** "Episode 5", "Ep 05", "Episodes 1-5". */
private val EPISODE_EN = Regex("${B}(?:episodes?|ep)[ .]?(\\d{1,4})(?:\\s?-\\s?(\\d{1,4}))?$E")

/** A lone "E05" / "E01-E03". */
private val EPISODE_TOKEN = Regex("${B}e(\\d{1,4})(?:\\s?-\\s?e?(\\d{1,4}))?$E")

private val COMPLETE = word("complete|полн\\p{L}* сезон|все сезоны|все серии")

/** a..b for a sane range, else just the numbers given. */
private fun span(a: Int, b: Int?, maxSpan: Int): List<Int> = when {
    b == null || b == a -> listOf(a)
    b > a && b - a <= maxSpan -> (a..b).toList()
    else -> listOf(a, b).distinct().sorted()
}

/** Adds [n] to [list]; for a range ("E02-E05") also everything between the last one and [n]. */
private fun extendEpisodes(list: MutableList<Int>, n: Int, isRange: Boolean) {
    val prev = list.last()
    if (isRange && n > prev && n - prev <= 2000) {
        list.addAll((prev + 1)..n)
    } else {
        list.add(n)
    }
}

private fun MatchResult.int(group: Int): Int? = groupValues[group].takeIf { it.isNotEmpty() }?.toIntOrNull()

/** [first] then the "2 & 3", " to 5", ", 4" items of [tail]; "-"/"–"/"to" make a range. */
private fun numberList(first: Int, tail: String, maxSpan: Int): List<Int> {
    val out = mutableListOf(first)
    for (m in LIST_ITEM.findAll(tail)) {
        val n = m.groupValues[2].toInt()
        val sep = m.groupValues[1]
        val prev = out.last()
        if ((sep == "-" || sep == "–" || sep == "to") && n > prev && n - prev <= maxSpan) {
            out.addAll((prev + 1)..n)
        } else {
            out.add(n)
        }
    }
    return out.distinct().sorted()
}

/** S01 then "-S02-S03" / "-03": each link a range from the one before. */
private fun seasonChain(first: Int, tail: String): List<Int> {
    val out = mutableListOf(first)
    for (m in NUMBER.findAll(tail)) {
        val n = m.value.toInt()
        val prev = out.last()
        if (n > prev && n - prev <= 100) out.addAll((prev + 1)..n) else out.add(n)
    }
    return out.distinct().sorted()
}

private fun parseEpisodes(lower: String): EpisodeInfo {
    var seasons: List<Int> = emptyList()
    var episodes: List<Int> = emptyList()
    // a cross-season range ("S01E01-S05E13") names no single episode: a pack
    var noEpisodes = false

    val cross = SXE_CROSS.find(lower)
    val sxe = if (cross == null) SXE.find(lower) else null
    if (cross != null) {
        val s1 = cross.int(1)!!
        val s2 = cross.int(3)!!
        if (s1 == s2) {
            seasons = listOf(s1)
            episodes = span(cross.int(2)!!, cross.int(4), 2000)
        } else {
            seasons = span(s1, s2, 100)
            noEpisodes = true
        }
    } else if (sxe != null) {
        val season = sxe.int(1)!!
        val list = mutableListOf(sxe.int(2)!!)
        for (link in SXE_CHAIN.findAll(sxe.groupValues[3])) {
            extendEpisodes(list, link.groupValues[2].toInt(), isRange = link.groupValues[1] == "-")
        }
        val end = sxe.int(4)
        if (end != null) extendEpisodes(list, end, isRange = true)
        seasons = listOf(season)
        episodes = list.distinct().sorted()
    } else {
        X_NOTATION.find(lower)?.let { m ->
            seasons = listOf(m.int(1)!!)
            episodes = span(m.int(2)!!, m.int(3), 2000)
        }
    }

    if (seasons.isEmpty()) {
        SEASON_RANGE.find(lower)?.let { seasons = seasonChain(it.int(1)!!, it.groupValues[2]) }
    }
    if (seasons.isEmpty()) {
        seasons = SEASON_TOKEN.findAll(lower).map { it.int(1)!! }.distinct().sorted().toList()
    }
    if (seasons.isEmpty() && episodes.isEmpty()) {
        SEASON_DASH_EPISODE.find(lower)?.let { m ->
            seasons = listOf(m.int(1)!!)
            episodes = listOf(m.int(2)!!)
        }
    }
    if (seasons.isEmpty()) {
        val en = SEASON_EN.find(lower)
        if (en != null) {
            seasons = numberList(en.int(1)!!, en.groupValues[2], 100)
        } else {
            val m = SEASON_RU_BEFORE.find(lower) ?: SEASON_RU_AFTER.find(lower)
            if (m != null) seasons = span(m.int(1)!!, m.int(2), 100)
        }
    }
    if (episodes.isEmpty() && !noEpisodes) {
        val after = EPISODE_RU_AFTER.find(lower)
        val before = if (after == null) EPISODE_RU_BEFORE.find(lower) else null
        val m = when {
            after != null -> after
            before != null -> if (isEpisodeCount(before)) null else before
            else -> EPISODE_EN.find(lower) ?: EPISODE_TOKEN.find(lower)
        }
        if (m != null) episodes = span(m.int(1)!!, m.int(2), 2000)
    }
    return EpisodeInfo(seasons, episodes, COMPLETE.containsMatchIn(lower))
}

// ── Russian audio ────────────────────────────────────────────────────────────

private class AudioGuess(val russian: Boolean, val voice: Voiceover)

private val CYRILLIC = Regex("[\\u0400-\\u04FF]")

/** Letters Ukrainian (or Belarusian) has and Russian doesn't. */
private val UKRAINIAN_LETTERS = Regex("[\\u0456\\u0457\\u0454\\u0491]")

/** Subtitle languages ("Sub Rus", "Subs: Rus, Eng", "RusSub", "Субтитры: русские") are not audio. */
private val SUBTITLE_PHRASES = listOf(
    Regex(
        "${B}(?:sub(?:s|titles?)?|суб(?:титры|т)?)\\.?\\s*+[:\\-(]?\\s*+" +
            "(?:(?:rus|eng|ru|en|ukr|рус\\p{L}*+|англ\\p{L}*+|укр\\p{L}*+)$E[\\s,./+&]*+){1,12}",
    ),
    Regex("${B}(?:rus|eng|ru|en|рус\\p{L}*+)\\s*+[-.]?\\s*+sub(?:s|titles?)?$E"),
)

/** Each marker means Russian audio; its voiceover kind (UNKNOWN = Russian, kind not said). */
private val VOICE_MARKERS: List<Pair<Regex, Voiceover>> = listOf(
    word("дубляж|дубл|дб|дублир\\p{L}*|дублированн\\p{L}*|невафильм|nevafilm|sdi media") to Voiceover.DUB,
    word(
        "mvo|многоголос\\p{L}*|пм|лм|lostfilm|lost film|newstudio|new studio|hdrezka(?: studio)?|rezka|" +
            "jaskier|alexfilm|baibako|tvshows|coldfilm|amedia|ideafilm|novamedia|red head sound|rhs|" +
            "пифагор|le-production|movie dubbing",
    ) to Voiceover.MVO,
    word("dvo|двухголос\\p{L}*|пд|лд|кубик в кубе|kubik(?:[ .&]?(?:v|in)?[ .&]?kube)?") to Voiceover.DVO,
    word(
        "avo|одноголос\\p{L}*|авторск\\p{L}*|ло|ап|гаврилов\\p{L}*|gavrilov|живов\\p{L}*|володарск\\p{L}*|" +
            "сыендук|михалев\\p{L}*|сербин\\p{L}*|пучков\\p{L}*|гоблин\\p{L}*|goblin",
    ) to Voiceover.AVO,
    word("rus|russian|рус|русск\\p{L}*|профессиональн\\p{L}*|любительск\\p{L}*|хабар") to Voiceover.UNKNOWN,
)

/**
 * Latin words other languages use too ("Telugu Dubbed", "VO + Sub esp"): Russian only with Cyrillic in
 * the name or another Russian marker, or in a Latin name that names no other language.
 */
private val WEAK_MARKERS: List<Pair<Regex, Voiceover>> = listOf(
    word("dub|dubbed") to Voiceover.DUB,
    word("vo") to Voiceover.AVO,
)

/** Means a Russian track only in a Cyrillic name ("Фильм ... | iTunes" = the licensed dub). */
private val CYRILLIC_NAME_MARKERS: List<Pair<Regex, Voiceover>> = listOf(
    word("itunes") to Voiceover.DUB,
)

/**
 * Kinozal's "ПО" (single-voice) code, only inside its code list ("ДБ, ПО (Омикрон), АП"): "по" is also a word.
 * Matched only after the first "/", so a title list ("Тинки-Винки, Дипси, Ляля, По / …") never counts (B14).
 */
private val KINOZAL_PO = Regex("(?:^|[/,])\\s*(?:\\d\\s*[xх]\\s*)?по\\s*(?=[,(/]|$)")

/** Kinozal's audio slot holding only "СТ" (subtitles): "/ СТ /". */
private val KINOZAL_SUBS_ONLY = Regex("(?:^|/)\\s*(?:\\d\\s*[xх]\\s*)?ст\\s*(?=/|$)")

/** Ukrainian track, also counted "2xUkr". */
private val UKR_HINT = Regex(
    "(?:(?<![\\p{L}\\p{N}])|(?<=\\d[xх]))(?:ukr|укр|украинск\\p{L}*|україн\\p{L}*)(?![\\p{L}\\p{N}])",
)

/** An English track named ("[EN / EN Sub]", "Original Eng"); "ru" next to it keeps the name Russian. */
private val ENG_HINT = word("eng|en")
private val RU_WORD = word("ru")

/** Other audio languages: a Latin name with one of these and a bare "Dubbed"/"VO" is not Russian. */
private val FOREIGN_LANGUAGE = word(
    "telugu|tamil|hindi|malayalam|kannada|bengali|punjabi|marathi|urdu|esp|spa|spanish|español|espanol|" +
        "castellano|latino|lat|ita|italian|fre|french|fra|vf|vff|vfq|vostfr|ger|german|deu|por|portuguese|pt|" +
        "tur|turkish|ara|arabic|chi|chinese|jpn|japanese|kor|korean|pol|polish|pl|cze|czech|cz|hun|hungarian|" +
        "eng|english|ukr|ukrainian|swe|swedish|dutch|nl",
)

/** Rutracker-style audio codes after "|": "| D, P, A", "| D P P2 A", Cyrillic "| А". O / Sub = original audio only. */
private val AUDIO_CODE = Regex("(d|д|[pр]\\d?|l\\d?|[aа]|[oо]|sub|subs)(?:\\s*\\(.*\\))?")
private val BARE_AUDIO_CODE = Regex("d|д|[pр]\\d?|l\\d?|[aа]|[oо]|sub|subs")
private val WHITESPACE = Regex("\\s+")

/** Cyrillic look-alikes ("Д", "Р", "А", "О") as the Latin code letter. */
private fun latinCode(code: String): String = code
    .replace('д', 'd').replace('р', 'p').replace('а', 'a').replace('о', 'o')

/** The codes in one comma-separated item: "a (гоблин)" → [a]; "d p p2 a" → all four, only if every word is a code. */
private fun audioCodes(item: String): List<String> {
    val t = item.trim()
    if (t.isEmpty()) return emptyList()
    AUDIO_CODE.matchEntire(t)?.let { return listOf(latinCode(it.groupValues[1])) }
    val words = t.split(WHITESPACE)
    if (words.size > 1 && words.all { BARE_AUDIO_CODE.matches(it) }) return words.map { latinCode(it) }
    return emptyList()
}

private fun codeVoice(code: String): Voiceover? = when (code) {
    "d" -> Voiceover.DUB
    "p", "l" -> Voiceover.MVO
    "p2", "l2" -> Voiceover.DVO
    "p1", "l1", "a" -> Voiceover.AVO
    else -> null
}

/** Says "not Russian" when no Russian marker is found (in label mode, anywhere; else only after "|"). */
private val NOT_RUSSIAN_HINT = word(
    "оригинал\\p{L}*|original|sub|subs|субтитр\\p{L}*|ukr|укр\\p{L}*|україн\\p{L}*",
)
private val LABEL_NOT_RUSSIAN = word("eng|english|en|ua|англ\\p{L}*|o|orig")

/**
 * Russian audio and its voiceover kind from a lowercased name. [labelMode] is for a provider's
 * audio label ("Дубляж", "LostFilm", "eng"): there Cyrillic alone isn't enough when it says "original".
 */
private fun guessAudio(lower: String, labelMode: Boolean): AudioGuess {
    var text = lower
    for (re in SUBTITLE_PHRASES) text = text.replace(re, " ")
    var explicit = false
    var voice = Voiceover.UNKNOWN
    fun mark(kind: Voiceover) {
        explicit = true
        if (kind.rank > voice.rank) voice = kind
    }
    for ((re, kind) in VOICE_MARKERS) {
        if (re.containsMatchIn(text)) mark(kind)
    }
    if (LICENSE_MARKER.containsMatchIn(if (labelMode) text else withoutTitle(text))) mark(Voiceover.DUB)
    val afterTitle = text.indexOf('/').let { if (it < 0) "" else text.substring(it + 1) }
    if (KINOZAL_PO.containsMatchIn(afterTitle)) mark(Voiceover.AVO)
    var originalHint = false
    val listParts: List<String> = if (labelMode) emptyList() else text.split('|').drop(1)
    for (part in listParts) {
        for (item in part.split(',', ';', '+', '/')) {
            for (code in audioCodes(item)) {
                val kind = codeVoice(code)
                if (kind == null) originalHint = true else mark(kind)
            }
        }
        if (NOT_RUSSIAN_HINT.containsMatchIn(part)) originalHint = true
    }
    val cyrillic = CYRILLIC.containsMatchIn(lower)
    val ukrainian = UKR_HINT.containsMatchIn(text)
    if (!ukrainian) {
        // Latin "Dub"/"VO": Russian with Cyrillic or another Russian marker, or when no other language is named
        val foreign = FOREIGN_LANGUAGE.containsMatchIn(text)
        for ((re, kind) in WEAK_MARKERS) {
            if (re.containsMatchIn(text) && (cyrillic || explicit || !foreign)) mark(kind)
        }
        if (cyrillic) {
            for ((re, kind) in CYRILLIC_NAME_MARKERS) {
                if (re.containsMatchIn(text)) mark(kind)
            }
        }
    }
    if (labelMode && (NOT_RUSSIAN_HINT.containsMatchIn(text) || LABEL_NOT_RUSSIAN.containsMatchIn(text))) {
        originalHint = true
    }
    if (ukrainian) originalHint = true
    if (!labelMode) {
        val forEng = withoutOriginalTitle(text)
        if (ENG_HINT.containsMatchIn(forEng) && !RU_WORD.containsMatchIn(forEng)) originalHint = true
        if (KINOZAL_SUBS_ONLY.containsMatchIn(text)) originalHint = true
    }
    if (explicit) return AudioGuess(true, voice)
    val russian = cyrillic && !originalHint && !UKRAINIAN_LETTERS.containsMatchIn(lower)
    return AudioGuess(russian, Voiceover.UNKNOWN)
}

/**
 * [text] without the original title of "Русское название / Original Title (2015) …" (B13): there "En" is a
 * title word ("En man som heter Ove"), not an English track. Only when a Cyrillic title comes before " / ";
 * the original title runs to the first "(", "[", "|" or " / ".
 */
private fun withoutOriginalTitle(text: String): String {
    val slash = text.indexOf(" / ")
    if (slash < 0 || !CYRILLIC.containsMatchIn(text.substring(0, slash))) return text
    val start = slash + 3
    val ends = listOf(text.indexOf('(', start), text.indexOf('[', start), text.indexOf('|', start), text.indexOf(" / ", start))
    val end = ends.filter { it >= 0 }.minOrNull() ?: text.length
    return text.substring(0, start) + " " + text.substring(end)
}

/** "Лицензия" = the licensed Russian dub, but also a title word ("Лицензия на убийство", B18). */
private val LICENSE_MARKER = word("лицензи\\p{L}*")

/**
 * [text] without its title part: everything before the first "(", "[" or "|" (B18). A name with none of
 * them has no part known to be outside the title, so it is kept whole.
 */
private fun withoutTitle(text: String): String {
    val end = listOf(text.indexOf('('), text.indexOf('['), text.indexOf('|')).filter { it >= 0 }.minOrNull()
        ?: return text
    return text.substring(end)
}

private val RU_LANGUAGE_CODES = setOf("ru", "rus", "russian", "рус", "русский", "ru-ru")

/** Whether one provider audio label ("rus", "Дубляж", "LostFilm") is a Russian track. */
fun isRussianAudioLabel(label: String): Boolean {
    val text = label.take(MAX_NAME_CHARS).trim().lowercase()
    return text in RU_LANGUAGE_CODES || guessAudio(text, labelMode = true).russian
}

/** The Russian voiceover kind one provider audio label names ([Voiceover.UNKNOWN] when it names none). */
fun audioLabelVoiceover(label: String): Voiceover =
    guessAudio(label.take(MAX_NAME_CHARS).trim().lowercase(), labelMode = true).voice
