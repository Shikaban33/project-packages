package io.github.shikaban33.releasepicker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Watch's pick: the video format the parser reads (10-bit, Dolby Vision, HDR layer, MPEG-2), the device's
 * decoders ([capsFrom], [decodableOn]), [infoHashOf], and the tier rules of [pickWatchRelease] /
 * [pickWatchCandidates]. Sizes are left unknown (0) so the size check never interferes.
 */
class WatchPickTest {
    private fun p(name: String) = ReleaseInfo.parse(name)

    // ── Parsing: video format ───────────────────────────────────────────────

    @Test
    fun tenBitSpellings() {
        for (name in listOf(
            "Movie 2020 1080p BluRay x265 10bit",
            "Movie 2020 1080p BluRay x265 10-bit",
            "Movie.2020.1080p.BluRay.Hi10P.x264",
            "Movie 2020 2160p WEB-DL HEVC Main10",
        )) assertTrue(name, p(name).tenBit)
        assertFalse(p("Movie 2020 1080p BluRay x265").tenBit)
        assertFalse("a 10 in the title is not a bit depth", p("Movie 10 2020 1080p BluRay x264").tenBit)
    }

    @Test
    fun dolbyVisionWithAndWithoutAnHdrLayer() {
        val both = p("Movie 2020 2160p WEB-DL DV HDR10 HEVC")
        assertEquals(DolbyVision.WITH_FALLBACK, both.dolbyVision)
        assertTrue(both.hdr10)

        val only = p("Movie 2020 2160p WEB-DL DV HEVC")
        assertEquals(DolbyVision.ONLY, only.dolbyVision)
        assertFalse(only.hdr10)

        val plus = p("Movie.2020.2160p.WEB-DL.DoVi.HDR10+.H.265")
        assertEquals(DolbyVision.WITH_FALLBACK, plus.dolbyVision)
        assertTrue(plus.hdr10)

        assertEquals(DolbyVision.ONLY, p("Movie 2020 2160p Dolby Vision x265").dolbyVision)
    }

    @Test
    fun ripNamesAreNotDolbyVisionOrHdr() {
        val dvd = p("Movie 2005 DVDRip XviD")
        assertEquals(DolbyVision.NONE, dvd.dolbyVision)
        assertFalse(dvd.hdr10)

        val hdrip = p("Movie 2020 HDRip x264")
        assertFalse(hdrip.hdr10)
        assertEquals("", hdrip.hdr)
        assertEquals(DolbyVision.NONE, hdrip.dolbyVision)

        assertTrue(p("Movie 2020 2160p UHD BluRay HDR x265").hdr10)
        assertEquals(DolbyVision.NONE, p("Movie 2020 2160p UHD BluRay HDR x265").dolbyVision)
    }

    @Test
    fun mpeg2Codec() {
        assertEquals("MPEG2", p("Movie 1999 DVD9 MPEG-2 AC3").codec)
        assertEquals("MPEG2", p("Movie 1999 DVD MPEG2").codec)
    }

    // ── capsFrom ────────────────────────────────────────────────────────────

    private val none = DeviceCaps(
        hevc = false, hevc10bit = false, av1 = false, vp9 = false,
        dolbyVision = false, hdr10 = false, h264_10bit = false,
    )

    private fun dec(name: String, hardware: Boolean, vararg profiles: Pair<String, Set<Int>>) =
        DecoderEntry(name, hardware, mapOf(*profiles))

    @Test
    fun softwareDecodersAreIgnored() {
        val caps = capsFrom(
            listOf(
                dec("c2.android.hevc.decoder", false, MIME_HEVC to setOf(0x1, 0x2, 0x1000)),
                dec("c2.android.av1.decoder", false, MIME_AV1 to setOf(0x1, 0x1000)),
                dec("c2.android.vp9.decoder", false, MIME_VP9 to setOf(0x1)),
                dec("OMX.google.h264.decoder", false, MIME_AVC to setOf(0x10)),
            ),
        )
        assertEquals(none, caps)
        assertEquals(none, capsFrom(emptyList()))
    }

    @Test
    fun hardwareProfilesBecomeCaps() {
        // HEVC Main only: plays 8-bit HEVC, nothing else
        val main = capsFrom(listOf(dec("c2.qti.hevc.decoder", true, MIME_HEVC to setOf(0x1))))
        assertEquals(none.copy(hevc = true), main)

        // Main10 → 10-bit, but not HDR10
        val main10 = capsFrom(listOf(dec("c2.qti.hevc.decoder", true, MIME_HEVC to setOf(0x1, 0x2))))
        assertEquals(none.copy(hevc = true, hevc10bit = true), main10)

        // the HDR10 profile → hdr10 (and 10-bit)
        val hdr = capsFrom(listOf(dec("c2.qti.hevc.decoder", true, MIME_HEVC to setOf(0x1, 0x1000))))
        assertEquals(none.copy(hevc = true, hevc10bit = true, hdr10 = true), hdr)

        // a Dolby Vision MIME type → dolbyVision, whatever its profiles
        val dv = capsFrom(listOf(dec("c2.qti.dv.decoder", true, MIME_DOLBY_VISION to emptySet())))
        assertEquals(none.copy(dolbyVision = true), dv)

        // AVC High 10 → h264_10bit; plain High (0x8) doesn't
        assertTrue(capsFrom(listOf(dec("c2.x.avc.decoder", true, MIME_AVC to setOf(0x8, 0x10)))).h264_10bit)
        assertFalse(capsFrom(listOf(dec("c2.x.avc.decoder", true, MIME_AVC to setOf(0x1, 0x8)))).h264_10bit)

        val av1Vp9 = capsFrom(listOf(dec("c2.x.av1", true, MIME_AV1 to setOf(0x1)), dec("c2.x.vp9", true, MIME_VP9 to setOf(0x1))))
        assertEquals(none.copy(av1 = true, vp9 = true), av1Vp9)
        assertTrue("an AV1 HDR10 profile counts as hdr10", capsFrom(listOf(dec("c2.x.av1", true, MIME_AV1 to setOf(0x1000)))).hdr10)
    }

    @Test
    fun softwareCodecNamePrefixes() {
        for (name in listOf("OMX.google.hevc.decoder", "c2.android.av1.decoder", "OMX.ffmpeg.h264.decoder", "c2.ffmpeg.vp9.decoder")) {
            assertTrue(name, isSoftwareCodecName(name))
            assertTrue("case doesn't matter: $name", isSoftwareCodecName(name.uppercase()))
        }
        for (name in listOf("c2.qti.hevc.decoder", "OMX.Exynos.avc.dec", "c2.mtk.av1.decoder", "", "google.c2.android.x")) {
            assertFalse(name, isSoftwareCodecName(name))
        }
    }

    // ── infoHashOf ──────────────────────────────────────────────────────────

    @Test
    fun infoHashFromAMagnet() {
        val hex = "0123456789ABCDEF0123456789abcdef01234567"
        assertEquals(hex.lowercase(), infoHashOf("magnet:?xt=urn:btih:$hex&dn=Some+Name"))
        assertEquals(hex.lowercase(), infoHashOf("magnet:?dn=x&xt=URN:BTIH:$hex"))
        // base32 (32 characters) of the bytes 00 01 02 … 13
        val base32 = "AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQT"
        val expected = "000102030405060708090a0b0c0d0e0f10111213"
        assertEquals(expected, infoHashOf("magnet:?xt=urn:btih:$base32&tr=udp://x"))
        assertEquals(expected, infoHashOf("magnet:?xt=urn:btih:${base32.lowercase()}"))
        assertEquals("f".repeat(40), infoHashOf("magnet:?xt=urn:btih:" + "7".repeat(32)))
    }

    @Test
    fun malformedMagnetsHaveNoInfoHash() {
        assertNull(infoHashOf(""))
        assertNull(infoHashOf("magnet:?dn=no+hash"))
        assertNull(infoHashOf("magnet:?xt=urn:btih:abc123"))
        assertNull("40 characters that aren't hex", infoHashOf("magnet:?xt=urn:btih:" + "g".repeat(40)))
        assertNull("32 characters that aren't base32", infoHashOf("magnet:?xt=urn:btih:" + "1".repeat(32)))
        assertNull("41 hex characters", infoHashOf("magnet:?xt=urn:btih:" + "a".repeat(41)))
        assertNull("a v2 hash only", infoHashOf("magnet:?xt=urn:btmh:1220" + "a".repeat(64)))
    }

    // ── decodableOn ─────────────────────────────────────────────────────────

    @Test
    fun whatADeviceCanPlay() {
        val hevc8 = none.copy(hevc = true)
        assertFalse(decodableOn(p("Movie 2020 1080p BluRay x265 10bit"), hevc8))
        assertTrue("720p goes in software", decodableOn(p("Movie 2020 720p BluRay x265 10bit"), hevc8))
        assertTrue(decodableOn(p("Movie 2020 1080p BluRay x265 10bit"), hevc8.copy(hevc10bit = true)))
        assertTrue(decodableOn(p("Movie 2020 1080p BluRay x265"), hevc8))
        assertFalse(decodableOn(p("Movie 2020 1080p BluRay x265"), none))
        assertFalse("HDR needs the 10-bit decoder", decodableOn(p("Movie 2020 2160p WEB-DL HDR x265"), hevc8))

        // Dolby Vision alone needs a DV decoder at any resolution; with an HDR layer it doesn't
        val noDv = DeviceCaps.ANY.copy(dolbyVision = false)
        assertFalse(decodableOn(p("Movie 2020 720p WEB-DL DV HEVC"), noDv))
        assertTrue(decodableOn(p("Movie 2020 720p WEB-DL DV HEVC"), DeviceCaps.ANY))
        assertTrue(decodableOn(p("Movie 2020 2160p WEB-DL DV HDR10 HEVC"), noDv))

        assertFalse(decodableOn(p("Movie 2020 2160p WEB-DL AV1"), DeviceCaps.ANY.copy(av1 = false)))
        assertTrue(decodableOn(p("Movie 2020 2160p WEB-DL AV1"), DeviceCaps.ANY))
        assertFalse(decodableOn(p("Movie 2020 1080p WEB-DL VP9"), none))
        assertFalse(decodableOn(p("Movie 2020 1080p BluRay Hi10P x264"), DeviceCaps.ANY.copy(h264_10bit = false)))
        assertTrue(decodableOn(p("Movie 2020 1080p BluRay x264"), none))

        assertTrue("an unknown codec is allowed", decodableOn(p("Movie 2020 1080p BluRay"), none))
        assertTrue(decodableOn(p("Movie 2020 2160p"), none))
        assertTrue(decodableOn(p("Movie 2005 DVDRip XviD"), none))
    }

    // ── pickWatchRelease: tiers ─────────────────────────────────────────────

    private val fhd = "Movie 2020 1080p WEB-DL x264"
    private val hd = "Movie 2020 720p WEB-DL x264"
    private val uhd = "Movie 2020 2160p WEB-DL x264"
    private val sd = "Movie 2020 480p WEB-DL x264"
    private val unknown = "Movie 2020 WEB-DL x264"

    private var counter = 0

    private fun c(
        name: String,
        seeders: Int,
        leechers: Int = 0,
        trusted: Boolean = false,
        id: String = "id${++counter}",
        key: String = id,
        magnet: String = "",
        fileName: String = "",
    ) = ReleaseCandidate(id, name, key, magnet, seeders = seeders, leechers = leechers, trusted = trusted, fileName = fileName)

    private fun pick(vararg list: ReleaseCandidate<String>) = pickWatchRelease(list.toList())?.item
    private fun ids(list: List<ReleaseCandidate<String>>) = list.map { it.item }

    @Test
    fun theNamesUsedHereParseAsExpected() {
        assertEquals(Resolution.FHD, p(fhd).resolution)
        assertEquals(Resolution.HD, p(hd).resolution)
        assertEquals(Resolution.UHD, p(uhd).resolution)
        assertEquals(Resolution.SD, p(sd).resolution)
        assertEquals(Resolution.UNKNOWN, p(unknown).resolution)
    }

    @Test
    fun preferredResolutionWinsOverBetterSeededOthers() {
        assertEquals("a", pick(c(hd, 500, id = "b"), c(uhd, 900, id = "c"), c(fhd, 20, id = "a")))
        assertEquals("10 seeders is not weak", "a", pick(c(hd, 500, id = "b"), c(fhd, 10, id = "a")))
        assertNull(pickWatchRelease(emptyList<ReleaseCandidate<String>>()))
    }

    @Test
    fun weak1080pLosesTo720pWithThreeTimesItsSeeders() {
        assertEquals("b", pick(c(fhd, 9, id = "a"), c(hd, 27, id = "b")))
        assertEquals("2.9× is not enough", "a", pick(c(fhd, 9, id = "a"), c(hd, 26, id = "b")))
        assertEquals("b", pick(c(fhd, 5, id = "a"), c(hd, 15, id = "b")))
        assertEquals("a", pick(c(fhd, 5, id = "a"), c(hd, 14, id = "b")))
    }

    @Test
    fun step720pComesBefore4k() {
        assertEquals("no 1080p: 720p before 4K", "b", pick(c(uhd, 500, id = "c"), c(hd, 10, id = "b")))
        // weak 1080p: 720p qualifies first, even when 4K has more
        assertEquals("b", pick(c(fhd, 3, id = "a"), c(uhd, 100, id = "c"), c(hd, 9, id = "b")))
        // 720p doesn't qualify, 4K does
        assertEquals("c", pick(c(fhd, 3, id = "a"), c(uhd, 100, id = "c"), c(hd, 5, id = "b")))
    }

    @Test
    fun belowOneStepDownOnlyWhenNothingElse() {
        assertEquals("b", pick(c(sd, 1000, id = "d"), c(hd, 5, id = "b")))
        assertEquals("SD never beats a weak 1080p", "a", pick(c(sd, 1000, id = "d"), c(fhd, 2, id = "a")))
        assertEquals("4K before SD", "c", pick(c(sd, 1000, id = "d"), c(uhd, 5, id = "c")))
        assertEquals("d", pick(c(sd, 7, id = "d")))
        assertEquals("a known resolution before an unknown one", "d", pick(c(unknown, 1000, id = "u"), c(sd, 7, id = "d")))
        assertEquals("u", pick(c(unknown, 3, id = "u")))
    }

    @Test
    fun trustedCloseEnoughWins() {
        assertEquals("70 %", "t", pick(c(fhd, 100, id = "a"), c(fhd, 70, trusted = true, id = "t")))
        assertEquals("under 70 %", "a", pick(c(fhd, 100, id = "a"), c(fhd, 69, trusted = true, id = "t")))
        assertEquals("5 seeders at least", "t", pick(c(fhd, 6, id = "a"), c(fhd, 5, trusted = true, id = "t")))
        assertEquals("4 seeders is too few to trust", "a", pick(c(fhd, 5, id = "a"), c(fhd, 4, trusted = true, id = "t")))
        // among the close trusted ones, the most seeded
        assertEquals("t2", pick(c(fhd, 100, id = "a"), c(fhd, 75, trusted = true, id = "t1"), c(fhd, 90, trusted = true, id = "t2")))
    }

    @Test
    fun leechersThenRankedOrderBreakTies() {
        assertEquals("b", pick(c(fhd, 50, leechers = 3, id = "a"), c(fhd, 50, leechers = 9, id = "b")))
        assertEquals("the earlier in ranked", "a", pick(c(fhd, 50, leechers = 3, id = "a"), c(fhd, 50, leechers = 3, id = "b")))
    }

    @Test
    fun zeroSeedersCountOnlyWhenNothingIsSeeded() {
        assertEquals("b", pick(c(fhd, 0, id = "a"), c(hd, 1, id = "b")))
        assertEquals("all at 0: the preferred resolution stays", "a", pick(c(hd, 0, id = "b"), c(fhd, 0, id = "a")))
    }

    @Test
    fun singleEpisodeCountsDoubleWhenAnEpisodeIsAsked() {
        val pack = c("Show S01 1080p WEB-DL x264", 100, id = "pack")
        val single = c("Show S01E03 1080p WEB-DL x264", 60, id = "single")
        assertEquals("single", pickWatchRelease(listOf(pack, single), season = 1, episode = 3)?.item)
        assertEquals("pack", pickWatchRelease(listOf(pack, single.copy(seeders = 49)), season = 1, episode = 3)?.item)
    }

    // ── pickWatchCandidates ─────────────────────────────────────────────────

    @Test
    fun firstCandidateIsThePick() {
        val lists = listOf(
            listOf(c(hd, 500), c(uhd, 900), c(fhd, 20)),
            listOf(c(fhd, 9), c(hd, 27), c(sd, 4)),
            listOf(c(fhd, 100), c(fhd, 70, trusted = true), c(unknown, 5)),
            listOf(c(sd, 1)),
        )
        for (list in lists) {
            assertEquals(pickWatchRelease(list), pickWatchCandidates(list).first())
            assertEquals(pickWatchRelease(list), pickWatchCandidates(list, max = 1).single())
        }
        assertTrue(pickWatchCandidates(emptyList<ReleaseCandidate<String>>()).isEmpty())
    }

    @Test
    fun orderAcrossTiers() {
        val list = listOf(
            c(unknown, 400, id = "u"), c(sd, 300, id = "d"), c(uhd, 200, id = "c"),
            c(hd, 100, id = "b"), c(fhd, 30, id = "a2"), c(fhd, 50, id = "a1"),
        )
        assertEquals(listOf("a1", "a2", "b", "c", "d", "u"), ids(pickWatchCandidates(list, max = 10)))
        // a weak 1080p: 720p first, then the tiers in their usual order
        val weak = listOf(c(uhd, 200, id = "c"), c(fhd, 3, id = "a"), c(hd, 100, id = "b"), c(sd, 300, id = "d"))
        assertEquals(listOf("b", "a", "c", "d"), ids(pickWatchCandidates(weak, max = 10)))
    }

    @Test
    fun maxIsRespected() {
        val list = (1..8).map { c(fhd, 100 - it, id = "r$it") }
        assertEquals(listOf("r1", "r2", "r3"), ids(pickWatchCandidates(list)))
        assertEquals(5, pickWatchCandidates(list, max = 5).size)
        assertEquals(8, pickWatchCandidates(list, max = 50).size)
        assertTrue(pickWatchCandidates(list, max = 0).isEmpty())
    }

    @Test
    fun theSameTorrentIsListedOnce() {
        val list = listOf(c(fhd, 90, id = "a", key = "k1"), c(fhd, 80, id = "a-again", key = "k1"), c(fhd, 70, id = "b", key = "k2"))
        assertEquals(listOf("a", "b"), ids(pickWatchCandidates(list, max = 10)))
    }

    @Test
    fun skippedReleasesAreLeftOutUnlessNothingElseIsLeft() {
        val a = c(fhd, 90, id = "a", key = "ka")
        val b = c(fhd, 80, id = "b", key = "kb")
        assertEquals(listOf("b"), ids(pickWatchCandidates(listOf(a, b), skip = setOf("ka"))))
        assertEquals("skip entries are trimmed and lower-cased", listOf("b"), ids(pickWatchCandidates(listOf(a, b), skip = setOf(" ka "))))
        assertEquals("the only one is still offered", listOf("a"), ids(pickWatchCandidates(listOf(a), skip = setOf("ka"))))
        assertEquals(listOf("a", "b"), ids(pickWatchCandidates(listOf(a, b), skip = setOf("ka", "kb"))))
        assertEquals("b", pickWatchRelease(listOf(a, b), skip = setOf("ka"))?.item)

        // by the magnet's info hash (base32 in the magnet, hex in the skip set)
        val m = c(fhd, 90, id = "m", magnet = "magnet:?xt=urn:btih:AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQT")
        assertEquals(listOf("b"), ids(pickWatchCandidates(listOf(m, b), skip = setOf("000102030405060708090a0b0c0d0e0f10111213"))))
    }

    @Test
    fun whatTheDeviceCantDecodeIsLeftOutUnlessNothingElseIsLeft() {
        val caps = DeviceCaps.ANY.copy(hevc10bit = false)
        val deep = c("Movie 2020 1080p BluRay x265 10bit", 500, id = "deep")
        val plain = c(fhd, 20, id = "plain")
        assertEquals(listOf("plain"), ids(pickWatchCandidates(listOf(deep, plain), caps = caps)))
        assertEquals(listOf("deep", "plain"), ids(pickWatchCandidates(listOf(deep, plain))))
        assertEquals("only undecodable ones: still offered", listOf("deep"), ids(pickWatchCandidates(listOf(deep), caps = caps)))
        // undecodable and not skipped comes back before a skipped one does
        assertEquals(listOf("deep"), ids(pickWatchCandidates(listOf(deep, plain.copy(key = "kp")), caps = caps, skip = setOf("kp"))))
        // the codec named only by the file inside the torrent counts too
        val byFile = c("Movie 2020 1080p", 500, id = "file", fileName = "Movie.2020.1080p.x265.10bit.mkv")
        assertEquals(listOf("plain"), ids(pickWatchCandidates(listOf(byFile, plain), caps = caps)))
    }

    @Test
    fun withNoSafeCandidateTheRankedOrderStands() {
        val cam1 = c("Movie 2020 720p CAMRip", 5, id = "cam1")
        val cam2 = c("Movie 2020 1080p CAMRip", 900, id = "cam2")
        assertTrue(p(cam1.name).isCam && p(cam2.name).isCam)
        assertEquals(listOf("cam1", "cam2"), ids(pickWatchCandidates(listOf(cam1, cam2))))
        assertEquals("cam1", pickWatchRelease(listOf(cam1, cam2))?.item)
        assertEquals(listOf("cam2"), ids(pickWatchCandidates(listOf(cam1, cam2), skip = setOf(cam1.key))))
        // one safe release beats any number of unsafe ones
        val safe = c(sd, 1, id = "safe")
        assertEquals(listOf("safe"), ids(pickWatchCandidates(listOf(cam1, cam2, safe))))
        // with CAM allowed they are candidates like any other
        assertEquals("cam2", pickWatchRelease(listOf(cam1, cam2), PickPrefs(hideCam = false))?.item)
    }
}
