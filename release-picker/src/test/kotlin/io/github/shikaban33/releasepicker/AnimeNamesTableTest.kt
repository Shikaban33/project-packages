package io.github.shikaban33.releasepicker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AnimeReleaseParser], [releaseGroup], [variantKey] and [variantLabel] against real anime release names
 * (`src/test/resources/release/anime.tsv`; its header explains the columns). The Python port reads the same
 * file (python/tests/test_anime_table.py), so both languages give the same groups, keys and labels.
 *
 * Guards: "Gintama - 3-nen Z-gumi Ginpachi-sensei - 11" read as episode 3 (the dash rule took "- 3-nen");
 * "Spy x Family Season 3 - 12 [1080p]" read as seasons 3..12; Vol.1/2/3, BOX12/13, BD vs WEB and extras
 * (NCOP, Fanart Corner) merged into one card; names with no group merged at all.
 */
class AnimeNamesTableTest {
    private class Row(val line: Int, val cells: List<String>) {
        val source get() = cells[0]
        val name get() = cells[1]
        val variant get() = cells[8]
        val bug get() = cells[11]
    }

    private fun rows(): List<Row> {
        val stream = javaClass.classLoader!!.getResourceAsStream("release/anime.tsv")
            ?: error("release/anime.tsv is missing from the test resources")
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
            assertEquals("anime.tsv line ${index + 1}: 12 columns expected", 12, cells.size)
            out += Row(index + 1, cells)
        }
        return out
    }

    private fun numbers(list: List<Int>): String = when {
        list.isEmpty() -> "-"
        list.size > 2 && list == (list.first()..list.last()).toList() -> "${list.first()}-${list.last()}"
        else -> list.joinToString(",")
    }

    private fun mismatches(row: Row): List<String> {
        val info = AnimeReleaseParser.parse(row.name)
        val actual = listOf(
            "group" to (releaseGroup(row.name)?.name ?: "-"),
            "season" to (info.season?.toString() ?: "-"),
            "episodes" to numbers(info.episodes),
            "seasons" to numbers(info.seasons),
            "pack" to if (info.isPack) "pack" else "-",
            "resolution" to info.resolution.name,
        )
        val out = mutableListOf<String>()
        for ((i, pair) in actual.withIndex()) {
            val expected = row.cells[i + 2]
            if (expected != "*" && expected != pair.second) out += "${pair.first}: expected $expected, got ${pair.second}"
        }
        val label = variantLabel(row.name).ifEmpty { "-" }
        if (row.cells[9] != "*" && row.cells[9] != label) out += "label: expected ${row.cells[9]}, got $label"
        val key = variantKey(row.name, AnimeReleaseParser)
        if (row.cells[10] != "*" && row.cells[10] != key) out += "key: expected ${row.cells[10]}, got $key"
        return out
    }

    @Test
    fun tableIsBigEnoughAndHasNoDuplicates() {
        val rows = rows()
        assertTrue("only ${rows.size} names", rows.size >= 60)
        assertEquals("duplicate names in anime.tsv", rows.size, rows.map { it.name }.toSet().size)
        assertTrue(rows.all { it.bug == "-" || Regex("B\\d+").matches(it.bug) })
    }

    @Test
    fun realNamesReadAsExpected() {
        val failures = mutableListOf<String>()
        for (row in rows()) {
            val wrong = mismatches(row)
            if (wrong.isEmpty()) continue
            val text = "line ${row.line} [${row.source}] ${row.name}\n      ${wrong.joinToString("; ")}"
            if (row.bug == "-") failures += text else println("known defect ${row.bug}: $text")
        }
        assertTrue("${failures.size} names read wrong:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    /** Same letter in a block = one release in several qualities (equal keys); different letters never merge. */
    @Test
    fun variantsMergeOnlyAsLabelled() {
        val failures = mutableListOf<String>()
        for ((source, block) in rows().filter { it.variant != "*" && it.bug == "-" }.groupBy { it.source }) {
            val keys = block.groupBy({ it.variant }) { variantKey(it.name, AnimeReleaseParser) }
            for ((variant, list) in keys) {
                if (list.toSet().size > 1) failures += "[$source] $variant split: ${list.toSet()}"
            }
            val perVariant = keys.mapValues { it.value.first() }
            val merged = perVariant.entries.groupBy({ it.value }) { it.key }.filterValues { it.size > 1 }
            for ((key, variants) in merged) failures += "[$source] $variants merged into $key"
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
