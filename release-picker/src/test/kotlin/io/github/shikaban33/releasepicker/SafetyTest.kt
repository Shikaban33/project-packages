package io.github.shikaban33.releasepicker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Size sanity and name red flags (Safety.kt). */
class SafetyTest {
    private val mb = SAFETY_MB
    private val gb = 1024L * mb

    // ── sizeVerdict ──────────────────────────────────────────────────────────

    @Test
    fun floors() {
        assertEquals(20.0, minMbPerMinute(Resolution.UHD), 0.0)
        assertEquals(7.0, minMbPerMinute(Resolution.FHD), 0.0)
        assertEquals(3.5, minMbPerMinute(Resolution.HD), 0.0)
        assertEquals(1.5, minMbPerMinute(Resolution.SD), 0.0)
        assertEquals(1.5, minMbPerMinute(Resolution.UNKNOWN), 0.0)
    }

    /** Floor in bytes for [minutes] at [r]. */
    private fun floor(r: Resolution, minutes: Int): Long = (minutes * minMbPerMinute(r) * mb).toLong()

    @Test
    fun movieBoundariesForEachResolution() {
        for (r in Resolution.entries) {
            val f = floor(r, 120)
            assertEquals("$r at floor", SizeVerdict.OK, sizeVerdict(f, r, 120, isMovie = true, episodesInPack = null))
            assertEquals("$r above", SizeVerdict.OK, sizeVerdict(f * 3, r, 120, true, null))
            assertEquals("$r just below", SizeVerdict.TOO_SMALL, sizeVerdict(f - 1, r, 120, true, null))
            val quarter = (f * FAKE_FRACTION).toLong()
            if (quarter >= MIN_MOVIE_BYTES) {
                assertEquals("$r at 25%", SizeVerdict.TOO_SMALL, sizeVerdict(quarter, r, 120, true, null))
                assertEquals("$r below 25%", SizeVerdict.FAKE, sizeVerdict(quarter - 1, r, 120, true, null))
            }
        }
    }

    @Test
    fun movieExamplesFromTable() {
        // 2 h 1080p: floor 840 MB
        assertEquals(SizeVerdict.OK, sizeVerdict(840 * mb, Resolution.FHD, 120, true, null))
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(839 * mb, Resolution.FHD, 120, true, null))
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(210 * mb, Resolution.FHD, 120, true, null))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(209 * mb, Resolution.FHD, 120, true, null))
        // 2 h 2160p: floor 2400 MB
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(2 * gb, Resolution.UHD, 120, true, null))
        assertEquals(SizeVerdict.OK, sizeVerdict(2400 * mb, Resolution.UHD, 120, true, null))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(500 * mb, Resolution.UHD, 120, true, null))
    }

    @Test
    fun tinyMovieIsFakeWhateverElse() {
        // SD 30 min floor = 45 MB, 25 % = 11.25 MB; but a movie under 50 MB is fake anyway
        assertEquals(SizeVerdict.FAKE, sizeVerdict(49 * mb, Resolution.SD, 30, true, null))
        assertEquals(SizeVerdict.OK, sizeVerdict(50 * mb, Resolution.SD, 30, true, null))
        // ...even with no runtime or resolution known
        assertEquals(SizeVerdict.FAKE, sizeVerdict(20 * mb, Resolution.UNKNOWN, null, true, null))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(MIN_MOVIE_BYTES - 1, Resolution.FHD, null, true, null))
    }

    @Test
    fun unknownSizeOrRuntime() {
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(0, Resolution.FHD, 120, true, null))
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(-1, Resolution.FHD, 120, false, 1))
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(200 * mb, Resolution.FHD, null, true, null))
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(200 * mb, Resolution.FHD, 0, true, null))
        // An episode of plausible size with no runtime: no verdict (10 MB would be FAKE, see unknownRuntimeOnlyCatchesFakes)
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(100 * mb, Resolution.FHD, null, false, 1))
        // Unknown episode count: no verdict, whatever the runtime
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(1 * mb, Resolution.FHD, null, false, null))
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(1 * mb, Resolution.FHD, 45, false, null))
    }

    /**
     * W1-H (M4): with no runtime, only the FAKE tier is checked, against 100 min (movie) / 40 min (episode).
     * F2: on such a guess the tier is 10 % of the floor ([GUESSED_FAKE_FRACTION]), not 25 %.
     */
    @Test
    fun unknownRuntimeOnlyCatchesFakes() {
        assertEquals(0.10, GUESSED_FAKE_FRACTION, 0.0)
        assertEquals(0.25, FAKE_FRACTION, 0.0)
        for (r in Resolution.entries) {
            val movieFake = (DEFAULT_MOVIE_RUNTIME_MIN * minMbPerMinute(r) * mb * GUESSED_FAKE_FRACTION).toLong()
            val episodeFake = (DEFAULT_EPISODE_RUNTIME_MIN * minMbPerMinute(r) * mb * GUESSED_FAKE_FRACTION).toLong()
            for (runtime in listOf(null, 0, -5)) {
                // Movies: the 50 MB rule still wins below it
                assertEquals("$r $runtime", SizeVerdict.UNKNOWN, sizeVerdict(maxOf(movieFake, MIN_MOVIE_BYTES), r, runtime, true, null))
                assertEquals("$r $runtime", SizeVerdict.FAKE, sizeVerdict(movieFake - 1, r, runtime, true, null))
                assertEquals("$r $runtime", SizeVerdict.UNKNOWN, sizeVerdict(episodeFake, r, runtime, false, 1))
                assertEquals("$r $runtime", SizeVerdict.FAKE, sizeVerdict(episodeFake - 1, r, runtime, false, 1))
                // Packs: per-episode size
                assertEquals("$r $runtime", SizeVerdict.UNKNOWN, sizeVerdict(episodeFake * 10, r, runtime, false, 10))
                assertEquals("$r $runtime", SizeVerdict.FAKE, sizeVerdict(episodeFake * 10 - 10, r, runtime, false, 10))
                // Never TOO_SMALL or OK on a guessed runtime, at any size
                for (size in listOf(1L, mb, 60 * mb, 200 * mb, 800 * mb, 5 * gb, 100 * gb)) {
                    val movie = sizeVerdict(size, r, runtime, true, null)
                    val episode = sizeVerdict(size, r, runtime, false, 1)
                    assertTrue("$r $size $movie", movie == SizeVerdict.FAKE || movie == SizeVerdict.UNKNOWN)
                    assertTrue("$r $size $episode", episode == SizeVerdict.FAKE || episode == SizeVerdict.UNKNOWN)
                }
            }
        }
        // The numbers behind it: 1080p episode < 28 MB, 1080p movie < 70 MB, 2160p movie < 200 MB
        assertEquals(SizeVerdict.FAKE, sizeVerdict(28 * mb - 1, Resolution.FHD, null, false, 1))
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(28 * mb, Resolution.FHD, null, false, 1))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(70 * mb - 1, Resolution.FHD, null, true, null))
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(70 * mb, Resolution.FHD, null, true, null))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(200 * mb - 1, Resolution.UHD, null, true, null))
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(200 * mb, Resolution.UHD, null, true, null))
        // A known runtime still uses 25 %
        assertEquals(SizeVerdict.FAKE, sizeVerdict(175 * mb - 1, Resolution.FHD, 100, true, null))
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(175 * mb, Resolution.FHD, 100, true, null))
    }

    /**
     * F2 (was shortFormEpisodesWithUnknownRuntimeAreFakeToday): short-form episodes are far shorter than
     * the assumed 40 minutes. With no runtime a real 11-minute 1080p HEVC cartoon episode (~5 MB/min =
     * 55 MB) is no longer FAKE. With its true runtime it is TOO_SMALL, and at 7 MB/min it is OK.
     */
    @Test
    fun shortFormEpisodesWithUnknownRuntimeAreNotFake() {
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(55 * mb, Resolution.FHD, null, false, 1))
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(55 * mb, Resolution.FHD, 11, false, 1))
        assertEquals(SizeVerdict.OK, sizeVerdict(77 * mb, Resolution.FHD, 11, false, 1))
        // A 26-episode season of 11-minute episodes, 1.4 GB: 54 MB each
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(1400 * mb, Resolution.FHD, null, false, 26))
        // A 5-minute 1080p short (30 MB) passes too; a 20 MB "episode" is still FAKE
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(30 * mb, Resolution.FHD, null, false, 1))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(20 * mb, Resolution.FHD, null, false, 1))
        // 720p and SD are not affected at these sizes (35 MB / 15 MB thresholds)
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(40 * mb, Resolution.HD, null, false, 1))
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(20 * mb, Resolution.SD, null, false, 1))
    }

    @Test
    fun singleEpisode() {
        // 45 min 1080p: floor 315 MB, 25 % = 78.75 MB; no 50 MB rule for episodes
        assertEquals(SizeVerdict.OK, sizeVerdict(315 * mb, Resolution.FHD, 45, false, 1))
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(315 * mb - 1, Resolution.FHD, 45, false, 1))
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(79 * mb, Resolution.FHD, 45, false, 1))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(78 * mb, Resolution.FHD, 45, false, 1))
        // 22 min SD: floor 33 MB, a 40 MB episode is fine
        assertEquals(SizeVerdict.OK, sizeVerdict(40 * mb, Resolution.SD, 22, false, 1))
    }

    @Test
    fun packsUsePerEpisodeSize() {
        // 10 × 45 min 720p: floor 157.5 MB per episode
        assertEquals(SizeVerdict.OK, sizeVerdict(1600 * mb, Resolution.HD, 45, false, 10))
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(1500 * mb, Resolution.HD, 45, false, 10))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(300 * mb, Resolution.HD, 45, false, 10))
        // The same total for a single episode is OK
        assertEquals(SizeVerdict.OK, sizeVerdict(1500 * mb, Resolution.HD, 45, false, 1))
        // Unknown episode count: skip the check
        assertEquals(SizeVerdict.UNKNOWN, sizeVerdict(300 * mb, Resolution.HD, 45, false, null))
        // A count of 0 is treated as 1
        assertEquals(SizeVerdict.OK, sizeVerdict(200 * mb, Resolution.HD, 45, false, 0))
    }

    @Test
    fun moviesIgnoreEpisodeCount() {
        assertEquals(SizeVerdict.OK, sizeVerdict(1 * gb, Resolution.FHD, 120, true, 10))
    }

    // ── suspiciousName ───────────────────────────────────────────────────────

    @Test
    fun suspiciousPositives() {
        for (name in listOf(
            "Фильм (2020) 1080p | Дубляж + codec.exe",
            "Movie 2020 1080p [password in readme]",
            "Movie.2020.PASSWORD.txt",
            "Пароль в архиве",
            "Фильм 2020 — пароль на сайте",
            "Фильм (без пароля)",
            "Установите КОДЕК для просмотра",
            "Нужны кодеки",
            "Movie 2020 Codec Pack",
            "Movie.2020.1080p.mkv.exe",
            "film.scr",
            "Player.APK inside",
            "Movie + keygen",
            "Movie 2020 Crack",
            "Movie_cracked_by_X",
            "Movie readme for pass",
        )) {
            assertTrue(name, suspiciousName(name))
        }
    }

    @Test
    fun suspiciousNegatives() {
        for (name in listOf(
            "Crackle (2020) 1080p",
            "Firecracker 1080p",
            "Crackers 2003 720p",
            "Codecademy story",
            "Passworld 2020",
            "Кодекс чести (2019) 1080p",
            "Уголовный кодекс",
            "Executive Decision 1996 1080p",
            "Movie.Scream.2022.1080p",
            "Апокалипсис 2020",
            "Обычный фильм 2020 1080p | Дубляж",
            "",
        )) {
            assertFalse(name, suspiciousName(name))
        }
    }

    @Test
    fun suspiciousBidiName() {
        assertTrue(suspiciousName("movie\u202Evkm.exe"))
    }

    // ── suspiciousName with the catalog title (W1-H, m2) ─────────────────────

    @Test
    fun flagsTheTitleCarriesDoNotCount() {
        val cases = listOf(
            "Пароль «Рыба-меч» / Swordfish (2001) BDRip 1080p | Дубляж" to "Пароль «Рыба-меч»",
            "Пароль не нужен (1967) DVDRip" to "Пароль не нужен",
            "Crack: Cocaine, Corruption & Conspiracy (2021) WEB-DL 1080p" to "Crack: Cocaine, Corruption & Conspiracy",
            "Password (2019) 720p WEB-DL" to "Password",
            "Кодек (2020) WEB-DL" to "Кодек",
            "Keygen.2019.1080p" to "KEYGEN",
        )
        for ((name, title) in cases) {
            assertTrue(name, suspiciousName(name))
            assertTrue(name, suspiciousName(name, ""))
            assertTrue(name, suspiciousName(name, "   "))
            assertFalse(name, suspiciousName(name, title))
            // The title excuses only its own flag
            assertTrue(name, suspiciousName("$name + setup.exe", title))
            assertTrue(name, suspiciousName("$name.apk", title))
        }
        // Another title's flag doesn't excuse this one
        assertTrue(suspiciousName("Movie 2020 crack", "Password"))
        assertTrue(suspiciousName("Movie 2020 пароль 123", "Crack"))
        // A clean title changes nothing
        assertTrue(suspiciousName("Интерстеллар 2014 пароль в архиве", "Интерстеллар"))
        assertFalse(suspiciousName("Интерстеллар 2014 1080p", "Интерстеллар"))
        // Bidi and zero-width characters in the title are stripped like in the name
        assertFalse(suspiciousName("Password (2019) 720p", "Pass\u200Bword"))
    }

    /**
     * F2 (was titleFlagAlsoHidesRealBaitToday): the title text is removed from the name once, and the
     * rest is tested, so "password inside" bait on a release of the film "Password" is seen again.
     */
    @Test
    fun titleExcusesOnlyItsOwnTextOnce() {
        assertTrue(suspiciousName("Password (2019) 720p [password: 123 in archive]", "Password"))
        assertTrue(suspiciousName("Пароль «Рыба-меч» (2001) пароль на сайте", "Пароль «Рыба-меч»"))
        assertTrue(suspiciousName("Password Password (2019)", "Password"))
        assertFalse(suspiciousName("Password (2019) 720p", "Password"))
        assertFalse(suspiciousName("PASSWORD.2019.720p", " password "))
        // Other flags still fire
        assertTrue(suspiciousName("Password (2019) 720p + codec pack", "Password"))
        // A title that is not in the name excuses nothing; a blank one neither
        assertTrue(suspiciousName("Movie password", "Other"))
        assertTrue(suspiciousName("Movie password", " "))
        // Removing the title must not glue its neighbours into a new word, nor split a flag out of one
        assertFalse(suspiciousName("passXword", "x"))
        assertFalse(suspiciousName("Movie cra ck", " "))
    }

    /**
     * Round 2 (was titleRemovalIsPlainTextToday): the title is removed only where it stands as whole
     * words, so a short title no longer takes a piece out of a flag word.
     */
    @Test
    fun titleRemovalWorksAtWordBoundaries() {
        assertTrue(suspiciousName("Movie password", "pass"))
        assertTrue(suspiciousName("Movie 2020 + codec pack", "Code"))
        assertTrue(suspiciousName("Movie 2020 keygen", "Key"))
        assertTrue(suspiciousName("Movie crack", "a"))
        // the whole-word title is still excused, once
        assertFalse(suspiciousName("Pass (2019) 720p", "pass"))
        assertFalse(suspiciousName("Crack.2021.1080p", "Crack"))
        assertTrue(suspiciousName("Pass (2019) 720p password inside", "pass"))
        // Still plain text (accepted): the catalog writes «», the tracker "" or dots for spaces: the film is flagged
        assertTrue(suspiciousName("Пароль \"Рыба-меч\" / Swordfish (2001) BDRip", "Пароль «Рыба-меч»"))
        assertTrue(suspiciousName("Crack.Cocaine.Corruption.and.Conspiracy.2021.1080p", "Crack: Cocaine, Corruption & Conspiracy"))
        // with one title only, the other language's name excuses nothing (see the titles overload)
        assertTrue(suspiciousName("Пароль «Рыба-меч» / Swordfish (2001) BDRip 1080p | Дубляж", "Swordfish"))
    }

    /** Round 2: suspiciousName(name, titles) removes the Russian and the original name, each once. */
    @Test
    fun bothTitlesAreExcused() {
        val name = "Пароль «Рыба-меч» / Swordfish (2001) BDRip 1080p | Дубляж"
        assertFalse(suspiciousName(name, listOf("Пароль «Рыба-меч»", "Swordfish")))
        assertFalse(suspiciousName(name, listOf("Swordfish", "Пароль «Рыба-меч»")))
        assertFalse(suspiciousName("Взлом / Crack (2020) WEB-DL", listOf("Взлом", "Crack")))
        assertTrue(suspiciousName("Взлом / Crack (2020) WEB-DL", listOf("Взлом")))
        assertTrue(suspiciousName("Взлом / Crack (2020) WEB-DL", emptyList()))
        // each title once: the bait after the titles is still seen
        assertTrue(suspiciousName("Password / Пароль (2019) password: 123", listOf("Password", "Пароль")))
        assertTrue(suspiciousName("Password / Пароль (2019) + keygen", listOf("Password", "Пароль")))
        // blank titles are skipped; the single-title form is the same as a one-item list
        assertFalse(suspiciousName("Password (2019) 720p", listOf("", " ", "Password")))
        assertEquals(suspiciousName("Movie password", "Other"), suspiciousName("Movie password", listOf("Other")))
        // word boundaries hold for every title
        assertTrue(suspiciousName("Movie password keygen", listOf("pass", "key")))
        assertFalse(suspiciousName("Интерстеллар / Interstellar 2014 1080p", listOf("Интерстеллар", "Interstellar")))
    }

    // ── sizeVerdict with real-world numbers (doubt: unknown runtime) ─────────

    @Test
    fun shortHevcSitcomEpisodes() {
        // 22-minute 1080p x265 sitcom episodes are typically 150–400 MB (7–18 MB/min).
        // With the true runtime the 7 MB/min floor (154 MB) passes them...
        for (size in listOf(160, 250, 300, 400)) {
            assertEquals("$size MB", SizeVerdict.OK, sizeVerdict(size * mb, Resolution.FHD, 22, false, 1))
        }
        // ...but with SAFETY.md's default of 40 minutes the floor is 280 MB and the small ones
        // would be TOO_SMALL (amber badge, never auto-picked): the reason the default is not applied.
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(160 * mb, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, false, 1))
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(250 * mb, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, false, 1))
        assertEquals(SizeVerdict.OK, sizeVerdict(300 * mb, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, false, 1))
        // Even with the 40-minute default none of them is FAKE (that needs < 70 MB)
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(70 * mb, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, false, 1))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(70 * mb - 1, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, false, 1))
        // 720p: 22 min → floor 77 MB; 40 min → 140 MB (typical small encodes are 80–150 MB)
        assertEquals(SizeVerdict.OK, sizeVerdict(100 * mb, Resolution.HD, 22, false, 1))
        assertEquals(SizeVerdict.TOO_SMALL, sizeVerdict(100 * mb, Resolution.HD, DEFAULT_EPISODE_RUNTIME_MIN, false, 1))
    }

    @Test
    fun obviousFakeWithUnknownRuntimeIsCaught() {
        // W1-H (M4): with no runtime the FAKE tier is checked against the default runtimes, so the
        // very threat §2.3 names ("1080p" in the name, 20 MB) is caught for an episode, and a 60 MB
        // "2160p movie" too.
        assertEquals(SizeVerdict.FAKE, sizeVerdict(20 * mb, Resolution.FHD, null, false, 1))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(60 * mb, Resolution.UHD, null, true, null))
        // The same as passing the defaults: both are FAKE
        assertEquals(SizeVerdict.FAKE, sizeVerdict(20 * mb, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, false, 1))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(60 * mb, Resolution.UHD, DEFAULT_MOVIE_RUNTIME_MIN, true, null))
        assertEquals(100, DEFAULT_MOVIE_RUNTIME_MIN)
        assertEquals(40, DEFAULT_EPISODE_RUNTIME_MIN)
    }

    @Test
    fun typicalRealReleasesAreOk() {
        // Movies, 2 h: 1080p WEB-DL 4–8 GB, x265 1080p 1.5–2.5 GB, 720p 1–3 GB, 2160p 12–25 GB, SD 700 MB–1.5 GB
        assertEquals(SizeVerdict.OK, sizeVerdict(1500 * mb, Resolution.FHD, 120, true, null))
        assertEquals(SizeVerdict.OK, sizeVerdict(900 * mb, Resolution.HD, 120, true, null))
        assertEquals(SizeVerdict.OK, sizeVerdict(12 * gb, Resolution.UHD, 120, true, null))
        assertEquals(SizeVerdict.OK, sizeVerdict(700 * mb, Resolution.SD, 120, true, null))
        // A 3 h film at the small end of x265 1080p (2 GB): floor 1260 MB
        assertEquals(SizeVerdict.OK, sizeVerdict(2 * gb, Resolution.FHD, 180, true, null))
        // A 24-episode anime season, 1080p HEVC, 24 min, 4.5 GB: 187.5 MB per episode, floor 168 MB
        assertEquals(SizeVerdict.OK, sizeVerdict(4500 * mb, Resolution.FHD, 24, false, 24))
        // Sizes near Long.MAX_VALUE and absurd counts don't overflow or divide by zero
        assertEquals(SizeVerdict.OK, sizeVerdict(Long.MAX_VALUE, Resolution.UHD, Int.MAX_VALUE / 2, true, null))
        assertEquals(SizeVerdict.OK, sizeVerdict(gb, Resolution.HD, 45, false, -5))
        assertEquals(SizeVerdict.FAKE, sizeVerdict(gb, Resolution.HD, 45, false, Int.MAX_VALUE))
    }

    // ── suspiciousName: real titles ──────────────────────────────────────────

    @Test
    fun realTitlesThatContainRedFlagWords() {
        // Real films whose TITLE contains a red-flag word: without the title every release of them is
        // flagged. suspiciousName(name, title) excuses them: see flagsTheTitleCarriesDoNotCount.
        for (name in listOf(
            "Пароль «Рыба-меч» / Swordfish (2001) BDRip 1080p | Дубляж", // Swordfish's Russian title
            "Пароль не нужен (1967) DVDRip",
            "Crack: Cocaine, Corruption & Conspiracy (2021) WEB-DL 1080p",
            "Password (2019) 720p WEB-DL",
        )) {
            assertTrue(name, suspiciousName(name))
        }
    }

    @Test
    fun suspiciousNameEdgeCases() {
        assertTrue(suspiciousName("ПАРОЛЬ: 123"))
        assertTrue(suspiciousName("Movie [CRACKED]"))
        assertTrue(suspiciousName("movie.EXE"))
        assertTrue(suspiciousName("setup.exe"))
        assertTrue(suspiciousName("Movie.2020.apk"))
        assertTrue(suspiciousName("pass\u202Eword in file")) // bidi stripped first
        // Not flags
        assertFalse(suspiciousName("Compass (2020) 1080p"))
        assertFalse(suspiciousName("The Passenger 1975"))
        assertFalse(suspiciousName("Wisecrack 2021"))
        assertFalse(suspiciousName("Movie.2020.exes"))
        assertFalse(suspiciousName("Scrubs S01 720p"))
        assertFalse(suspiciousName("Dr.Screwball.1080p"))
        assertFalse(suspiciousName("Декодек 2020")) // glued on the left
        assertFalse(suspiciousName("Кодексы 2020"))
        assertFalse(suspiciousName("Movie 2160p x265 10bit HDR DV Atmos"))
        assertFalse(suspiciousName("Сериал S01 WEB-DL 1080p | LostFilm, Кубик в Кубе"))
    }
}
