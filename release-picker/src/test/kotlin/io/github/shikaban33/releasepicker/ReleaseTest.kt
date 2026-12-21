package io.github.shikaban33.releasepicker

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/** Release-name parsing and Russian audio detection (ReleaseInfo.kt), file episodes (EpisodeFiles.kt). */
class ReleaseTest {
    private lateinit var savedLocale: Locale

    @Before
    fun pinLocale() {
        savedLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(savedLocale)
    }

    private fun p(name: String) = ReleaseInfo.parse(name)

    // ── International scene names ────────────────────────────────────────────

    @Test
    fun sceneEpisodeWithEverything() {
        val r = p("Severance.S01E01.PROPER.MULTI.2160p.DV.HDR10P.WEBRip.DDP5.1.Atmos.x265-ESPER")
        assertEquals(Resolution.UHD, r.resolution)
        assertEquals("WEBRip", r.source)
        assertEquals("x265", r.codec)
        assertEquals("DV", r.hdr)
        assertEquals("Atmos", r.audio)
        assertEquals(1, r.season)
        assertEquals(listOf(1), r.episodes)
        assertEquals(listOf(1), r.seasons)
        assertFalse(r.isPack)
        assertNull(r.year)
        assertFalse(r.isCam)
        assertFalse(r.russianAudio)
        assertEquals(Voiceover.UNKNOWN, r.voiceover)
    }

    @Test
    fun sceneSeasonPack() {
        val r = p("Severance S01 1080p ATVP WEB-DL DDP5.1 H.264-NTb")
        assertEquals(Resolution.FHD, r.resolution)
        assertEquals("WEB-DL", r.source)
        assertEquals("x264", r.codec)
        assertEquals("DDP5.1", r.audio)
        assertEquals(1, r.season)
        assertEquals(emptyList<Int>(), r.episodes)
        assertTrue(r.isPack)
        assertFalse(r.russianAudio)
    }

    @Test
    fun doubleEpisode() {
        val r = p("The.Office.US.S02E03E04.720p.HDTV.x264")
        assertEquals(Resolution.HD, r.resolution)
        assertEquals("HDTV", r.source)
        assertEquals("x264", r.codec)
        assertEquals(2, r.season)
        assertEquals(listOf(3, 4), r.episodes)
        assertTrue(r.contains(2, 4))
        assertFalse(r.contains(2, 5))
        assertFalse(r.russianAudio) // "US" is not "RUS"
    }

    @Test
    fun episodeRanges() {
        assertEquals(listOf(2, 3, 4, 5), p("Show.S01E02-E05.1080p").episodes)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9), p("Show S01E01-09 1080p").episodes)
        val short = p("Show S1E2 720p")
        assertEquals(1, short.season)
        assertEquals(listOf(2), short.episodes)
        assertEquals(listOf(5), p("Show.S03.E05.720p").episodes)
    }

    @Test
    fun multiSeasonCompletePack() {
        val r = p("Game of Thrones Season 1-8 Complete 1080p BluRay")
        assertEquals(Resolution.FHD, r.resolution)
        assertEquals("BluRay", r.source)
        assertEquals((1..8).toList(), r.seasons)
        assertNull(r.season)
        assertTrue(r.episodes.isEmpty())
        assertTrue(r.isPack)
        assertTrue(r.contains(3, 5))
        assertFalse(r.contains(9, 1))
        assertNull(r.year)
    }

    @Test
    fun xNotation() {
        val r = p("Breaking.Bad.1x05.HDTV")
        assertEquals(1, r.season)
        assertEquals(listOf(5), r.episodes)
        assertEquals("HDTV", r.source)
        assertEquals(Resolution.UNKNOWN, r.resolution)
        assertFalse(r.isPack)
    }

    @Test
    fun seasonWordsAndRanges() {
        assertEquals(listOf(2), p("Show.Season.2.720p").seasons)
        assertEquals(listOf(1, 2, 3), p("Show S01-S03 1080p").seasons)
        assertEquals(listOf(4), p("Сериал / Show (Сезон 4) 2021").seasons)
        assertEquals(listOf(1), p("Сериал / Show (1 сезон) 2021").seasons)
        assertEquals(listOf(1, 2, 3), p("Сериал / Show 1-3 сезоны (2018-2021)").seasons)
        val ru = p("Сериал / Show (Сезон 1, Серии 1-5 из 10) 2020")
        assertEquals(listOf(1), ru.seasons)
        assertEquals(listOf(1, 2, 3, 4, 5), ru.episodes)
        assertTrue(ru.isPack)
        assertEquals(listOf(7), p("Сериал / Show (2 сезон 7 серия) 2020").episodes)
    }

    @Test
    fun completeWithoutSeasonIsAPackThatMayHoldAnything() {
        val r = p("Show.Complete.Series.1080p.BluRay.x265")
        assertTrue(r.isPack)
        assertTrue(r.seasons.isEmpty())
        assertTrue(r.contains(3, 4))
    }

    @Test
    fun movieRemux() {
        val r = p("The Matrix 1999 2160p UHD BluRay REMUX HDR HEVC Atmos-FGT")
        assertEquals(Resolution.UHD, r.resolution)
        assertEquals("Remux", r.source)
        assertEquals("HDR", r.hdr)
        assertEquals("x265", r.codec)
        assertEquals("Atmos", r.audio)
        assertEquals(1999, r.year)
        assertFalse(r.isPack)
        assertTrue(r.seasons.isEmpty())
        assertTrue(r.contains(1, 1)) // a movie can't be ruled out by seasons
    }

    @Test
    fun camSources() {
        val cam = p("Dune.Part.Two.2024.1080p.CAMRip")
        assertTrue(cam.isCam)
        assertEquals("CAM", cam.source)
        assertEquals(2024, cam.year)
        assertFalse(cam.russianAudio)
        assertTrue(p("Movie.2024.HDTS.x264").isCam)
        assertTrue(p("Movie 2024 TeleSync").isCam)
        assertTrue(p("Movie.2024.TC.XviD").isCam)
        assertTrue(p("Movie.2024.DVDScr.XviD").isCam)
        assertTrue(p("Movie 2024 Screener").isCam)
        val sound = p("Фильм / Movie (2024) WEB-DL 1080p | Звук с TS")
        assertTrue(sound.isCam)
        assertEquals("WEB-DL", sound.source)
        assertFalse(p("Movie.2024.1080p.WEB-DL.DTS").isCam) // DTS is not TS
        assertFalse(p("Some.Show.S01E01.1080p.WEB-DL").isCam)
    }

    @Test
    fun sdFallbackOnlyWithoutResolution() {
        assertEquals(Resolution.SD, p("Movie (2001) BDRip").resolution)
        assertEquals(Resolution.FHD, p("Movie (2001) BDRip 1080p").resolution)
        assertEquals(Resolution.SD, p("Movie (2001) DVDRip").resolution)
        assertEquals(Resolution.SD, p("Movie.2001.480p.WEB-DL").resolution)
        assertEquals(Resolution.FHD, p("Movie.2001.1920x800.BluRay").resolution)
        assertEquals(Resolution.UHD, p("Movie 2001 4K").resolution)
    }

    @Test
    fun years() {
        assertEquals(2017, p("Blade.Runner.2049.2017.1080p.BluRay").year)
        assertEquals(2017, p("Бегущий по лезвию 2049 / Blade Runner 2049 (2017) BDRip").year)
        assertNull(p("Movie.1080p.WEB-DL").year)
    }

    // ── Russian tracker names ────────────────────────────────────────────────

    @Test
    fun rutrackerMovieWithAudioCodes() {
        val r = p("Побег из Шоушенка / The Shawshank Redemption (1994) BDRip 1080p | D, P, A")
        assertEquals(Resolution.FHD, r.resolution)
        assertEquals("BDRip", r.source)
        assertEquals(1994, r.year)
        assertTrue(r.russianAudio)
        assertEquals(Voiceover.DUB, r.voiceover)
        assertFalse(r.isPack)
        assertTrue(r.seasons.isEmpty())
    }

    @Test
    fun russianSeasonPackByStudio() {
        val r = p("Разделение / Severance [S01] (2022) WEB-DL 1080p | LostFilm")
        assertEquals(1, r.season)
        assertTrue(r.isPack)
        assertEquals(2022, r.year)
        assertEquals("WEB-DL", r.source)
        assertTrue(r.russianAudio)
        assertEquals(Voiceover.MVO, r.voiceover)
    }

    @Test
    fun russianEpisodeRangeOfTotal() {
        val r = p("Разделение / Severance [01x01-09 из 09] (2022) WEB-DLRip | NewStudio")
        assertEquals(1, r.season)
        assertEquals((1..9).toList(), r.episodes)
        assertTrue(r.isPack)
        assertEquals(Resolution.SD, r.resolution)
        assertEquals("WEB-DLRip", r.source)
        assertEquals(2022, r.year)
        assertEquals(Voiceover.MVO, r.voiceover)
        assertTrue(r.contains(1, 9))
        assertFalse(r.contains(1, 10))
        assertFalse(r.contains(2, 1))
    }

    @Test
    fun latinNameWithRusTag() {
        val r = p("Severance.S02.1080p.ATVP.WEB-DL.Rus.Eng.HDRezka.Studio")
        assertEquals(2, r.season)
        assertTrue(r.isPack)
        assertTrue(r.russianAudio)
        assertEquals(Voiceover.MVO, r.voiceover)
    }

    @Test
    fun dubbedUhd() {
        val r = p("Дюна: Часть вторая / Dune: Part Two (2024) WEB-DL 2160p HDR | Дубляж")
        assertEquals(Resolution.UHD, r.resolution)
        assertEquals("HDR", r.hdr)
        assertEquals(2024, r.year)
        assertEquals(Voiceover.DUB, r.voiceover)
        assertTrue(r.russianAudio)
    }

    @Test
    fun cyrillicAloneIsRussianWithUnknownVoice() {
        val r = p("Оппенгеймер (2023) TS")
        assertTrue(r.isCam)
        assertEquals("TS", r.source)
        assertEquals(2023, r.year)
        assertTrue(r.russianAudio)
        assertEquals(Voiceover.UNKNOWN, r.voiceover)
    }

    @Test
    fun multiSeasonRussian() {
        val r = p("Сериал / Show [S01-03] (2019-2023) WEB-DL 720p | MVO (Jaskier)")
        assertEquals(listOf(1, 2, 3), r.seasons)
        assertNull(r.season)
        assertTrue(r.isPack)
        assertEquals(Resolution.HD, r.resolution)
        assertEquals(2019, r.year)
        assertEquals(Voiceover.MVO, r.voiceover)
    }

    @Test
    fun authorAndTwoVoice() {
        val avo = p("Movie (2020) DVDRip | AVO (Гаврилов)")
        assertEquals(Voiceover.AVO, avo.voiceover)
        assertEquals(Resolution.SD, avo.resolution)
        assertEquals(2020, avo.year)
        val dvo = p("Movie 2020 1080p WEB-DL DVO Кубик в Кубе")
        assertEquals(Voiceover.DVO, dvo.voiceover)
        assertEquals(Resolution.FHD, dvo.resolution)
        assertEquals(Voiceover.DVO, p("Show.S01E01.1080p.Kubik.v.Kube").voiceover)
        assertEquals(Voiceover.AVO, p("Movie.1994.BDRip.VO").voiceover)
        assertEquals(Voiceover.AVO, p("Movie 1994 Сыендук").voiceover)
    }

    @Test
    fun voiceWordsAndCodes() {
        assertEquals(Voiceover.MVO, p("Movie (2020) | Профессиональный (многоголосый)").voiceover)
        assertEquals(Voiceover.DUB, p("Movie (2020) | Профессиональный (дублированный)").voiceover)
        assertEquals(Voiceover.DVO, p("Movie (2020) | Двухголосый закадровый").voiceover)
        assertEquals(Voiceover.AVO, p("Movie (2020) | Одноголосый").voiceover)
        assertEquals(Voiceover.MVO, p("Movie (2020) BDRip | P, A").voiceover)
        assertEquals(Voiceover.DVO, p("Movie (2020) BDRip | P2").voiceover)
        assertEquals(Voiceover.MVO, p("Movie (2020) | ПМ").voiceover)
        assertEquals(Voiceover.DVO, p("Movie (2020) | ПД").voiceover)
        assertEquals(Voiceover.UNKNOWN, p("Movie.2020.1080p.Rus").voiceover)
        assertTrue(p("Movie.2020.1080p.Rus").russianAudio)
        assertTrue(p("Movie.2020.1080p.Russian").russianAudio)
        assertEquals(Voiceover.DUB, p("Movie.2020.1080p.Dub").voiceover)
    }

    @Test
    fun russianAudioNegatives() {
        assertFalse(p("Rush.2013.1080p.BluRay.x264").russianAudio) // "Rus" only as a word
        assertFalse(p("Brussels.2020.1080p").russianAudio)
        assertFalse(p("Movie.2020.1080p.WEB-DL.Sub.Rus").russianAudio) // subtitles, not audio
        assertFalse(p("Movie.2020.1080p.RusSub").russianAudio)
        assertFalse(p("Фильм / Movie (2020) BDRip | Original + Sub").russianAudio)
        assertFalse(p("Фильм / Movie (2020) BDRip | O").russianAudio)
        assertFalse(p("Фільм (2020) | UKR").russianAudio) // Ukrainian release
        assertFalse(p("Movie.2020.MULTI.1080p").russianAudio)
        assertTrue(p("Фильм / Movie (2020) BDRip | Rus, Sub").russianAudio)
        assertTrue(p("Английский пациент / The English Patient (1996) BDRip").russianAudio)
    }

    // ── contains ─────────────────────────────────────────────────────────────

    @Test
    fun containsRules() {
        val single = p("Show.S02E05.1080p")
        assertTrue(single.contains(2, 5))
        assertFalse(single.contains(2, 6))
        assertFalse(single.contains(1, 5))
        val pack = p("Show.S02.1080p")
        assertTrue(pack.contains(2, 99))
        assertFalse(pack.contains(3, 1))
        assertTrue(p("Movie.2020.1080p").contains(1, 1))
        assertTrue(p("Сериал (Серии 1-5)").contains(4, 3))
        assertFalse(p("Сериал (Серии 1-5)").contains(4, 6))
    }

    // ── Resolution.fromLabel ─────────────────────────────────────────────────

    @Test
    fun resolutionFromLabel() {
        assertEquals(Resolution.FHD, Resolution.fromLabel("1080p"))
        assertEquals(Resolution.FHD, Resolution.fromLabel("FHD"))
        assertEquals(Resolution.UHD, Resolution.fromLabel("2160p"))
        assertEquals(Resolution.UHD, Resolution.fromLabel("4K"))
        assertEquals(Resolution.HD, Resolution.fromLabel("720"))
        assertEquals(Resolution.SD, Resolution.fromLabel("SD"))
        assertEquals(Resolution.SD, Resolution.fromLabel("480p"))
        assertEquals(Resolution.UNKNOWN, Resolution.fromLabel(""))
        assertEquals(Resolution.UNKNOWN, Resolution.fromLabel(null))
        assertEquals(Resolution.UNKNOWN, Resolution.fromLabel("best"))
    }

    @Test
    fun fileEpisodeParsing() {
        assertEquals(1 to listOf(5), fileEpisode("Severance.S01E05.mkv"))
        assertEquals(2 to listOf(3), fileEpisode("Show/Season 2/03 - Title.mkv"))
        assertEquals(null to listOf(5), fileEpisode("Show/E05.mkv"))
        assertEquals(1 to listOf(2), fileEpisode("Breaking.Bad.1x02.avi"))
    }
}
