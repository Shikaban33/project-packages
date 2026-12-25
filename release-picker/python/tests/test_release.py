"""Release-name parsing and Russian audio detection (release_info.py), file episodes (episode_files.py).
Port of ReleaseTest.kt: the same inputs and expected values.
"""

import unittest

from release_picker import ReleaseInfo, Resolution, Voiceover, file_episode


def p(name: str) -> ReleaseInfo:
    return ReleaseInfo.parse(name)


class ReleaseTest(unittest.TestCase):
    # ── International scene names ────────────────────────────────────────────

    def test_scene_episode_with_everything(self):
        r = p("Severance.S01E01.PROPER.MULTI.2160p.DV.HDR10P.WEBRip.DDP5.1.Atmos.x265-ESPER")
        self.assertEqual(Resolution.UHD, r.resolution)
        self.assertEqual("WEBRip", r.source)
        self.assertEqual("x265", r.codec)
        self.assertEqual("DV", r.hdr)
        self.assertEqual("Atmos", r.audio)
        self.assertEqual(1, r.season)
        self.assertEqual((1,), r.episodes)
        self.assertEqual((1,), r.seasons)
        self.assertFalse(r.is_pack)
        self.assertIsNone(r.year)
        self.assertFalse(r.is_cam)
        self.assertFalse(r.russian_audio)
        self.assertEqual(Voiceover.UNKNOWN, r.voiceover)

    def test_scene_season_pack(self):
        r = p("Severance S01 1080p ATVP WEB-DL DDP5.1 H.264-NTb")
        self.assertEqual(Resolution.FHD, r.resolution)
        self.assertEqual("WEB-DL", r.source)
        self.assertEqual("x264", r.codec)
        self.assertEqual("DDP5.1", r.audio)
        self.assertEqual(1, r.season)
        self.assertEqual((), r.episodes)
        self.assertTrue(r.is_pack)
        self.assertFalse(r.russian_audio)

    def test_double_episode(self):
        r = p("The.Office.US.S02E03E04.720p.HDTV.x264")
        self.assertEqual(Resolution.HD, r.resolution)
        self.assertEqual("HDTV", r.source)
        self.assertEqual("x264", r.codec)
        self.assertEqual(2, r.season)
        self.assertEqual((3, 4), r.episodes)
        self.assertTrue(r.contains(2, 4))
        self.assertFalse(r.contains(2, 5))
        self.assertFalse(r.russian_audio)  # "US" is not "RUS"

    def test_episode_ranges(self):
        self.assertEqual((2, 3, 4, 5), p("Show.S01E02-E05.1080p").episodes)
        self.assertEqual(tuple(range(1, 10)), p("Show S01E01-09 1080p").episodes)
        short = p("Show S1E2 720p")
        self.assertEqual(1, short.season)
        self.assertEqual((2,), short.episodes)
        self.assertEqual((5,), p("Show.S03.E05.720p").episodes)

    def test_multi_season_complete_pack(self):
        r = p("Game of Thrones Season 1-8 Complete 1080p BluRay")
        self.assertEqual(Resolution.FHD, r.resolution)
        self.assertEqual("BluRay", r.source)
        self.assertEqual(tuple(range(1, 9)), r.seasons)
        self.assertIsNone(r.season)
        self.assertEqual((), r.episodes)
        self.assertTrue(r.is_pack)
        self.assertTrue(r.contains(3, 5))
        self.assertFalse(r.contains(9, 1))
        self.assertIsNone(r.year)

    def test_x_notation(self):
        r = p("Breaking.Bad.1x05.HDTV")
        self.assertEqual(1, r.season)
        self.assertEqual((5,), r.episodes)
        self.assertEqual("HDTV", r.source)
        self.assertEqual(Resolution.UNKNOWN, r.resolution)
        self.assertFalse(r.is_pack)

    def test_season_words_and_ranges(self):
        self.assertEqual((2,), p("Show.Season.2.720p").seasons)
        self.assertEqual((1, 2, 3), p("Show S01-S03 1080p").seasons)
        self.assertEqual((4,), p("Сериал / Show (Сезон 4) 2021").seasons)
        self.assertEqual((1,), p("Сериал / Show (1 сезон) 2021").seasons)
        self.assertEqual((1, 2, 3), p("Сериал / Show 1-3 сезоны (2018-2021)").seasons)
        ru = p("Сериал / Show (Сезон 1, Серии 1-5 из 10) 2020")
        self.assertEqual((1,), ru.seasons)
        self.assertEqual((1, 2, 3, 4, 5), ru.episodes)
        self.assertTrue(ru.is_pack)
        self.assertEqual((7,), p("Сериал / Show (2 сезон 7 серия) 2020").episodes)

    def test_complete_without_season_is_a_pack_that_may_hold_anything(self):
        r = p("Show.Complete.Series.1080p.BluRay.x265")
        self.assertTrue(r.is_pack)
        self.assertEqual((), r.seasons)
        self.assertTrue(r.contains(3, 4))

    def test_movie_remux(self):
        r = p("The Matrix 1999 2160p UHD BluRay REMUX HDR HEVC Atmos-FGT")
        self.assertEqual(Resolution.UHD, r.resolution)
        self.assertEqual("Remux", r.source)
        self.assertEqual("HDR", r.hdr)
        self.assertEqual("x265", r.codec)
        self.assertEqual("Atmos", r.audio)
        self.assertEqual(1999, r.year)
        self.assertFalse(r.is_pack)
        self.assertEqual((), r.seasons)
        self.assertTrue(r.contains(1, 1))  # a movie can't be ruled out by seasons

    def test_cam_sources(self):
        cam = p("Dune.Part.Two.2024.1080p.CAMRip")
        self.assertTrue(cam.is_cam)
        self.assertEqual("CAM", cam.source)
        self.assertEqual(2024, cam.year)
        self.assertFalse(cam.russian_audio)
        self.assertTrue(p("Movie.2024.HDTS.x264").is_cam)
        self.assertTrue(p("Movie 2024 TeleSync").is_cam)
        self.assertTrue(p("Movie.2024.TC.XviD").is_cam)
        self.assertTrue(p("Movie.2024.DVDScr.XviD").is_cam)
        self.assertTrue(p("Movie 2024 Screener").is_cam)
        sound = p("Фильм / Movie (2024) WEB-DL 1080p | Звук с TS")
        self.assertTrue(sound.is_cam)
        self.assertEqual("WEB-DL", sound.source)
        self.assertFalse(p("Movie.2024.1080p.WEB-DL.DTS").is_cam)  # DTS is not TS
        self.assertFalse(p("Some.Show.S01E01.1080p.WEB-DL").is_cam)

    def test_sd_fallback_only_without_resolution(self):
        self.assertEqual(Resolution.SD, p("Movie (2001) BDRip").resolution)
        self.assertEqual(Resolution.FHD, p("Movie (2001) BDRip 1080p").resolution)
        self.assertEqual(Resolution.SD, p("Movie (2001) DVDRip").resolution)
        self.assertEqual(Resolution.SD, p("Movie.2001.480p.WEB-DL").resolution)
        self.assertEqual(Resolution.FHD, p("Movie.2001.1920x800.BluRay").resolution)
        self.assertEqual(Resolution.UHD, p("Movie 2001 4K").resolution)

    def test_years(self):
        self.assertEqual(2017, p("Blade.Runner.2049.2017.1080p.BluRay").year)
        self.assertEqual(2017, p("Бегущий по лезвию 2049 / Blade Runner 2049 (2017) BDRip").year)
        self.assertIsNone(p("Movie.1080p.WEB-DL").year)

    # ── Russian tracker names ────────────────────────────────────────────────

    def test_rutracker_movie_with_audio_codes(self):
        r = p("Побег из Шоушенка / The Shawshank Redemption (1994) BDRip 1080p | D, P, A")
        self.assertEqual(Resolution.FHD, r.resolution)
        self.assertEqual("BDRip", r.source)
        self.assertEqual(1994, r.year)
        self.assertTrue(r.russian_audio)
        self.assertEqual(Voiceover.DUB, r.voiceover)
        self.assertFalse(r.is_pack)
        self.assertEqual((), r.seasons)

    def test_russian_season_pack_by_studio(self):
        r = p("Разделение / Severance [S01] (2022) WEB-DL 1080p | LostFilm")
        self.assertEqual(1, r.season)
        self.assertTrue(r.is_pack)
        self.assertEqual(2022, r.year)
        self.assertEqual("WEB-DL", r.source)
        self.assertTrue(r.russian_audio)
        self.assertEqual(Voiceover.MVO, r.voiceover)

    def test_russian_episode_range_of_total(self):
        r = p("Разделение / Severance [01x01-09 из 09] (2022) WEB-DLRip | NewStudio")
        self.assertEqual(1, r.season)
        self.assertEqual(tuple(range(1, 10)), r.episodes)
        self.assertTrue(r.is_pack)
        self.assertEqual(Resolution.SD, r.resolution)
        self.assertEqual("WEB-DLRip", r.source)
        self.assertEqual(2022, r.year)
        self.assertEqual(Voiceover.MVO, r.voiceover)
        self.assertTrue(r.contains(1, 9))
        self.assertFalse(r.contains(1, 10))
        self.assertFalse(r.contains(2, 1))

    def test_latin_name_with_rus_tag(self):
        r = p("Severance.S02.1080p.ATVP.WEB-DL.Rus.Eng.HDRezka.Studio")
        self.assertEqual(2, r.season)
        self.assertTrue(r.is_pack)
        self.assertTrue(r.russian_audio)
        self.assertEqual(Voiceover.MVO, r.voiceover)

    def test_dubbed_uhd(self):
        r = p("Дюна: Часть вторая / Dune: Part Two (2024) WEB-DL 2160p HDR | Дубляж")
        self.assertEqual(Resolution.UHD, r.resolution)
        self.assertEqual("HDR", r.hdr)
        self.assertEqual(2024, r.year)
        self.assertEqual(Voiceover.DUB, r.voiceover)
        self.assertTrue(r.russian_audio)

    def test_cyrillic_alone_is_russian_with_unknown_voice(self):
        r = p("Оппенгеймер (2023) TS")
        self.assertTrue(r.is_cam)
        self.assertEqual("TS", r.source)
        self.assertEqual(2023, r.year)
        self.assertTrue(r.russian_audio)
        self.assertEqual(Voiceover.UNKNOWN, r.voiceover)

    def test_multi_season_russian(self):
        r = p("Сериал / Show [S01-03] (2019-2023) WEB-DL 720p | MVO (Jaskier)")
        self.assertEqual((1, 2, 3), r.seasons)
        self.assertIsNone(r.season)
        self.assertTrue(r.is_pack)
        self.assertEqual(Resolution.HD, r.resolution)
        self.assertEqual(2019, r.year)
        self.assertEqual(Voiceover.MVO, r.voiceover)

    def test_author_and_two_voice(self):
        avo = p("Movie (2020) DVDRip | AVO (Гаврилов)")
        self.assertEqual(Voiceover.AVO, avo.voiceover)
        self.assertEqual(Resolution.SD, avo.resolution)
        self.assertEqual(2020, avo.year)
        dvo = p("Movie 2020 1080p WEB-DL DVO Кубик в Кубе")
        self.assertEqual(Voiceover.DVO, dvo.voiceover)
        self.assertEqual(Resolution.FHD, dvo.resolution)
        self.assertEqual(Voiceover.DVO, p("Show.S01E01.1080p.Kubik.v.Kube").voiceover)
        self.assertEqual(Voiceover.AVO, p("Movie.1994.BDRip.VO").voiceover)
        self.assertEqual(Voiceover.AVO, p("Movie 1994 Сыендук").voiceover)

    def test_voice_words_and_codes(self):
        self.assertEqual(Voiceover.MVO, p("Movie (2020) | Профессиональный (многоголосый)").voiceover)
        self.assertEqual(Voiceover.DUB, p("Movie (2020) | Профессиональный (дублированный)").voiceover)
        self.assertEqual(Voiceover.DVO, p("Movie (2020) | Двухголосый закадровый").voiceover)
        self.assertEqual(Voiceover.AVO, p("Movie (2020) | Одноголосый").voiceover)
        self.assertEqual(Voiceover.MVO, p("Movie (2020) BDRip | P, A").voiceover)
        self.assertEqual(Voiceover.DVO, p("Movie (2020) BDRip | P2").voiceover)
        self.assertEqual(Voiceover.MVO, p("Movie (2020) | ПМ").voiceover)
        self.assertEqual(Voiceover.DVO, p("Movie (2020) | ПД").voiceover)
        self.assertEqual(Voiceover.UNKNOWN, p("Movie.2020.1080p.Rus").voiceover)
        self.assertTrue(p("Movie.2020.1080p.Rus").russian_audio)
        self.assertTrue(p("Movie.2020.1080p.Russian").russian_audio)
        self.assertEqual(Voiceover.DUB, p("Movie.2020.1080p.Dub").voiceover)

    def test_russian_audio_negatives(self):
        self.assertFalse(p("Rush.2013.1080p.BluRay.x264").russian_audio)  # "Rus" only as a word
        self.assertFalse(p("Brussels.2020.1080p").russian_audio)
        self.assertFalse(p("Movie.2020.1080p.WEB-DL.Sub.Rus").russian_audio)  # subtitles, not audio
        self.assertFalse(p("Movie.2020.1080p.RusSub").russian_audio)
        self.assertFalse(p("Фильм / Movie (2020) BDRip | Original + Sub").russian_audio)
        self.assertFalse(p("Фильм / Movie (2020) BDRip | O").russian_audio)
        self.assertFalse(p("Фільм (2020) | UKR").russian_audio)  # Ukrainian release
        self.assertFalse(p("Movie.2020.MULTI.1080p").russian_audio)
        self.assertTrue(p("Фильм / Movie (2020) BDRip | Rus, Sub").russian_audio)
        self.assertTrue(p("Английский пациент / The English Patient (1996) BDRip").russian_audio)

    # ── contains ─────────────────────────────────────────────────────────────

    def test_contains_rules(self):
        single = p("Show.S02E05.1080p")
        self.assertTrue(single.contains(2, 5))
        self.assertFalse(single.contains(2, 6))
        self.assertFalse(single.contains(1, 5))
        pack = p("Show.S02.1080p")
        self.assertTrue(pack.contains(2, 99))
        self.assertFalse(pack.contains(3, 1))
        self.assertTrue(p("Movie.2020.1080p").contains(1, 1))
        self.assertTrue(p("Сериал (Серии 1-5)").contains(4, 3))
        self.assertFalse(p("Сериал (Серии 1-5)").contains(4, 6))

    # ── Resolution.from_label ────────────────────────────────────────────────

    def test_resolution_from_label(self):
        self.assertEqual(Resolution.FHD, Resolution.from_label("1080p"))
        self.assertEqual(Resolution.FHD, Resolution.from_label("FHD"))
        self.assertEqual(Resolution.UHD, Resolution.from_label("2160p"))
        self.assertEqual(Resolution.UHD, Resolution.from_label("4K"))
        self.assertEqual(Resolution.HD, Resolution.from_label("720"))
        self.assertEqual(Resolution.SD, Resolution.from_label("SD"))
        self.assertEqual(Resolution.SD, Resolution.from_label("480p"))
        self.assertEqual(Resolution.UNKNOWN, Resolution.from_label(""))
        self.assertEqual(Resolution.UNKNOWN, Resolution.from_label(None))
        self.assertEqual(Resolution.UNKNOWN, Resolution.from_label("best"))

    def test_file_episode_parsing(self):
        self.assertEqual((1, (5,)), file_episode("Severance.S01E05.mkv"))
        self.assertEqual((2, (3,)), file_episode("Show/Season 2/03 - Title.mkv"))
        self.assertEqual((None, (5,)), file_episode("Show/E05.mkv"))
        self.assertEqual((1, (2,)), file_episode("Breaking.Bad.1x02.avi"))


if __name__ == "__main__":
    unittest.main()
