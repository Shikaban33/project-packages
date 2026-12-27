package io.github.shikaban33.releasepicker

// Release groups ("[Group] Show - 05", "Show S01E05 ... H.264-GROUP") and "the same release in other
// qualities": the group of a name, the show's title as the name writes it, a variant key that ignores
// quality, the short label of one variant, and the grouping of a search's results into groups of merged
// cards. The Python port is release_groups.py (same rules, same results).

/** The group that made a release, as written ([name]) and as compared ([key]). */
data class ReleaseGroup(val name: String, val key: String)

// ── Group ────────────────────────────────────────────────────────────────────

/** A video file's extension at the end of the name. */
private val EXT = Regex("""\.(?:mkv|mp4|avi|m4v|webm|ts|mov|wmv|flv)$""", RegexOption.IGNORE_CASE)

/** A leading "[Group]" / "【Group】", or "(Group)". */
private val LEAD_BRACKET = Regex("""^\s*[\[【]([^\]】]{1,48})[\]】]""")
private val LEAD_PAREN = Regex("""^\s*\(([^)]{1,48})\)""")

/** Any "[...]" / "【...】" (an all-bracket name's parts). */
private val ANY_BRACKET = Regex("""[\[【]([^\]】]{1,200})[\]】]""")

/** Trailing "(...)" groups: alt titles and notes after a scene group ("-VARYG (Show, Multi-Subs)"). */
private val TRAIL_PARENS = Regex("""(?:\s*\((?:[^()]|\([^()]*\))*\))+\s*$""")

/**
 * A scene group at the end: "H.264-VARYG", "H 264-VARYG", "x265-Tsundere-Raws", "]- AF", " -ToonsHub".
 * Never " - Name" (spaces on both sides: an episode title or a subtitle).
 */
private val SCENE = Regex(
    """(?:(?<=[^\s-])-\s?|(?<=[\])])-\s?|(?<=\s)-)""" +
        """([A-Za-z0-9][A-Za-z0-9.&]{1,23}(?:-(?:raws|subs?|fansubs?))?)\s*$""",
    RegexOption.IGNORE_CASE,
)

/**
 * One word of a tag: resolution, CRC, episode or range, year, season/episode, source, codec, audio, language
 * and batch words. A bracket (or scene suffix) made only of these is not a group.
 */
private const val TAG_WORD =
    """\d{3,4}[pi]|4k|uhd|fhd|hd|sd|\d{3,4}\s?[x×]\s?\d{3,4}|[0-9a-f]{8}""" +
        """|\d{1,4}(?:\s*[-~]\s*\d{1,4})?(?:v\d{1,2})?|\d\.\d|(?:19|20)\d\d""" +
        """|s\d{1,3}(?:\s?e\d{1,4})?|e?p?\d{1,4}(?:v\d{1,2})?""" +
        """|(?:box|vol(?:ume)?|part|cour)[ .]?\d{1,3}""" +
        """|bd|bd-?rip|bd-?remux|blu-?ray|bdmv|remux|dvd|dvd-?rip|web|web-?dl|web-?rip|hdtv|tv|dl|rip|ray""" +
        """|hevc|avc|x\.?26[45]|h\.?\s?26[45]|av1|vp9|(?:10|8)-?bits?|hi10p?|hdr(?:10)?""" +
        """|aac(?:\d\.\d)?|flac|opus|mp3|e?ac-?3|ddp?(?:\d\.\d)?|dts|audio|dual|dual-?audio""" +
        """|multi|multi-?subs?|multi-?audio|subs?|subbed|softsubs?|dub|dubs|dubbed|eng|english|jp|jpn|jap|vostfr""" +
        """|jp-?en|raw|raws|batch|complete|weekly|end|mkv|mp4|hentai|uncensored|uncen""" +
        """|ova|oad|ona|movie|special|sp|cr|nf|amzn|hidive|bili|bilibili|b-?global"""
private val NOT_A_GROUP = Regex("""(?:$TAG_WORD)(?:[\s,+&/_.-]+(?:$TAG_WORD))*""", RegexOption.IGNORE_CASE)

/** A short label in Chinese/Japanese/Korean script only ("台配", "中台配", "简繁内封"): a tag. */
private val CJK_LABEL = Regex("[\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff\\uac00-\\ud7af\\uf900-\\ufaff]{1,4}")

private val NOT_LETTER_OR_DIGIT = Regex("""[^\p{L}\p{N}]+""")
private val LETTER = Regex("""\p{L}""")
private val ASCII_LETTER = Regex("[A-Za-z]")

/** Comparison key of a group name: lower case, letters and digits only ("Erai-raws" → "erairaws"). */
fun releaseGroupKey(group: String): String = group.lowercase().replace(NOT_LETTER_OR_DIGIT, "")

private fun isTag(text: String): Boolean =
    NOT_A_GROUP.matches(text) || CJK_LABEL.matches(text) || releaseGroupKey(text).isEmpty()

private fun lead(text: String): MatchResult? = LEAD_BRACKET.find(text) ?: LEAD_PAREN.find(text)

/** A name cut into its group and the rest. */
private class NameParts(
    /** The name (take, trim, extension stripped). */
    val text: String,
    val group: ReleaseGroup?,
    /** Where the title is: after a leading group, before a scene group, else the whole text. */
    val titlePart: String,
    /** [text] without the group (a scene name's trailing "(...)" kept). */
    val body: String,
    /** Where extras and volume numbers count: [body] without a scene name's trailing "(...)". */
    val words: String,
)

private fun groupOf(inner: String) = ReleaseGroup(inner, releaseGroupKey(inner))

private fun MatchResult.end(): Int = range.last + 1

private fun partsOf(name: String): NameParts {
    val text = name.take(MAX_NAME_CHARS).trim().replace(EXT, "")
    val m = lead(text)
    if (m != null) {
        val inner = m.groupValues[1].trim()
        if (!isTag(inner)) {
            val rest = text.substring(m.end())
            return NameParts(text, groupOf(inner), rest, rest, rest)
        }
        // "[1080p][Group] Show": the second bracket, once
        val m2 = lead(text.substring(m.end()))
        if (m2 != null) {
            val inner2 = m2.groupValues[1].trim()
            if (!isTag(inner2)) {
                val rest = text.substring(m.end() + m2.end())
                val body = text.substring(0, m.end()) + rest
                return NameParts(text, groupOf(inner2), rest, body, body)
            }
        }
    }
    val stripped = text.replace(TRAIL_PARENS, "").replace(EXT, "")
    val s = SCENE.find(stripped)
    if (s != null) {
        val group = s.groupValues[1]
        if (ASCII_LETTER.containsMatchIn(group) && !isTag(group)) {
            val before = stripped.substring(0, s.range.first)
            // stripped is a prefix of text: what follows it are the trailing "(...)"
            return NameParts(text, groupOf(group), before, before + text.substring(stripped.length), before)
        }
    }
    return NameParts(text, null, text, text, text)
}

/**
 * [name]'s release group, or null when the name shows none.
 *
 * A leading "[Group]" / "【Group】" / "(Group)" unless it is a tag (resolution, CRC, episode, year, source,
 * codec, audio, language or batch words, a short CJK label): then the next leading bracket, once. Otherwise
 * a scene suffix "-GROUP" ("H.264-VARYG", "-Tsundere-Raws", " -ToonsHub (B-Global).mkv"). " - Name" with
 * spaces and a trailing "[GRP]" are not groups.
 */
fun releaseGroup(name: String): ReleaseGroup? = partsOf(name).group

// ── Title ────────────────────────────────────────────────────────────────────

private val LEADING_JUNK = Regex("""^[\s\-–:|]+""")

/**
 * Where the title ends: a bracket, " - 05", a season/episode marker, a resolution, a source or codec word,
 * batch words, a year.
 */
private val TITLE_CUT = Regex(
    """[\[({【]""" +
        """|\s[-~]\s*\d{1,4}(?:v\d{1,2})?(?![\p{L}\p{N}])(?!-\p{L})|""" +
        B +
        """(?:s\d{1,3}(?:\s?e\d{1,4})?|e\d{1,4}|ep\.?\s?\d{1,4}|episodes?\s?\d{1,4}|seasons?\s?\d{1,2}""" +
        """|\d{1,2}(?:st|nd|rd|th)\s+season|\d{3,4}[pi]|4k|uhd|\d{3,4}\s?[x×]\s?\d{3,4}""" +
        """|bd(?:-?rip|-?remux|mv)?|blu-?ray|br-?rip|remux|dvd(?:-?rip)?|web(?:-?dl|-?rip)?|hdtv""" +
        """|hevc|avc|x\.?26[45]|h\.?\s?26[45]|av1|(?:10|8)-?bits?|hi10p?|aac|flac|opus|cr|nf|amzn|dsnp|hidive""" +
        """|batch|complete|repack|proper|multi(?:-?subs?)?|dual(?:-?audio)?|(?:19|20)\d{2})""" + E,
    RegexOption.IGNORE_CASE,
)

private const val TITLE_TRIM = " -:~_.,;|+/"

private fun titleOf(parts: NameParts): String {
    var t = parts.titlePart.replace('_', ' ')
    if (' ' !in t) t = t.replace('.', ' ') // "Show.S01E05.1080p.WEB"
    t = t.replace(LEADING_JUNK, "")
    for (attempt in 0 until 8) { // tags before the title ("[台配] Show", "[1080p] Show")
        val m = lead(t)
        if (m == null || !isTag(m.groupValues[1].trim())) break
        t = t.substring(m.end()).replace(LEADING_JUNK, "")
    }
    if (t.startsWith("[") || t.startsWith("【")) {
        // an all-bracket name ("[Group][Title][BOX12][1080P]"): the first bracket that reads like a title
        t = ANY_BRACKET.findAll(t).map { it.groupValues[1].trim() }
            .firstOrNull { LETTER.findAll(it).count() >= 3 && !isTag(it) } ?: ""
    }
    val cut = if (t.length > 1) TITLE_CUT.find(t, 1) else null
    if (cut != null) t = t.substring(0, cut.range.first)
    return t.trim { it in TITLE_TRIM || it.isWhitespace() }
}

/** The show's title as the name writes it (after the group, before the first episode/season/tech marker); "" if none. */
fun releaseTitle(name: String): String = titleOf(partsOf(name))

private val APOSTROPHES = Regex("['\u2019`]")

// "Ginpachi's" and "Ginpachis" are one title: apostrophes go, other punctuation becomes a space
private fun titleKey(title: String): String =
    title.lowercase().replace(APOSTROPHES, "").replace(NOT_LETTER_OR_DIGIT, " ").trim()

// ── Variant key ──────────────────────────────────────────────────────────────

/** Disc releases (never merged with web or TV ones). */
private val DISC = Regex(
    B + """(?:bd(?:-?rip|-?remux|mv|\d{2,3})?(?:\d{3,4}[pi])?|blu-?ray|br-?rip|remux)""" + E,
    RegexOption.IGNORE_CASE,
)
private val DVD = Regex(B + """(?:dvd(?:-?rip|5|9|-?r)?)""" + E, RegexOption.IGNORE_CASE)

/** "Vol.2", "BOX12", "Part 2", "Cour 2", "Vol.1-3": a different release of the same show. */
private val NUMBERED = Regex(
    B + """(vol(?:ume)?|box|part|cour)[ .]?(\d{1,3})(?:\s?[-~]\s?(\d{1,3}))?""" + E,
    RegexOption.IGNORE_CASE,
)

/** "3rd Season" (the built-in parser reads no season from it). */
private val ORDINAL_SEASON = Regex(B + """(\d{1,2})(?:st|nd|rd|th)\s+season""" + E, RegexOption.IGNORE_CASE)

private fun extra(pattern: String) = Regex(B + pattern + E, RegexOption.IGNORE_CASE)

/** Extras: a different release from the episodes (tag, pattern with an optional number group). */
private val EXTRAS: List<Pair<String, Regex>> = listOf(
    "ncop" to extra("""nc[ ._-]?op(\d{0,2})"""),
    "nced" to extra("""nc[ ._-]?ed(\d{0,2})"""),
    "nc" to extra("""(?:creditless|nc)()"""),
    "op" to extra("""op(\d{0,2})"""),
    "ed" to extra("""ed(\d{0,2})"""),
    "ost" to extra("""(?:ost|soundtracks?)()"""),
    "pv" to extra("""(?:pv(\d{0,2})|trailers?|previews?|teasers?)"""),
    "corner" to extra("""corner()"""),
    "sp" to extra("""(?:specials?|sp(\d{0,2}))"""),
    "ova" to extra("""(?:ova|oad)(\d{0,2})"""),
    "ova" to extra("""ona()"""),
    "movie" to extra("""(?:movies?|film|gekijouban)()"""),
    "extra" to extra("""(?:extras?|bonus|menus?)()"""),
)

/** Sorted distinct numbers, runs of 3 or more as "a-b": [1, 2, 3, 5, 6] → "1-3,5,6". */
private fun numberList(values: List<Int>): String {
    val sorted = values.distinct().sorted()
    val out = mutableListOf<String>()
    var i = 0
    while (i < sorted.size) {
        var j = i
        while (j + 1 < sorted.size && sorted[j + 1] == sorted[j] + 1) j++
        if (j - i >= 2) {
            out += "${sorted[i]}-${sorted[j]}"
            i = j + 1
        } else {
            out += sorted[i].toString()
            i++
        }
    }
    return out.joinToString(",")
}

private fun tagNumber(text: String): String = if (text.isEmpty()) "" else text.toInt().toString()

private fun numbered(text: String): List<String> {
    val out = sortedSetOf<String>()
    for (m in NUMBERED.findAll(text)) {
        var word = m.groupValues[1].lowercase()
        if (word.startsWith("vol")) word = "vol"
        var tag = word + m.groupValues[2].toInt()
        if (m.groupValues[3].isNotEmpty()) tag += "-" + m.groupValues[3].toInt()
        out += tag
    }
    return out.toList()
}

private fun extras(text: String): List<String> {
    val out = sortedSetOf<String>()
    for ((tag, pattern) in EXTRAS) {
        for (m in pattern.findAll(text)) out += tag + tagNumber(m.groupValues[1])
    }
    return out.toList()
}

private fun discClass(body: String): String = when {
    DISC.containsMatchIn(body) -> "bd"
    DVD.containsMatchIn(body) -> "dvd"
    else -> ""
}

private fun variantKeyOf(parts: NameParts, info: ReleaseInfo, groupKey: String?): String {
    if (parts.group == null || groupKey == null) return "|" + parts.text
    val words = parts.words
    var seasons = info.seasons
    if (seasons.isEmpty()) {
        ORDINAL_SEASON.find(words)?.let { seasons = listOf(it.groupValues[1].toInt()) }
    }
    // one episode: the episode names the release ("S03E11 Tokyo Colony Part 5" is an episode title)
    val numbers = if (info.episodes.size == 1 && !info.isPack) "" else numbered(words).joinToString(",")
    return "$groupKey|${titleKey(titleOf(parts))}" +
        "|s=${numberList(seasons)}|e=${numberList(info.episodes)}" +
        "|${if (info.isPack) "pack" else ""}|${discClass(parts.body)}" +
        "|n=$numbers|x=${extras(words).joinToString(",")}"
}

/**
 * Identifies a release apart from its quality: names with equal keys are one release in different qualities.
 *
 * `<group>|<title>|s=<seasons>|e=<episodes>|<pack>|<disc>|n=<vol/box/part/cour>|x=<extras>`. Resolution,
 * codec, bit depth, HDR, audio, streaming service, DUAL/MULTi, dub, CRC, REPACK/v2, the episode's title and a
 * scene name's trailing alt titles don't count; disc (BD, DVD) vs web and extras (NCOP, OST, PV, SP, OVA,
 * movie...) do. A name with no group gets "|" + the name; [groupReleases] and [mergeVariants] never merge
 * such names, even identical ones. Treat it as opaque.
 */
fun variantKey(name: String, parser: ReleaseParser = DefaultReleaseParser): String {
    val parts = partsOf(name)
    val group = parts.group ?: return "|" + parts.text
    return variantKeyOf(parts, parser.parse(name), group.key)
}

// ── Variant label ────────────────────────────────────────────────────────────

private val LABEL_RES = Regex("""(?<!\d)(2160|1080|720|576|480|360)[pi]""" + E, RegexOption.IGNORE_CASE)
private val LABEL_DIMENSIONS = Regex(B + """(\d{3,4})\s?[x×х]\s?(\d{3,4})""" + E, RegexOption.IGNORE_CASE)
private val LABEL_4K = Regex(B + """(?:4k|uhd)""" + E, RegexOption.IGNORE_CASE)

private val SERVICES: List<Pair<Regex, String>> = listOf(
    extra("""(?:cr|crunchyroll)""") to "CR",
    extra("""(?:nf|netflix)""") to "NF",
    extra("""(?:amzn|amazon)""") to "AMZN",
    extra("""(?:dsnp|disney\+?)""") to "DSNP",
    extra("""hidive""") to "HIDIVE",
    extra("""(?:bili(?:bili)?(?:[ .-]?(?:intl|international|global))?|b-?global|b-?intl)""") to "BILI",
    extra("""adn""") to "ADN",
    extra("""abema(?:tv)?""") to "ABEMA",
    extra("""hulu""") to "HULU",
    extra("""u-?next""") to "U-NEXT",
    extra("""baha(?:mut)?""") to "Baha",
    extra("""(?:iq|iqiyi)""") to "iQIYI",
)

private val LABEL_CODECS: List<Pair<Regex, String>> = listOf(
    extra("""(?:x\.?265|h\.?\s?265|hevc)""") to "HEVC",
    extra("""(?:x\.?264|h\.?\s?264|avc)""") to "AVC",
    extra("""av1""") to "AV1",
    extra("""vp9""") to "VP9",
)

private val LABEL_AUDIO: List<Pair<Regex, String>> = listOf(
    extra("""dual(?:[ -]?audio)?""") to "DUAL",
    extra("""multi(?![ -]?sub)(?:[ -]?audio)?""") to "MULTi",
    extra("""(?:(?:eng(?:lish)?[ -]?)?dub(?:bed|s)?)""") to "Dub",
)

private val LABEL_REPACK = extra("""(?:repack\d?|proper|rerip)""")
private val LABEL_VERSION = Regex("""(?:(?<=\d)|(?<![\p{L}\p{N}]))v([2-9])""" + E, RegexOption.IGNORE_CASE)

private fun labelResolution(text: String): String {
    var best = 0
    for (m in LABEL_RES.findAll(text)) best = maxOf(best, m.groupValues[1].toInt())
    for (m in LABEL_DIMENSIONS.findAll(text)) best = maxOf(best, m.groupValues[2].toInt())
    if (best > 0) return "${best}p"
    return if (LABEL_4K.containsMatchIn(text)) "4K" else ""
}

private fun labelOf(parts: NameParts): String {
    val text = parts.body
    val out = mutableListOf<String>()
    labelResolution(text).takeIf { it.isNotEmpty() }?.let { out += it }
    SERVICES.firstOrNull { it.first.containsMatchIn(text) }?.let { out += it.second }
    LABEL_CODECS.firstOrNull { it.first.containsMatchIn(text) }?.let { out += it.second }
    for ((pattern, label) in LABEL_AUDIO) {
        if (pattern.containsMatchIn(text)) out += label
    }
    if (LABEL_REPACK.containsMatchIn(text)) out += "REPACK"
    LABEL_VERSION.find(text)?.let { out += "v" + it.groupValues[1] }
    return out.joinToString(" · ")
}

/**
 * The short text of one variant's button: resolution, streaming service, codec, then DUAL / MULTi / Dub,
 * REPACK, v2 ("1080p · CR · HEVC", "720p", "1080p · NF · DUAL"); "" when the name names none.
 */
fun variantLabel(name: String): String = labelOf(partsOf(name))

// ── Grouping ─────────────────────────────────────────────────────────────────

/**
 * One release in its qualities: [members] most seeders first (then leechers, then input order), and
 * `labels[i]` the [variantLabel] of `members[i]`.
 */
class ReleaseVariants<out T>(val key: String, val members: List<T>, val labels: List<String>) {
    val best: T get() = members.first()
}

/**
 * One release group's results ([group] null = names with no group, always the last bucket): [variants]
 * ordered by their best member's seeders, then leechers, then input order.
 */
class GroupedReleases<out T>(val group: ReleaseGroup?, val variants: List<ReleaseVariants<T>>) {
    val best: T get() = variants.first().best
    val size: Int get() = variants.sumOf { it.members.size }
}

private class GroupEntry<T>(
    val item: T,
    val index: Int,
    val seeders: Int,
    val leechers: Int,
    val group: ReleaseGroup?,
    val groupKey: String?,
    /** Cards merge on it (unique for a name with no group). */
    val key: String,
    /** [ReleaseVariants.key]. */
    val cardKey: String,
    val label: String,
)

private fun <T> entriesOf(
    items: List<T>,
    name: (T) -> String,
    seeders: (T) -> Int,
    leechers: (T) -> Int,
    key: ((T) -> String?)?,
    parser: ReleaseParser,
    aliases: Map<String, String>,
): List<GroupEntry<T>> {
    val seen = HashSet<String>()
    val out = mutableListOf<GroupEntry<T>>()
    for ((index, item) in items.withIndex()) {
        val k = key?.invoke(item)
        if (k != null && !seen.add(k)) continue
        val n = name(item)
        val parts = partsOf(n)
        val group = parts.group
        val groupKey: String?
        val cardKey: String
        val mergeKey: String
        if (group != null) {
            groupKey = aliases[group.key] ?: group.key
            cardKey = variantKeyOf(parts, parser.parse(n), groupKey)
            mergeKey = cardKey
        } else {
            groupKey = null
            cardKey = "|" + parts.text
            mergeKey = "#$index" // never merged, not even with the same name
        }
        out += GroupEntry(
            item = item,
            index = index,
            seeders = seeders(item).coerceAtLeast(0),
            leechers = leechers(item).coerceAtLeast(0),
            group = group,
            groupKey = groupKey,
            key = mergeKey,
            cardKey = cardKey,
            label = labelOf(parts),
        )
    }
    return out.sortedWith(
        compareByDescending<GroupEntry<T>> { it.seeders }.thenByDescending { it.leechers }.thenBy { it.index },
    )
}

/** [entries] (already in order) as cards, in the order of their best member. */
private fun <T> cardsOf(entries: List<GroupEntry<T>>): List<ReleaseVariants<T>> {
    val cards = LinkedHashMap<String, MutableList<GroupEntry<T>>>()
    for (e in entries) cards.getOrPut(e.key) { mutableListOf() } += e
    return cards.values.map { members ->
        ReleaseVariants(members.first().cardKey, members.map { it.item }, members.map { it.label })
    }
}

/**
 * [items] by release group, the same release in several qualities merged into one card ([variantKey]).
 *
 * Cards and the variants inside them: most seeders first, then leechers, then input order (negative counts
 * count as 0). Groups: by their best card's seeders, then leechers; the bucket of names with no group
 * ([GroupedReleases.group] null, every name its own card) always last. Nothing is dropped; the same torrent is
 * listed once ([key]: an item's identity, e.g. its info hash; null = no check). Each name is parsed once.
 *
 * [name] / [seeders] / [leechers] read an item, so an app passes its own search results as they are.
 * [aliases] maps a group key to another ("emberencodes" → "ember") to merge groups.
 */
fun <T> groupReleases(
    items: List<T>,
    name: (T) -> String,
    seeders: (T) -> Int,
    leechers: (T) -> Int,
    key: ((T) -> String?)? = null,
    parser: ReleaseParser = DefaultReleaseParser,
    aliases: Map<String, String> = emptyMap(),
): List<GroupedReleases<T>> {
    val buckets = LinkedHashMap<String?, MutableList<GroupEntry<T>>>()
    for (e in entriesOf(items, name, seeders, leechers, key, parser, aliases)) {
        buckets.getOrPut(e.groupKey) { mutableListOf() } += e
    }
    val out = mutableListOf<GroupedReleases<T>>()
    for ((groupKey, members) in buckets) {
        if (groupKey == null) continue
        out += GroupedReleases(ReleaseGroup(members.first().group!!.name, groupKey), cardsOf(members))
    }
    buckets[null]?.let { out += GroupedReleases(null, cardsOf(it)) }
    return out
}

/** [groupReleases] for [ReleaseCandidate]s: their name, seeders and leechers; the same [ReleaseCandidate.key] once. */
fun <T> groupReleases(
    candidates: List<ReleaseCandidate<T>>,
    parser: ReleaseParser = DefaultReleaseParser,
    aliases: Map<String, String> = emptyMap(),
): List<GroupedReleases<ReleaseCandidate<T>>> =
    groupReleases(candidates, { it.name }, { it.seeders }, { it.leechers }, { it.key }, parser, aliases)

/**
 * The flat list of merged cards (no group headers), most seeders first (then leechers, then input order).
 * Same rules and parameters as [groupReleases].
 */
fun <T> mergeVariants(
    items: List<T>,
    name: (T) -> String,
    seeders: (T) -> Int,
    leechers: (T) -> Int,
    key: ((T) -> String?)? = null,
    parser: ReleaseParser = DefaultReleaseParser,
    aliases: Map<String, String> = emptyMap(),
): List<ReleaseVariants<T>> = cardsOf(entriesOf(items, name, seeders, leechers, key, parser, aliases))

/** [mergeVariants] for [ReleaseCandidate]s: their name, seeders and leechers; the same [ReleaseCandidate.key] once. */
fun <T> mergeVariants(
    candidates: List<ReleaseCandidate<T>>,
    parser: ReleaseParser = DefaultReleaseParser,
    aliases: Map<String, String> = emptyMap(),
): List<ReleaseVariants<ReleaseCandidate<T>>> =
    mergeVariants(candidates, { it.name }, { it.seeders }, { it.leechers }, { it.key }, parser, aliases)
