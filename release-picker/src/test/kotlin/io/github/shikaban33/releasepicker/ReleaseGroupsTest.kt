package io.github.shikaban33.releasepicker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [groupReleases] / [mergeVariants]: the order the user sees (seeders, then leechers, then input order; groups
 * by their best card, not the sum; the no-group bucket always last), nothing dropped, the same torrent once,
 * and group aliases. The naming rules themselves are in anime.tsv (AnimeNamesTableTest).
 */
class ReleaseGroupsTest {
    private data class Item(val name: String, val seeders: Int, val leechers: Int = 0, val hash: String = name)

    private fun grouped(items: List<Item>, aliases: Map<String, String> = emptyMap()) =
        groupReleases(items, { it.name }, { it.seeders }, { it.leechers }, { it.hash }, AnimeReleaseParser, aliases)

    private val sp21x1080 = Item("[SubsPlease] Dandadan - 21 (1080p) [5A757FA8].mkv", 290, 3)
    private val sp21x720 = Item("[SubsPlease] Dandadan - 21 (720p) [FAF7CD93].mkv", 300, 3)
    private val sp21x480 = Item("[SubsPlease] Dandadan - 21 (480p) [677D8079].mkv", 200)
    private val sp22 = Item("[SubsPlease] Dandadan - 22 (1080p) [8242DEEF].mkv", 300, 9)
    private val thCr =
        Item("[ToonsHub] Solo Leveling S02E13 1080p CR WEB-DL AAC2.0 H.264 (Ore dake Level Up na Ken, Multi-Subs)", 50)
    private val thAmzn = Item(
        "[ToonsHub] Solo Leveling S02E13 1080p AMZN WEB-DL DDP2.0 H.264 (Ore dake Level Up na Ken, Dual-Audio, Multi-Subs)",
        400,
    )
    private val noGroup = Item("One Piece - 1156 [English Dub][1080p]", 1000)

    @Test
    fun groupsByBestCardThenCardsThenVariantsNoGroupLast() {
        val groups = grouped(listOf(sp21x1080, noGroup, thCr, sp21x480, sp22, thAmzn, sp21x720))
        // ToonsHub's best card (400) beats SubsPlease's (300) though SubsPlease has more seeders in all
        assertEquals(
            listOf(ReleaseGroup("ToonsHub", "toonshub"), ReleaseGroup("SubsPlease", "subsplease"), null),
            groups.map { it.group },
        )
        val toonsHub = groups[0].variants.single()
        assertEquals(listOf(thAmzn, thCr), toonsHub.members)
        assertEquals(listOf("1080p · AMZN · AVC · DUAL", "1080p · CR · AVC"), toonsHub.labels)
        val subsPlease = groups[1]
        assertEquals(4, subsPlease.size)
        // ep 22 and ep 21's 720p both have 300 seeders: more leechers first
        assertEquals(listOf(listOf(sp22), listOf(sp21x720, sp21x1080, sp21x480)), subsPlease.variants.map { it.members })
        assertEquals(listOf("720p", "1080p", "480p"), subsPlease.variants[1].labels)
        assertEquals(sp22, subsPlease.best)
        assertNull(groups[2].group)
        assertEquals(listOf(noGroup), groups[2].variants.single().members)
    }

    @Test
    fun nothingDroppedSameTorrentOnceNoGroupNeverMerged() {
        val again = sp21x720.copy(seeders = 5) // the same torrent (hash) listed twice by the provider
        val noGroupTwin = noGroup.copy(hash = "other", seeders = 3)
        val negative = Item("[SubsPlease] Dandadan - 23 (1080p) [C4B0E4C5].mkv", -4, 2)
        val zero = Item("[SubsPlease] Dandadan - 24 (1080p) [AD3DEA4E].mkv", 0, 1)
        val items = listOf(sp21x1080, sp21x720, again, noGroup, noGroupTwin, zero, negative)
        val groups = grouped(items)
        val listed = groups.flatMap { g -> g.variants.flatMap { it.members } }
        assertEquals(items - again, listed.sortedBy { items.indexOf(it) })
        // a negative count is 0: then leechers decide
        assertEquals(listOf(sp21x720, negative, zero), groups[0].variants.map { it.best })
        // names with no group are never merged, not even with the same name
        assertEquals(listOf(listOf(noGroup), listOf(noGroupTwin)), groups.last().variants.map { it.members })
        val flat = mergeVariants(items, { it.name }, { it.seeders }, { it.leechers }, { it.hash }, AnimeReleaseParser)
        assertEquals(listOf(noGroup, sp21x720, noGroupTwin, negative, zero), flat.map { it.best })
    }

    @Test
    fun aliasesMergeGroupsAndCandidatesWork() {
        val ember = "[EMBER] Dandadan S02E10 [1080p] [Dual Audio HEVC WEBRip DDP] (Dan Da Dan Season 2)"
        val encodes = "[EmberEncodes] Dandadan S02E10 [720p] [Dual Audio HEVC WEBRip DDP] (Dan Da Dan Season 2)"
        val candidates = listOf(
            ReleaseCandidate(item = 1, name = encodes, key = "a", seeders = 80),
            ReleaseCandidate(item = 2, name = ember, key = "b", seeders = 20),
            ReleaseCandidate(item = 3, name = ember, key = "b", seeders = 20),
        )
        assertEquals(2, groupReleases(candidates, AnimeReleaseParser).size)
        val merged = groupReleases(candidates, AnimeReleaseParser, aliases = mapOf("emberencodes" to "ember"))
        assertEquals(ReleaseGroup("EmberEncodes", "ember"), merged.single().group)
        assertEquals(listOf(1, 2), merged.single().variants.single().members.map { it.item })
        val flat = mergeVariants(candidates, AnimeReleaseParser, mapOf("emberencodes" to "ember"))
        assertEquals(listOf(listOf(1, 2)), flat.map { v -> v.members.map { it.item } })
    }

    /** Broken or hostile names (provider data): no exception, no group, and each still listed as its own card. */
    @Test
    fun brokenNamesAreListedNotThrown() {
        val names = listOf(
            "", " ", "[", "[]", "()", "-", "【】", "[1080p]", "(".repeat(600), "x " + "((a)".repeat(140),
            "x " + "(a) ".repeat(150), "x-".repeat(300), "x " + "[a]".repeat(190) + " - " + "1-".repeat(100),
        )
        for (n in names) {
            assertNull(n.take(20), releaseGroup(n))
            releaseTitle(n)
            variantLabel(n)
        }
        val items = names.mapIndexed { i, n -> Item(n, i, hash = "h$i") }
        val groups = grouped(items)
        assertNull(groups.single().group)
        assertEquals(items.reversed(), groups.single().variants.map { it.members.single() })
    }
}
