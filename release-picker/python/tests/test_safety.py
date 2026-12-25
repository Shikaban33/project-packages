"""Size sanity and name red flags (safety.py). Port of SafetyTest.kt: the same inputs and expected values."""

import unittest

from release_picker import (
    DEFAULT_EPISODE_RUNTIME_MIN,
    DEFAULT_MOVIE_RUNTIME_MIN,
    FAKE_FRACTION,
    GUESSED_FAKE_FRACTION,
    MIN_MOVIE_BYTES,
    SAFETY_MB,
    Resolution,
    SizeVerdict,
    min_mb_per_minute,
    size_verdict,
    suspicious_name,
)

MB = SAFETY_MB
GB = 1024 * MB
LONG_MAX = (1 << 63) - 1
INT_MAX = (1 << 31) - 1

OK = SizeVerdict.OK
TOO_SMALL = SizeVerdict.TOO_SMALL
FAKE = SizeVerdict.FAKE
UNKNOWN = SizeVerdict.UNKNOWN


def floor(r: Resolution, minutes: int) -> int:
    """Floor in bytes for [minutes] at [r] (Kotlin: (minutes * minMbPerMinute(r) * mb).toLong())."""
    return int(minutes * min_mb_per_minute(r) * MB)


class SizeVerdictTest(unittest.TestCase):
    def test_floors(self):
        self.assertEqual(20.0, min_mb_per_minute(Resolution.UHD))
        self.assertEqual(7.0, min_mb_per_minute(Resolution.FHD))
        self.assertEqual(3.5, min_mb_per_minute(Resolution.HD))
        self.assertEqual(1.5, min_mb_per_minute(Resolution.SD))
        self.assertEqual(1.5, min_mb_per_minute(Resolution.UNKNOWN))

    def test_movie_boundaries_for_each_resolution(self):
        for r in Resolution:
            f = floor(r, 120)
            self.assertEqual(OK, size_verdict(f, r, 120, is_movie=True, episodes_in_pack=None), f"{r} at floor")
            self.assertEqual(OK, size_verdict(f * 3, r, 120, True, None), f"{r} above")
            self.assertEqual(TOO_SMALL, size_verdict(f - 1, r, 120, True, None), f"{r} just below")
            quarter = int(f * FAKE_FRACTION)
            if quarter >= MIN_MOVIE_BYTES:
                self.assertEqual(TOO_SMALL, size_verdict(quarter, r, 120, True, None), f"{r} at 25%")
                self.assertEqual(FAKE, size_verdict(quarter - 1, r, 120, True, None), f"{r} below 25%")

    def test_movie_examples_from_table(self):
        # 2 h 1080p: floor 840 MB
        self.assertEqual(OK, size_verdict(840 * MB, Resolution.FHD, 120, True, None))
        self.assertEqual(TOO_SMALL, size_verdict(839 * MB, Resolution.FHD, 120, True, None))
        self.assertEqual(TOO_SMALL, size_verdict(210 * MB, Resolution.FHD, 120, True, None))
        self.assertEqual(FAKE, size_verdict(209 * MB, Resolution.FHD, 120, True, None))
        # 2 h 2160p: floor 2400 MB
        self.assertEqual(TOO_SMALL, size_verdict(2 * GB, Resolution.UHD, 120, True, None))
        self.assertEqual(OK, size_verdict(2400 * MB, Resolution.UHD, 120, True, None))
        self.assertEqual(FAKE, size_verdict(500 * MB, Resolution.UHD, 120, True, None))

    def test_tiny_movie_is_fake_whatever_else(self):
        # SD 30 min floor = 45 MB, 25 % = 11.25 MB; but a movie under 50 MB is fake anyway
        self.assertEqual(FAKE, size_verdict(49 * MB, Resolution.SD, 30, True, None))
        self.assertEqual(OK, size_verdict(50 * MB, Resolution.SD, 30, True, None))
        # ...even with no runtime or resolution known
        self.assertEqual(FAKE, size_verdict(20 * MB, Resolution.UNKNOWN, None, True, None))
        self.assertEqual(FAKE, size_verdict(MIN_MOVIE_BYTES - 1, Resolution.FHD, None, True, None))

    def test_unknown_size_or_runtime(self):
        self.assertEqual(UNKNOWN, size_verdict(0, Resolution.FHD, 120, True, None))
        self.assertEqual(UNKNOWN, size_verdict(-1, Resolution.FHD, 120, False, 1))
        self.assertEqual(UNKNOWN, size_verdict(200 * MB, Resolution.FHD, None, True, None))
        self.assertEqual(UNKNOWN, size_verdict(200 * MB, Resolution.FHD, 0, True, None))
        # An episode of plausible size with no runtime: no verdict
        self.assertEqual(UNKNOWN, size_verdict(100 * MB, Resolution.FHD, None, False, 1))
        # Unknown episode count: no verdict, whatever the runtime
        self.assertEqual(UNKNOWN, size_verdict(1 * MB, Resolution.FHD, None, False, None))
        self.assertEqual(UNKNOWN, size_verdict(1 * MB, Resolution.FHD, 45, False, None))

    def test_unknown_runtime_only_catches_fakes(self):
        """W1-H (M4) / F2: with no runtime, only the FAKE tier, at 10 % of the default runtime's floor."""
        self.assertEqual(0.10, GUESSED_FAKE_FRACTION)
        self.assertEqual(0.25, FAKE_FRACTION)
        for r in Resolution:
            movie_fake = int(DEFAULT_MOVIE_RUNTIME_MIN * min_mb_per_minute(r) * MB * GUESSED_FAKE_FRACTION)
            episode_fake = int(DEFAULT_EPISODE_RUNTIME_MIN * min_mb_per_minute(r) * MB * GUESSED_FAKE_FRACTION)
            for runtime in (None, 0, -5):
                msg = f"{r} {runtime}"
                # Movies: the 50 MB rule still wins below it
                self.assertEqual(UNKNOWN, size_verdict(max(movie_fake, MIN_MOVIE_BYTES), r, runtime, True, None), msg)
                self.assertEqual(FAKE, size_verdict(movie_fake - 1, r, runtime, True, None), msg)
                self.assertEqual(UNKNOWN, size_verdict(episode_fake, r, runtime, False, 1), msg)
                self.assertEqual(FAKE, size_verdict(episode_fake - 1, r, runtime, False, 1), msg)
                # Packs: per-episode size
                self.assertEqual(UNKNOWN, size_verdict(episode_fake * 10, r, runtime, False, 10), msg)
                self.assertEqual(FAKE, size_verdict(episode_fake * 10 - 10, r, runtime, False, 10), msg)
                # Never TOO_SMALL or OK on a guessed runtime, at any size
                for size in (1, MB, 60 * MB, 200 * MB, 800 * MB, 5 * GB, 100 * GB):
                    movie = size_verdict(size, r, runtime, True, None)
                    episode = size_verdict(size, r, runtime, False, 1)
                    self.assertIn(movie, (FAKE, UNKNOWN), f"{r} {size} {movie}")
                    self.assertIn(episode, (FAKE, UNKNOWN), f"{r} {size} {episode}")
        # The numbers behind it: 1080p episode < 28 MB, 1080p movie < 70 MB, 2160p movie < 200 MB
        self.assertEqual(FAKE, size_verdict(28 * MB - 1, Resolution.FHD, None, False, 1))
        self.assertEqual(UNKNOWN, size_verdict(28 * MB, Resolution.FHD, None, False, 1))
        self.assertEqual(FAKE, size_verdict(70 * MB - 1, Resolution.FHD, None, True, None))
        self.assertEqual(UNKNOWN, size_verdict(70 * MB, Resolution.FHD, None, True, None))
        self.assertEqual(FAKE, size_verdict(200 * MB - 1, Resolution.UHD, None, True, None))
        self.assertEqual(UNKNOWN, size_verdict(200 * MB, Resolution.UHD, None, True, None))
        # A known runtime still uses 25 %
        self.assertEqual(FAKE, size_verdict(175 * MB - 1, Resolution.FHD, 100, True, None))
        self.assertEqual(TOO_SMALL, size_verdict(175 * MB, Resolution.FHD, 100, True, None))

    def test_short_form_episodes_with_unknown_runtime_are_not_fake(self):
        self.assertEqual(UNKNOWN, size_verdict(55 * MB, Resolution.FHD, None, False, 1))
        self.assertEqual(TOO_SMALL, size_verdict(55 * MB, Resolution.FHD, 11, False, 1))
        self.assertEqual(OK, size_verdict(77 * MB, Resolution.FHD, 11, False, 1))
        # A 26-episode season of 11-minute episodes, 1.4 GB: 54 MB each
        self.assertEqual(UNKNOWN, size_verdict(1400 * MB, Resolution.FHD, None, False, 26))
        # A 5-minute 1080p short (30 MB) passes too; a 20 MB "episode" is still FAKE
        self.assertEqual(UNKNOWN, size_verdict(30 * MB, Resolution.FHD, None, False, 1))
        self.assertEqual(FAKE, size_verdict(20 * MB, Resolution.FHD, None, False, 1))
        # 720p and SD are not affected at these sizes (35 MB / 15 MB thresholds)
        self.assertEqual(UNKNOWN, size_verdict(40 * MB, Resolution.HD, None, False, 1))
        self.assertEqual(UNKNOWN, size_verdict(20 * MB, Resolution.SD, None, False, 1))

    def test_single_episode(self):
        # 45 min 1080p: floor 315 MB, 25 % = 78.75 MB; no 50 MB rule for episodes
        self.assertEqual(OK, size_verdict(315 * MB, Resolution.FHD, 45, False, 1))
        self.assertEqual(TOO_SMALL, size_verdict(315 * MB - 1, Resolution.FHD, 45, False, 1))
        self.assertEqual(TOO_SMALL, size_verdict(79 * MB, Resolution.FHD, 45, False, 1))
        self.assertEqual(FAKE, size_verdict(78 * MB, Resolution.FHD, 45, False, 1))
        # 22 min SD: floor 33 MB, a 40 MB episode is fine
        self.assertEqual(OK, size_verdict(40 * MB, Resolution.SD, 22, False, 1))

    def test_packs_use_per_episode_size(self):
        # 10 × 45 min 720p: floor 157.5 MB per episode
        self.assertEqual(OK, size_verdict(1600 * MB, Resolution.HD, 45, False, 10))
        self.assertEqual(TOO_SMALL, size_verdict(1500 * MB, Resolution.HD, 45, False, 10))
        self.assertEqual(FAKE, size_verdict(300 * MB, Resolution.HD, 45, False, 10))
        # The same total for a single episode is OK
        self.assertEqual(OK, size_verdict(1500 * MB, Resolution.HD, 45, False, 1))
        # Unknown episode count: skip the check
        self.assertEqual(UNKNOWN, size_verdict(300 * MB, Resolution.HD, 45, False, None))
        # A count of 0 is treated as 1
        self.assertEqual(OK, size_verdict(200 * MB, Resolution.HD, 45, False, 0))

    def test_movies_ignore_episode_count(self):
        self.assertEqual(OK, size_verdict(1 * GB, Resolution.FHD, 120, True, 10))

    def test_short_hevc_sitcom_episodes(self):
        # 22-minute 1080p x265 sitcom episodes are typically 150–400 MB (7–18 MB/min).
        for size in (160, 250, 300, 400):
            self.assertEqual(OK, size_verdict(size * MB, Resolution.FHD, 22, False, 1), f"{size} MB")
        # ...with the 40-minute default the floor is 280 MB: the reason the default is not applied.
        self.assertEqual(TOO_SMALL, size_verdict(160 * MB, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, False, 1))
        self.assertEqual(TOO_SMALL, size_verdict(250 * MB, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, False, 1))
        self.assertEqual(OK, size_verdict(300 * MB, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, False, 1))
        # Even with the 40-minute default none of them is FAKE (that needs < 70 MB)
        self.assertEqual(TOO_SMALL, size_verdict(70 * MB, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, False, 1))
        self.assertEqual(FAKE, size_verdict(70 * MB - 1, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, False, 1))
        # 720p: 22 min → floor 77 MB; 40 min → 140 MB
        self.assertEqual(OK, size_verdict(100 * MB, Resolution.HD, 22, False, 1))
        self.assertEqual(TOO_SMALL, size_verdict(100 * MB, Resolution.HD, DEFAULT_EPISODE_RUNTIME_MIN, False, 1))

    def test_obvious_fake_with_unknown_runtime_is_caught(self):
        self.assertEqual(FAKE, size_verdict(20 * MB, Resolution.FHD, None, False, 1))
        self.assertEqual(FAKE, size_verdict(60 * MB, Resolution.UHD, None, True, None))
        # The same as passing the defaults: both are FAKE
        self.assertEqual(FAKE, size_verdict(20 * MB, Resolution.FHD, DEFAULT_EPISODE_RUNTIME_MIN, False, 1))
        self.assertEqual(FAKE, size_verdict(60 * MB, Resolution.UHD, DEFAULT_MOVIE_RUNTIME_MIN, True, None))
        self.assertEqual(100, DEFAULT_MOVIE_RUNTIME_MIN)
        self.assertEqual(40, DEFAULT_EPISODE_RUNTIME_MIN)

    def test_typical_real_releases_are_ok(self):
        self.assertEqual(OK, size_verdict(1500 * MB, Resolution.FHD, 120, True, None))
        self.assertEqual(OK, size_verdict(900 * MB, Resolution.HD, 120, True, None))
        self.assertEqual(OK, size_verdict(12 * GB, Resolution.UHD, 120, True, None))
        self.assertEqual(OK, size_verdict(700 * MB, Resolution.SD, 120, True, None))
        # A 3 h film at the small end of x265 1080p (2 GB): floor 1260 MB
        self.assertEqual(OK, size_verdict(2 * GB, Resolution.FHD, 180, True, None))
        # A 24-episode anime season, 1080p HEVC, 24 min, 4.5 GB: 187.5 MB per episode, floor 168 MB
        self.assertEqual(OK, size_verdict(4500 * MB, Resolution.FHD, 24, False, 24))
        # Sizes near Long.MAX_VALUE and absurd counts don't overflow or divide by zero
        self.assertEqual(OK, size_verdict(LONG_MAX, Resolution.UHD, INT_MAX // 2, True, None))
        self.assertEqual(OK, size_verdict(GB, Resolution.HD, 45, False, -5))
        self.assertEqual(FAKE, size_verdict(GB, Resolution.HD, 45, False, INT_MAX))


class SuspiciousNameTest(unittest.TestCase):
    def test_suspicious_positives(self):
        for name in (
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
        ):
            self.assertTrue(suspicious_name(name), name)

    def test_suspicious_negatives(self):
        for name in (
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
        ):
            self.assertFalse(suspicious_name(name), name)

    def test_suspicious_bidi_name(self):
        self.assertTrue(suspicious_name("movie\u202evkm.exe"))

    def test_flags_the_title_carries_do_not_count(self):
        cases = [
            ("Пароль «Рыба-меч» / Swordfish (2001) BDRip 1080p | Дубляж", "Пароль «Рыба-меч»"),
            ("Пароль не нужен (1967) DVDRip", "Пароль не нужен"),
            ("Crack: Cocaine, Corruption & Conspiracy (2021) WEB-DL 1080p", "Crack: Cocaine, Corruption & Conspiracy"),
            ("Password (2019) 720p WEB-DL", "Password"),
            ("Кодек (2020) WEB-DL", "Кодек"),
            ("Keygen.2019.1080p", "KEYGEN"),
        ]
        for name, title in cases:
            self.assertTrue(suspicious_name(name), name)
            self.assertTrue(suspicious_name(name, ""), name)
            self.assertTrue(suspicious_name(name, "   "), name)
            self.assertFalse(suspicious_name(name, title), name)
            # The title excuses only its own flag
            self.assertTrue(suspicious_name(f"{name} + setup.exe", title), name)
            self.assertTrue(suspicious_name(f"{name}.apk", title), name)
        # Another title's flag doesn't excuse this one
        self.assertTrue(suspicious_name("Movie 2020 crack", "Password"))
        self.assertTrue(suspicious_name("Movie 2020 пароль 123", "Crack"))
        # A clean title changes nothing
        self.assertTrue(suspicious_name("Интерстеллар 2014 пароль в архиве", "Интерстеллар"))
        self.assertFalse(suspicious_name("Интерстеллар 2014 1080p", "Интерстеллар"))
        # Bidi and zero-width characters in the title are stripped like in the name
        self.assertFalse(suspicious_name("Password (2019) 720p", "Pass\u200bword"))

    def test_title_excuses_only_its_own_text_once(self):
        self.assertTrue(suspicious_name("Password (2019) 720p [password: 123 in archive]", "Password"))
        self.assertTrue(suspicious_name("Пароль «Рыба-меч» (2001) пароль на сайте", "Пароль «Рыба-меч»"))
        self.assertTrue(suspicious_name("Password Password (2019)", "Password"))
        self.assertFalse(suspicious_name("Password (2019) 720p", "Password"))
        self.assertFalse(suspicious_name("PASSWORD.2019.720p", " password "))
        # Other flags still fire
        self.assertTrue(suspicious_name("Password (2019) 720p + codec pack", "Password"))
        # A title that is not in the name excuses nothing; a blank one neither
        self.assertTrue(suspicious_name("Movie password", "Other"))
        self.assertTrue(suspicious_name("Movie password", " "))
        # Removing the title must not glue its neighbours into a new word, nor split a flag out of one
        self.assertFalse(suspicious_name("passXword", "x"))
        self.assertFalse(suspicious_name("Movie cra ck", " "))

    def test_title_removal_works_at_word_boundaries(self):
        self.assertTrue(suspicious_name("Movie password", "pass"))
        self.assertTrue(suspicious_name("Movie 2020 + codec pack", "Code"))
        self.assertTrue(suspicious_name("Movie 2020 keygen", "Key"))
        self.assertTrue(suspicious_name("Movie crack", "a"))
        # the whole-word title is still excused, once
        self.assertFalse(suspicious_name("Pass (2019) 720p", "pass"))
        self.assertFalse(suspicious_name("Crack.2021.1080p", "Crack"))
        self.assertTrue(suspicious_name("Pass (2019) 720p password inside", "pass"))
        # Still plain text (accepted): the catalog writes «», the tracker "" or dots for spaces: the film is flagged
        self.assertTrue(suspicious_name('Пароль "Рыба-меч" / Swordfish (2001) BDRip', "Пароль «Рыба-меч»"))
        self.assertTrue(
            suspicious_name(
                "Crack.Cocaine.Corruption.and.Conspiracy.2021.1080p",
                "Crack: Cocaine, Corruption & Conspiracy",
            ),
        )
        # with one title only, the other language's name excuses nothing (see the titles form)
        self.assertTrue(suspicious_name("Пароль «Рыба-меч» / Swordfish (2001) BDRip 1080p | Дубляж", "Swordfish"))

    def test_both_titles_are_excused(self):
        name = "Пароль «Рыба-меч» / Swordfish (2001) BDRip 1080p | Дубляж"
        self.assertFalse(suspicious_name(name, ["Пароль «Рыба-меч»", "Swordfish"]))
        self.assertFalse(suspicious_name(name, ["Swordfish", "Пароль «Рыба-меч»"]))
        self.assertFalse(suspicious_name("Взлом / Crack (2020) WEB-DL", ["Взлом", "Crack"]))
        self.assertTrue(suspicious_name("Взлом / Crack (2020) WEB-DL", ["Взлом"]))
        self.assertTrue(suspicious_name("Взлом / Crack (2020) WEB-DL", []))
        # each title once: the bait after the titles is still seen
        self.assertTrue(suspicious_name("Password / Пароль (2019) password: 123", ["Password", "Пароль"]))
        self.assertTrue(suspicious_name("Password / Пароль (2019) + keygen", ["Password", "Пароль"]))
        # blank titles are skipped; the single-title form is the same as a one-item list
        self.assertFalse(suspicious_name("Password (2019) 720p", ["", " ", "Password"]))
        self.assertEqual(suspicious_name("Movie password", "Other"), suspicious_name("Movie password", ["Other"]))
        # word boundaries hold for every title
        self.assertTrue(suspicious_name("Movie password keygen", ["pass", "key"]))
        self.assertFalse(suspicious_name("Интерстеллар / Interstellar 2014 1080p", ["Интерстеллар", "Interstellar"]))

    def test_real_titles_that_contain_red_flag_words(self):
        for name in (
            "Пароль «Рыба-меч» / Swordfish (2001) BDRip 1080p | Дубляж",
            "Пароль не нужен (1967) DVDRip",
            "Crack: Cocaine, Corruption & Conspiracy (2021) WEB-DL 1080p",
            "Password (2019) 720p WEB-DL",
        ):
            self.assertTrue(suspicious_name(name), name)

    def test_suspicious_name_edge_cases(self):
        self.assertTrue(suspicious_name("ПАРОЛЬ: 123"))
        self.assertTrue(suspicious_name("Movie [CRACKED]"))
        self.assertTrue(suspicious_name("movie.EXE"))
        self.assertTrue(suspicious_name("setup.exe"))
        self.assertTrue(suspicious_name("Movie.2020.apk"))
        self.assertTrue(suspicious_name("pass\u202eword in file"))  # bidi stripped first
        # Not flags
        self.assertFalse(suspicious_name("Compass (2020) 1080p"))
        self.assertFalse(suspicious_name("The Passenger 1975"))
        self.assertFalse(suspicious_name("Wisecrack 2021"))
        self.assertFalse(suspicious_name("Movie.2020.exes"))
        self.assertFalse(suspicious_name("Scrubs S01 720p"))
        self.assertFalse(suspicious_name("Dr.Screwball.1080p"))
        self.assertFalse(suspicious_name("Декодек 2020"))  # glued on the left
        self.assertFalse(suspicious_name("Кодексы 2020"))
        self.assertFalse(suspicious_name("Movie 2160p x265 10bit HDR DV Atmos"))
        self.assertFalse(suspicious_name("Сериал S01 WEB-DL 1080p | LostFilm, Кубик в Кубе"))


if __name__ == "__main__":
    unittest.main()
