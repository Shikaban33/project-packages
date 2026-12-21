package io.github.shikaban33.releasepicker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReleaseInfo.parse] against real release names collected from the providers
 * (`src/test/resources/release/names.tsv`; its header explains the columns).
 *
 * Rows whose `bug` column is "-" must parse exactly as written. Rows tagged `B<n>` hold the values the
 * parser SHOULD give but doesn't yet; they are printed, not failed.
 *
 * Fixed and enforced since the W1B1 fix (their rows now say "-"): B1 episode counts ("7 серий из 7"),
 * B2 Kinozal codes ДБ / АП / ПО / СТ, B3 code lists without commas and Cyrillic code letters, B4 explicit
 * "1080p" beats "UHD"/"4K", B5 Ukrainian-only, B6 subtitles / original only, B7 Latin "Dubbed" / "VO" with
 * another language, B8 glued or spaced resolutions, B9 season lists and chains, B10 "5.1x265" and ".mkv.ts".
 *
 * Fixed by F3 and enforced (found by the re-tester of the W1B1 fix on names constructed in the trackers'
 * formats, source "made"):
 *  - B13 "En" / "Eng" inside the original title ("… / En man som heter Ove (2015)") is a title word, and
 *        "Лицензия" is a Russian dub marker ("| Лицензия, Eng").
 *  - B14 "По" as the last word of a title list before the first "/" is not Kinozal's single-voice code.
 *  - B15 A number after "Season N" that counts something ("10 bit", "12 Episodes"), and
 *        "Season 2 - 05 - Title" = episode 5 of season 2.
 * (B11, B12, B16, B17 are not about this table: see EpisodeFileTest, RankTest, ReleaseHostileNamesTest.)
 *
 * Fixed in Round 2 (source "made"; what was wrong before the fix):
 *  - B18 "Лицензия" as a title word ("Лицензия на убийство / Licence to Kill") marks an English-only or
 *        subtitled release as a Russian dub.
 *  - B19 "Season 3 10-bit": the count rule knows "10 bit" but not "10-bit" → seasons 3 and 10.
 *  - B20 "Season 2 - 10 - Title": an episode number above the season number that is not zero-padded is
 *        still read as the season range 2-10.
 *  - B21 "Season 1-2 Episodes 1-24": the count rule (B15) takes the "2" before "Episodes" for a count, so the
 *        second season is lost.
 */
class ReleaseNamesTableTest {
    private class Row(val line: Int, val cells: List<String>) {
        val source get() = cells[0]
        val name get() = cells[1]
        val bug get() = cells[10]
    }

    private fun rows(): List<Row> {
        val stream = javaClass.classLoader!!.getResourceAsStream("release/names.tsv")
            ?: error("release/names.tsv is missing from the test resources")
        val lines = stream.bufferedReader(Charsets.UTF_8).use { it.readLines() }
        val out = mutableListOf<Row>()
        var headerSeen = false
        for ((index, line) in lines.withIndex()) {
            if (line.isBlank() || line.startsWith("#")) continue
            if (!headerSeen) {
                headerSeen = true
                continue
            }
            val cells = line.split('\t')
            assertEquals("names.tsv line ${index + 1}: 11 columns expected", 11, cells.size)
            out += Row(index + 1, cells)
        }
        return out
    }

    private fun numbers(list: List<Int>): String = when {
        list.isEmpty() -> "-"
        list.size > 2 && list == (list.first()..list.last()).toList() -> "${list.first()}-${list.last()}"
        else -> list.joinToString(",")
    }

    /** Column name → (expected, actual) for every checked column that differs. */
    private fun mismatches(row: Row): List<String> {
        val info = ReleaseInfo.parse(row.name)
        val actual = listOf(
            "season" to (info.season?.toString() ?: "-"),
            "episodes" to numbers(info.episodes),
            "seasons" to numbers(info.seasons),
            "pack" to if (info.isPack) "pack" else "-",
            "resolution" to info.resolution.name,
            "russian" to if (info.russianAudio) "ru" else "-",
            "voiceover" to info.voiceover.name,
            "cam" to if (info.isCam) "cam" else "-",
        )
        val out = mutableListOf<String>()
        for ((i, pair) in actual.withIndex()) {
            val expected = row.cells[i + 2]
            if (expected != "*" && expected != pair.second) out += "${pair.first}: expected $expected, got ${pair.second}"
        }
        return out
    }

    @Test
    fun tableIsBigEnoughAndMostlyRussianTrackers() {
        val rows = rows()
        assertTrue("only ${rows.size} names", rows.size >= 200)
        val russian = setOf("kinozal", "rutor", "rutracker", "nnmclub", "lostfilm", "bitru", "megapeer", "korsars", "ultradox")
        assertTrue(rows.count { it.source in russian } >= 70)
        assertEquals("duplicate names in names.tsv", rows.size, rows.map { it.name }.toSet().size)
    }

    @Test
    fun realNamesParseAsExpected() {
        val failures = rows().filter { it.bug == "-" }.mapNotNull { row ->
            val wrong = mismatches(row)
            if (wrong.isEmpty()) null else "line ${row.line} [${row.source}] ${row.name}\n      ${wrong.joinToString("; ")}"
        }
        assertTrue("${failures.size} names parsed wrong:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    /** Never fails on a known defect; prints where each one stands so a fixer / the next tester can see it. */
    @Test
    fun knownDefectRowsAreReported() {
        val tagged = rows().filter { it.bug != "-" }
        assertTrue(tagged.all { Regex("B\\d+").matches(it.bug) })
        val fixed = tagged.filter { mismatches(it).isEmpty() }
        val open = tagged - fixed.toSet()
        println("names.tsv known-defect rows: ${open.size} still wrong, ${fixed.size} now right")
        for ((bug, list) in open.groupBy { it.bug }.toSortedMap(compareBy { it.drop(1).toInt() })) {
            println("  $bug: ${list.size} row(s), e.g. line ${list.first().line}: ${mismatches(list.first()).joinToString("; ")}")
        }
        for (row in fixed) println("  line ${row.line} (${row.bug}) now parses right: set its bug column to \"-\"")
    }
}
