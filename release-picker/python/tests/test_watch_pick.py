"""Watch's pick: the video format the parser reads (10-bit, Dolby Vision, HDR layer, MPEG-2), the device's
decoders (caps_from, decodable_on), info_hash_of, and the tier rules of pick_watch_release /
pick_watch_candidates. Sizes are left unknown (0) so the size check never interferes.
Port of WatchPickTest.kt: the same inputs and expected values.
"""

import dataclasses
import unittest

from release_picker import (
    MIME_AV1,
    MIME_AVC,
    MIME_DOLBY_VISION,
    MIME_HEVC,
    MIME_VP9,
    DecoderEntry,
    DeviceCaps,
    DolbyVision,
    PickPrefs,
    ReleaseCandidate,
    ReleaseInfo,
    Resolution,
    caps_from,
    decodable_on,
    info_hash_of,
    is_software_codec_name,
    pick_watch_candidates,
    pick_watch_release,
)


def p(name: str) -> ReleaseInfo:
    return ReleaseInfo.parse(name)


NONE = DeviceCaps(
    hevc=False,
    hevc10bit=False,
    av1=False,
    vp9=False,
    dolby_vision=False,
    hdr10=False,
    h264_10bit=False,
)


def caps(base: DeviceCaps, **changes) -> DeviceCaps:
    return dataclasses.replace(base, **changes)


def dec(name: str, hardware: bool, *profiles) -> DecoderEntry:
    return DecoderEntry(name, hardware, dict(profiles))


FHD = "Movie 2020 1080p WEB-DL x264"
HD = "Movie 2020 720p WEB-DL x264"
UHD = "Movie 2020 2160p WEB-DL x264"
SD = "Movie 2020 480p WEB-DL x264"
UNKNOWN = "Movie 2020 WEB-DL x264"


def ids(lst) -> list:
    return [c.item for c in lst]


class VideoFormatTest(unittest.TestCase):
    # ── Parsing: video format ───────────────────────────────────────────────

    def test_ten_bit_spellings(self):
        for name in (
            "Movie 2020 1080p BluRay x265 10bit",
            "Movie 2020 1080p BluRay x265 10-bit",
            "Movie.2020.1080p.BluRay.Hi10P.x264",
            "Movie 2020 2160p WEB-DL HEVC Main10",
        ):
            self.assertTrue(p(name).ten_bit, name)
        self.assertFalse(p("Movie 2020 1080p BluRay x265").ten_bit)
        self.assertFalse(p("Movie 10 2020 1080p BluRay x264").ten_bit, "a 10 in the title is not a bit depth")

    def test_dolby_vision_with_and_without_an_hdr_layer(self):
        both = p("Movie 2020 2160p WEB-DL DV HDR10 HEVC")
        self.assertEqual(DolbyVision.WITH_FALLBACK, both.dolby_vision)
        self.assertTrue(both.hdr10)

        only = p("Movie 2020 2160p WEB-DL DV HEVC")
        self.assertEqual(DolbyVision.ONLY, only.dolby_vision)
        self.assertFalse(only.hdr10)

        plus = p("Movie.2020.2160p.WEB-DL.DoVi.HDR10+.H.265")
        self.assertEqual(DolbyVision.WITH_FALLBACK, plus.dolby_vision)
        self.assertTrue(plus.hdr10)

        self.assertEqual(DolbyVision.ONLY, p("Movie 2020 2160p Dolby Vision x265").dolby_vision)

    def test_rip_names_are_not_dolby_vision_or_hdr(self):
        dvd = p("Movie 2005 DVDRip XviD")
        self.assertEqual(DolbyVision.NONE, dvd.dolby_vision)
        self.assertFalse(dvd.hdr10)

        hdrip = p("Movie 2020 HDRip x264")
        self.assertFalse(hdrip.hdr10)
        self.assertEqual("", hdrip.hdr)
        self.assertEqual(DolbyVision.NONE, hdrip.dolby_vision)

        self.assertTrue(p("Movie 2020 2160p UHD BluRay HDR x265").hdr10)
        self.assertEqual(DolbyVision.NONE, p("Movie 2020 2160p UHD BluRay HDR x265").dolby_vision)

    def test_mpeg2_codec(self):
        self.assertEqual("MPEG2", p("Movie 1999 DVD9 MPEG-2 AC3").codec)
        self.assertEqual("MPEG2", p("Movie 1999 DVD MPEG2").codec)


class DeviceCapsTest(unittest.TestCase):
    # ── caps_from ───────────────────────────────────────────────────────────

    def test_software_decoders_are_ignored(self):
        result = caps_from(
            [
                dec("c2.android.hevc.decoder", False, (MIME_HEVC, {0x1, 0x2, 0x1000})),
                dec("c2.android.av1.decoder", False, (MIME_AV1, {0x1, 0x1000})),
                dec("c2.android.vp9.decoder", False, (MIME_VP9, {0x1})),
                dec("OMX.google.h264.decoder", False, (MIME_AVC, {0x10})),
            ],
        )
        self.assertEqual(NONE, result)
        self.assertEqual(NONE, caps_from([]))

    def test_hardware_profiles_become_caps(self):
        # HEVC Main only: plays 8-bit HEVC, nothing else
        main = caps_from([dec("c2.qti.hevc.decoder", True, (MIME_HEVC, {0x1}))])
        self.assertEqual(caps(NONE, hevc=True), main)

        # Main10 → 10-bit, but not HDR10
        main10 = caps_from([dec("c2.qti.hevc.decoder", True, (MIME_HEVC, {0x1, 0x2}))])
        self.assertEqual(caps(NONE, hevc=True, hevc10bit=True), main10)

        # the HDR10 profile → hdr10 (and 10-bit)
        hdr = caps_from([dec("c2.qti.hevc.decoder", True, (MIME_HEVC, {0x1, 0x1000}))])
        self.assertEqual(caps(NONE, hevc=True, hevc10bit=True, hdr10=True), hdr)

        # a Dolby Vision MIME type → dolby_vision, whatever its profiles
        dv = caps_from([dec("c2.qti.dv.decoder", True, (MIME_DOLBY_VISION, set()))])
        self.assertEqual(caps(NONE, dolby_vision=True), dv)

        # AVC High 10 → h264_10bit; plain High (0x8) doesn't
        self.assertTrue(caps_from([dec("c2.x.avc.decoder", True, (MIME_AVC, {0x8, 0x10}))]).h264_10bit)
        self.assertFalse(caps_from([dec("c2.x.avc.decoder", True, (MIME_AVC, {0x1, 0x8}))]).h264_10bit)

        av1_vp9 = caps_from([dec("c2.x.av1", True, (MIME_AV1, {0x1})), dec("c2.x.vp9", True, (MIME_VP9, {0x1}))])
        self.assertEqual(caps(NONE, av1=True, vp9=True), av1_vp9)
        self.assertTrue(
            caps_from([dec("c2.x.av1", True, (MIME_AV1, {0x1000}))]).hdr10,
            "an AV1 HDR10 profile counts as hdr10",
        )

    def test_software_codec_name_prefixes(self):
        for name in (
            "OMX.google.hevc.decoder",
            "c2.android.av1.decoder",
            "OMX.ffmpeg.h264.decoder",
            "c2.ffmpeg.vp9.decoder",
        ):
            self.assertTrue(is_software_codec_name(name), name)
            self.assertTrue(is_software_codec_name(name.upper()), f"case doesn't matter: {name}")
        for name in ("c2.qti.hevc.decoder", "OMX.Exynos.avc.dec", "c2.mtk.av1.decoder", "", "google.c2.android.x"):
            self.assertFalse(is_software_codec_name(name), name)

    # ── decodable_on ────────────────────────────────────────────────────────

    def test_what_a_device_can_play(self):
        hevc8 = caps(NONE, hevc=True)
        self.assertFalse(decodable_on(p("Movie 2020 1080p BluRay x265 10bit"), hevc8))
        self.assertTrue(decodable_on(p("Movie 2020 720p BluRay x265 10bit"), hevc8), "720p goes in software")
        self.assertTrue(decodable_on(p("Movie 2020 1080p BluRay x265 10bit"), caps(hevc8, hevc10bit=True)))
        self.assertTrue(decodable_on(p("Movie 2020 1080p BluRay x265"), hevc8))
        self.assertFalse(decodable_on(p("Movie 2020 1080p BluRay x265"), NONE))
        self.assertFalse(decodable_on(p("Movie 2020 2160p WEB-DL HDR x265"), hevc8), "HDR needs the 10-bit decoder")

        # Dolby Vision alone needs a DV decoder at any resolution; with an HDR layer it doesn't
        no_dv = caps(DeviceCaps.ANY, dolby_vision=False)
        self.assertFalse(decodable_on(p("Movie 2020 720p WEB-DL DV HEVC"), no_dv))
        self.assertTrue(decodable_on(p("Movie 2020 720p WEB-DL DV HEVC"), DeviceCaps.ANY))
        self.assertTrue(decodable_on(p("Movie 2020 2160p WEB-DL DV HDR10 HEVC"), no_dv))

        self.assertFalse(decodable_on(p("Movie 2020 2160p WEB-DL AV1"), caps(DeviceCaps.ANY, av1=False)))
        self.assertTrue(decodable_on(p("Movie 2020 2160p WEB-DL AV1"), DeviceCaps.ANY))
        self.assertFalse(decodable_on(p("Movie 2020 1080p WEB-DL VP9"), NONE))
        self.assertFalse(decodable_on(p("Movie 2020 1080p BluRay Hi10P x264"), caps(DeviceCaps.ANY, h264_10bit=False)))
        self.assertTrue(decodable_on(p("Movie 2020 1080p BluRay x264"), NONE))

        self.assertTrue(decodable_on(p("Movie 2020 1080p BluRay"), NONE), "an unknown codec is allowed")
        self.assertTrue(decodable_on(p("Movie 2020 2160p"), NONE))
        self.assertTrue(decodable_on(p("Movie 2005 DVDRip XviD"), NONE))


class InfoHashTest(unittest.TestCase):
    def test_info_hash_from_a_magnet(self):
        hex_hash = "0123456789ABCDEF0123456789abcdef01234567"
        self.assertEqual(hex_hash.lower(), info_hash_of(f"magnet:?xt=urn:btih:{hex_hash}&dn=Some+Name"))
        self.assertEqual(hex_hash.lower(), info_hash_of(f"magnet:?dn=x&xt=URN:BTIH:{hex_hash}"))
        # base32 (32 characters) of the bytes 00 01 02 … 13
        base32 = "AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQT"
        expected = "000102030405060708090a0b0c0d0e0f10111213"
        self.assertEqual(expected, info_hash_of(f"magnet:?xt=urn:btih:{base32}&tr=udp://x"))
        self.assertEqual(expected, info_hash_of(f"magnet:?xt=urn:btih:{base32.lower()}"))
        self.assertEqual("f" * 40, info_hash_of("magnet:?xt=urn:btih:" + "7" * 32))

    def test_malformed_magnets_have_no_info_hash(self):
        self.assertIsNone(info_hash_of(""))
        self.assertIsNone(info_hash_of("magnet:?dn=no+hash"))
        self.assertIsNone(info_hash_of("magnet:?xt=urn:btih:abc123"))
        self.assertIsNone(info_hash_of("magnet:?xt=urn:btih:" + "g" * 40), "40 characters that aren't hex")
        self.assertIsNone(info_hash_of("magnet:?xt=urn:btih:" + "1" * 32), "32 characters that aren't base32")
        self.assertIsNone(info_hash_of("magnet:?xt=urn:btih:" + "a" * 41), "41 hex characters")
        self.assertIsNone(info_hash_of("magnet:?xt=urn:btmh:1220" + "a" * 64), "a v2 hash only")


class WatchPickTest(unittest.TestCase):
    def setUp(self):
        self.counter = 0

    def c(
        self,
        name: str,
        seeders: int,
        leechers: int = 0,
        trusted: bool = False,
        id: str | None = None,  # noqa: A002
        key: str | None = None,
        magnet: str = "",
        file_name: str = "",
    ) -> ReleaseCandidate:
        if id is None:  # Kotlin's default "id${++counter}"
            self.counter += 1
            id = f"id{self.counter}"  # noqa: A001
        return ReleaseCandidate(
            id,
            name,
            id if key is None else key,
            magnet,
            seeders=seeders,
            leechers=leechers,
            trusted=trusted,
            file_name=file_name,
        )

    def pick(self, *lst):
        result = pick_watch_release(list(lst))
        return None if result is None else result.item

    def test_the_names_used_here_parse_as_expected(self):
        self.assertEqual(Resolution.FHD, p(FHD).resolution)
        self.assertEqual(Resolution.HD, p(HD).resolution)
        self.assertEqual(Resolution.UHD, p(UHD).resolution)
        self.assertEqual(Resolution.SD, p(SD).resolution)
        self.assertEqual(Resolution.UNKNOWN, p(UNKNOWN).resolution)

    # ── pick_watch_release: tiers ───────────────────────────────────────────

    def test_preferred_resolution_wins_over_better_seeded_others(self):
        c = self.c
        self.assertEqual("a", self.pick(c(HD, 500, id="b"), c(UHD, 900, id="c"), c(FHD, 20, id="a")))
        self.assertEqual("a", self.pick(c(HD, 500, id="b"), c(FHD, 10, id="a")), "10 seeders is not weak")
        self.assertIsNone(pick_watch_release([]))

    def test_weak_1080p_loses_to_720p_with_three_times_its_seeders(self):
        c = self.c
        self.assertEqual("b", self.pick(c(FHD, 9, id="a"), c(HD, 27, id="b")))
        self.assertEqual("a", self.pick(c(FHD, 9, id="a"), c(HD, 26, id="b")), "2.9× is not enough")
        self.assertEqual("b", self.pick(c(FHD, 5, id="a"), c(HD, 15, id="b")))
        self.assertEqual("a", self.pick(c(FHD, 5, id="a"), c(HD, 14, id="b")))

    def test_step_720p_comes_before_4k(self):
        c = self.c
        self.assertEqual("b", self.pick(c(UHD, 500, id="c"), c(HD, 10, id="b")), "no 1080p: 720p before 4K")
        # weak 1080p: 720p qualifies first, even when 4K has more
        self.assertEqual("b", self.pick(c(FHD, 3, id="a"), c(UHD, 100, id="c"), c(HD, 9, id="b")))
        # 720p doesn't qualify, 4K does
        self.assertEqual("c", self.pick(c(FHD, 3, id="a"), c(UHD, 100, id="c"), c(HD, 5, id="b")))

    def test_below_one_step_down_only_when_nothing_else(self):
        c = self.c
        self.assertEqual("b", self.pick(c(SD, 1000, id="d"), c(HD, 5, id="b")))
        self.assertEqual("a", self.pick(c(SD, 1000, id="d"), c(FHD, 2, id="a")), "SD never beats a weak 1080p")
        self.assertEqual("c", self.pick(c(SD, 1000, id="d"), c(UHD, 5, id="c")), "4K before SD")
        self.assertEqual("d", self.pick(c(SD, 7, id="d")))
        self.assertEqual(
            "d",
            self.pick(c(UNKNOWN, 1000, id="u"), c(SD, 7, id="d")),
            "a known resolution before an unknown one",
        )
        self.assertEqual("u", self.pick(c(UNKNOWN, 3, id="u")))

    def test_trusted_close_enough_wins(self):
        c = self.c
        self.assertEqual("t", self.pick(c(FHD, 100, id="a"), c(FHD, 70, trusted=True, id="t")), "70 %")
        self.assertEqual("a", self.pick(c(FHD, 100, id="a"), c(FHD, 69, trusted=True, id="t")), "under 70 %")
        self.assertEqual("t", self.pick(c(FHD, 6, id="a"), c(FHD, 5, trusted=True, id="t")), "5 seeders at least")
        self.assertEqual(
            "a",
            self.pick(c(FHD, 5, id="a"), c(FHD, 4, trusted=True, id="t")),
            "4 seeders is too few to trust",
        )
        # among the close trusted ones, the most seeded
        self.assertEqual(
            "t2",
            self.pick(c(FHD, 100, id="a"), c(FHD, 75, trusted=True, id="t1"), c(FHD, 90, trusted=True, id="t2")),
        )

    def test_leechers_then_ranked_order_break_ties(self):
        c = self.c
        self.assertEqual("b", self.pick(c(FHD, 50, leechers=3, id="a"), c(FHD, 50, leechers=9, id="b")))
        self.assertEqual(
            "a",
            self.pick(c(FHD, 50, leechers=3, id="a"), c(FHD, 50, leechers=3, id="b")),
            "the earlier in ranked",
        )

    def test_zero_seeders_count_only_when_nothing_is_seeded(self):
        c = self.c
        self.assertEqual("b", self.pick(c(FHD, 0, id="a"), c(HD, 1, id="b")))
        self.assertEqual(
            "a",
            self.pick(c(HD, 0, id="b"), c(FHD, 0, id="a")),
            "all at 0: the preferred resolution stays",
        )

    def test_single_episode_counts_double_when_an_episode_is_asked(self):
        pack = self.c("Show S01 1080p WEB-DL x264", 100, id="pack")
        single = self.c("Show S01E03 1080p WEB-DL x264", 60, id="single")
        self.assertEqual("single", pick_watch_release([pack, single], season=1, episode=3).item)
        fewer = dataclasses.replace(single, seeders=49)
        self.assertEqual("pack", pick_watch_release([pack, fewer], season=1, episode=3).item)

    # ── pick_watch_candidates ───────────────────────────────────────────────

    def test_first_candidate_is_the_pick(self):
        c = self.c
        lists = [
            [c(HD, 500), c(UHD, 900), c(FHD, 20)],
            [c(FHD, 9), c(HD, 27), c(SD, 4)],
            [c(FHD, 100), c(FHD, 70, trusted=True), c(UNKNOWN, 5)],
            [c(SD, 1)],
        ]
        for lst in lists:
            self.assertEqual(pick_watch_release(lst), pick_watch_candidates(lst)[0])
            single = pick_watch_candidates(lst, max_count=1)
            self.assertEqual(1, len(single))
            self.assertEqual(pick_watch_release(lst), single[0])
        self.assertEqual([], pick_watch_candidates([]))

    def test_order_across_tiers(self):
        c = self.c
        lst = [
            c(UNKNOWN, 400, id="u"),
            c(SD, 300, id="d"),
            c(UHD, 200, id="c"),
            c(HD, 100, id="b"),
            c(FHD, 30, id="a2"),
            c(FHD, 50, id="a1"),
        ]
        self.assertEqual(["a1", "a2", "b", "c", "d", "u"], ids(pick_watch_candidates(lst, max_count=10)))
        # a weak 1080p: 720p first, then the tiers in their usual order
        weak = [c(UHD, 200, id="c"), c(FHD, 3, id="a"), c(HD, 100, id="b"), c(SD, 300, id="d")]
        self.assertEqual(["b", "a", "c", "d"], ids(pick_watch_candidates(weak, max_count=10)))

    def test_max_is_respected(self):
        lst = [self.c(FHD, 100 - i, id=f"r{i}") for i in range(1, 9)]
        self.assertEqual(["r1", "r2", "r3"], ids(pick_watch_candidates(lst)))
        self.assertEqual(5, len(pick_watch_candidates(lst, max_count=5)))
        self.assertEqual(8, len(pick_watch_candidates(lst, max_count=50)))
        self.assertEqual([], pick_watch_candidates(lst, max_count=0))

    def test_the_same_torrent_is_listed_once(self):
        c = self.c
        lst = [c(FHD, 90, id="a", key="k1"), c(FHD, 80, id="a-again", key="k1"), c(FHD, 70, id="b", key="k2")]
        self.assertEqual(["a", "b"], ids(pick_watch_candidates(lst, max_count=10)))

    def test_skipped_releases_are_left_out_unless_nothing_else_is_left(self):
        c = self.c
        a = c(FHD, 90, id="a", key="ka")
        b = c(FHD, 80, id="b", key="kb")
        self.assertEqual(["b"], ids(pick_watch_candidates([a, b], skip={"ka"})))
        self.assertEqual(
            ["b"],
            ids(pick_watch_candidates([a, b], skip={" ka "})),
            "skip entries are trimmed and lower-cased",
        )
        self.assertEqual(["a"], ids(pick_watch_candidates([a], skip={"ka"})), "the only one is still offered")
        self.assertEqual(["a", "b"], ids(pick_watch_candidates([a, b], skip={"ka", "kb"})))
        self.assertEqual("b", pick_watch_release([a, b], skip={"ka"}).item)

        # by the magnet's info hash (base32 in the magnet, hex in the skip set)
        m = c(FHD, 90, id="m", magnet="magnet:?xt=urn:btih:AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQT")
        self.assertEqual(
            ["b"],
            ids(pick_watch_candidates([m, b], skip={"000102030405060708090a0b0c0d0e0f10111213"})),
        )

    def test_what_the_device_cant_decode_is_left_out_unless_nothing_else_is_left(self):
        c = self.c
        no_10bit = caps(DeviceCaps.ANY, hevc10bit=False)
        deep = c("Movie 2020 1080p BluRay x265 10bit", 500, id="deep")
        plain = c(FHD, 20, id="plain")
        self.assertEqual(["plain"], ids(pick_watch_candidates([deep, plain], caps=no_10bit)))
        self.assertEqual(["deep", "plain"], ids(pick_watch_candidates([deep, plain])))
        self.assertEqual(
            ["deep"],
            ids(pick_watch_candidates([deep], caps=no_10bit)),
            "only undecodable ones: still offered",
        )
        # undecodable and not skipped comes back before a skipped one does
        plain_kp = dataclasses.replace(plain, key="kp")
        self.assertEqual(["deep"], ids(pick_watch_candidates([deep, plain_kp], caps=no_10bit, skip={"kp"})))
        # the codec named only by the file inside the torrent counts too
        by_file = c("Movie 2020 1080p", 500, id="file", file_name="Movie.2020.1080p.x265.10bit.mkv")
        self.assertEqual(["plain"], ids(pick_watch_candidates([by_file, plain], caps=no_10bit)))

    def test_with_no_safe_candidate_the_ranked_order_stands(self):
        c = self.c
        cam1 = c("Movie 2020 720p CAMRip", 5, id="cam1")
        cam2 = c("Movie 2020 1080p CAMRip", 900, id="cam2")
        self.assertTrue(p(cam1.name).is_cam and p(cam2.name).is_cam)
        self.assertEqual(["cam1", "cam2"], ids(pick_watch_candidates([cam1, cam2])))
        self.assertEqual("cam1", pick_watch_release([cam1, cam2]).item)
        self.assertEqual(["cam2"], ids(pick_watch_candidates([cam1, cam2], skip={cam1.key})))
        # one safe release beats any number of unsafe ones
        safe = c(SD, 1, id="safe")
        self.assertEqual(["safe"], ids(pick_watch_candidates([cam1, cam2, safe])))
        # with CAM allowed they are candidates like any other
        self.assertEqual("cam2", pick_watch_release([cam1, cam2], PickPrefs(hide_cam=False)).item)


if __name__ == "__main__":
    unittest.main()
