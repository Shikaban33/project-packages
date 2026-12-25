"""Release-name parsing: resolution, source, codec, HDR / Dolby Vision, audio, seasons and episodes, CAM,
year, and Russian audio tracks (Russian tracker names). Port of ``ReleaseInfo.kt``: same rules, same results.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from dataclasses import dataclass
from enum import Enum
from typing import Protocol, Union, runtime_checkable

from ._jvm import jregex, take, trim

# ── Types ────────────────────────────────────────────────────────────────────


@runtime_checkable
class ReleaseParser(Protocol):
    """Reads a release name into a :class:`ReleaseInfo`. An app with its own naming (e.g. anime) passes its own.

    Functions that take a ``parser`` also accept a plain ``Callable[[str], ReleaseInfo]``.
    """

    def parse(self, name: str) -> ReleaseInfo: ...


ParserLike = Union[ReleaseParser, Callable[[str], "ReleaseInfo"]]  # noqa: UP007 (a runtime alias)


class _DefaultReleaseParser:
    """The built-in parser (:func:`parse`): scene and Russian tracker names of movies and TV series."""

    def parse(self, name: str) -> ReleaseInfo:
        return parse(name)

    def __repr__(self) -> str:
        return "DefaultReleaseParser"


DefaultReleaseParser = _DefaultReleaseParser()


def parser_fn(parser: ParserLike) -> Callable[[str], ReleaseInfo]:
    """The parse function of a :class:`ReleaseParser` or a plain callable."""
    parse_method = getattr(parser, "parse", None)
    if callable(parse_method):
        return parse_method
    if callable(parser):
        return parser
    raise TypeError(f"not a ReleaseParser: {parser!r}")


class Resolution(Enum):
    """Video height class of a release. ``rank`` orders them (higher = sharper)."""

    UHD = ("2160p", 4)
    FHD = ("1080p", 3)
    HD = ("720p", 2)
    SD = ("SD", 1)
    UNKNOWN = ("", 0)

    def __init__(self, label: str, rank: int) -> None:
        self.label = label
        self.rank = rank

    @classmethod
    def from_label(cls, label: str | None) -> Resolution:
        """ "1080p", "FHD", "4K", "720", "sd"... → the matching value; anything else → UNKNOWN."""
        if label is None:
            return cls.UNKNOWN
        text = trim(label).lower()
        if not text:
            return cls.UNKNOWN
        for r in cls:
            if r is not cls.UNKNOWN and (r.name.lower() == text or r.label.lower() == text):
                return r
        if text in ("2160", "4k"):
            return cls.UHD
        if text in ("1080", "1080i"):
            return cls.FHD
        if text == "720":
            return cls.HD
        if text in ("480", "480p", "576", "576p", "360p"):
            return cls.SD
        return detect_resolution(text)


class Voiceover(Enum):
    """Kind of Russian voice track; ranking prefers dubbing > multi-voice > two-voice > single-voice."""

    DUB = 4
    MVO = 3
    DVO = 2
    AVO = 1
    UNKNOWN = 0

    @property
    def rank(self) -> int:
        return self.value


class DolbyVision(Enum):
    """Dolby Vision in a release: none, with an HDR10/HLG base layer to fall back on ("DV HDR"), or DV only."""

    NONE = "NONE"
    WITH_FALLBACK = "WITH_FALLBACK"
    ONLY = "ONLY"


@dataclass(frozen=True)
class ReleaseInfo:
    """What a release name says about a torrent.

    - source: "Remux", "BluRay", "BDRip", "WEB-DL", "WEB-DLRip", "WEBRip", "HDTV", "HDRip", "DVDRip", "DVD",
      "TVRip", "CAM", "TS", "TC", "SCR" or "".
    - codec: "x265" (HEVC), "x264" (AVC), "AV1", "VP9", "XviD", "MPEG2" or "".
    - ten_bit: "10bit", "Hi10P", "Main10" named (HDR and DV imply 10-bit too, but don't set this).
    - dolby_vision / hdr10: Dolby Vision, and whether an HDR10 / HDR10+ / HLG layer is named.
    - hdr: "DV", "HDR10+", "HDR" or "".
    - audio: best audio format named ("Atmos", "TrueHD", "DTS-HD", "DTS", "DDP5.1", "DD5.1", "AC3", "AAC"...).
    - season: the one season this release is about, None if none or several.
    - episodes: episodes named (S01E02E03 → (2, 3)); empty for a whole-season pack or a movie.
    - seasons: every season covered (S01-S03 → (1, 2, 3)); empty = unknown.
    - is_cam: camera/telesync/screener source, or sound taken from one ("Звук с TS").
    - russian_audio / voiceover: a Russian audio track is named (or the name is Cyrillic and says nothing
      else), and its voiceover kind (UNKNOWN without Russian audio).
    """

    resolution: Resolution = Resolution.UNKNOWN
    source: str = ""
    codec: str = ""
    ten_bit: bool = False
    dolby_vision: DolbyVision = DolbyVision.NONE
    hdr10: bool = False
    hdr: str = ""
    audio: str = ""
    season: int | None = None
    episodes: tuple[int, ...] = ()
    seasons: tuple[int, ...] = ()
    is_pack: bool = False
    year: int | None = None
    is_cam: bool = False
    russian_audio: bool = False
    voiceover: Voiceover = Voiceover.UNKNOWN

    def __post_init__(self) -> None:
        object.__setattr__(self, "episodes", tuple(self.episodes))
        object.__setattr__(self, "seasons", tuple(self.seasons))

    @staticmethod
    def parse(name: str) -> ReleaseInfo:
        """The built-in parser (:data:`DefaultReleaseParser`)."""
        return parse(name)

    def contains(self, season: int, episode: int) -> bool:
        """See :func:`contains`."""
        return contains(self, season, episode)


def contains(info: ReleaseInfo, season: int, episode: int) -> bool:
    """Whether this release has [episode] of [season]: a single or multi-episode release naming it, or a
    pack of that season. When the name says nothing about seasons, it can't be ruled out (True).
    """
    if not info.seasons:
        return not info.episodes or episode in info.episodes
    if season not in info.seasons:
        return False
    if not info.episodes or len(info.seasons) > 1:
        return True
    return episode in info.episodes


# ── Building blocks ──────────────────────────────────────────────────────────

#: Text the parser reads of one name, path part or label (B16: long hostile names), in UTF-16 units.
MAX_NAME_CHARS = 500

# Not preceded / followed by a letter or digit (Unicode-aware).
B = r"(?<![\p{L}\p{N}])"
E = r"(?![\p{L}\p{N}])"


def word(pattern: str) -> re.Pattern[str]:
    """[pattern] as a whole word; input is lowercased by the callers."""
    return jregex(B + "(?:" + pattern + ")" + E, ignore_case=True)


# "1080p", "720i", also glued to a word: "BD1080P", "BDRip720p", "m720p" (but not to a digit).
_EXPLICIT_RES = jregex(r"(?<!\d)(2160|1080|720|576|480|360)[pi]" + E, ignore_case=True)

# Frame size "1920x1080", "1920 x 1080", "720×576".
_DIMENSIONS = jregex(B + r"(\d{3,4})\s?[x×х]\s?(\d{3,4})" + E, ignore_case=True)

# Only used when no explicit "NNNNp" / frame size is given: "UHD BDRip 1080p" is a 1080p rip.
_UHD_WORDS = word("2160|4k|uhd")
_FHD_WORDS = word("fhd|full ?hd")
_SD_WORDS = word("sd")


def _dimension_class(width: int, height: int) -> Resolution:
    if width >= 3800 or height >= 2000:
        return Resolution.UHD
    if width >= 1900 or height >= 1000:
        return Resolution.FHD
    if width >= 1200 or height >= 700:
        return Resolution.HD
    return Resolution.SD


def detect_resolution(lower: str) -> Resolution:
    """An explicit "NNNNp" or frame size wins over "UHD"/"4K"/"FHD" words; among explicit ones the highest."""
    best = Resolution.UNKNOWN
    for m in _EXPLICIT_RES.finditer(lower):
        g = m.group(1)
        if g == "2160":
            r = Resolution.UHD
        elif g == "1080":
            r = Resolution.FHD
        elif g == "720":
            r = Resolution.HD
        else:
            r = Resolution.SD
        if r.rank > best.rank:
            best = r
    for m in _DIMENSIONS.finditer(lower):
        r = _dimension_class(int(m.group(1)), int(m.group(2)))
        if r.rank > best.rank:
            best = r
    if best is not Resolution.UNKNOWN:
        return best
    if _UHD_WORDS.search(lower):
        return Resolution.UHD
    if _FHD_WORDS.search(lower):
        return Resolution.FHD
    if _SD_WORDS.search(lower):
        return Resolution.SD
    return Resolution.UNKNOWN


# A ".ts" extension after a video one ("Movie.480p.BDRip.mkv.ts") is a file name, not a telesync.
_FILE_EXT_TS = jregex(r"\.(?:mkv|mp4|avi|m4v|mov|wmv|m2ts)\.ts$")

# Sound taken from a cinema recording, in an otherwise clean release.
_CAM_SOUND = jregex(r"звук\s+с\s+(?:ts|cam|тс|экранки|camrip)" + E, ignore_case=True)

# In priority order: the first that matches names the source.
_SOURCES: list[tuple[re.Pattern[str], str]] = [
    (word("hd-?cam|cam-?rip|cam|экранка"), "CAM"),
    (word("hd-?ts|telesync|ts|ts-?rip|pdvd"), "TS"),
    (word("hd-?tc|telecine|tc"), "TC"),
    (word("dvd-?scr|bd-?scr|web-?scr|scr|screener"), "SCR"),
    (word("bd-?remux|remux"), "Remux"),
    (word("bd-?rip|br-?rip"), "BDRip"),
    (word("blu-?ray|bdmv|bd(?:25|50|66|100)"), "BluRay"),
    (word("web-?dl-?rip"), "WEB-DLRip"),
    (word("web-?dl|web"), "WEB-DL"),
    (word("web-?rip"), "WEBRip"),
    (word("hdtv(?:-?rip)?"), "HDTV"),
    (word("hd-?rip"), "HDRip"),
    (word("dvd-?rip"), "DVDRip"),
    (word("dvd(?:5|9)?|dvd-?r"), "DVD"),
    (word("tv-?rip|sat-?rip|dvb"), "TVRip"),
]
_CAM_SOURCES = frozenset({"CAM", "TS", "TC", "SCR"})

# Sources that are standard definition when the name gives no resolution.
_SD_SOURCES = frozenset({"BDRip", "WEB-DLRip", "DVDRip", "DVD", "HDRip", "TVRip"})

_CODECS: list[tuple[re.Pattern[str], str]] = [
    (word(r"x\.?265|h\.?265|hevc"), "x265"),
    (word(r"x\.?264|h\.?264|avc"), "x264"),
    (word("av1"), "AV1"),
    (word("xvid|divx"), "XviD"),
    (word("vp9"), "VP9"),
    (word(r"mpeg-?2|h\.?262"), "MPEG2"),
]

# "10bit", "10-bit", "10 bit", "10бит", "Hi10P", "Main10".
_TEN_BIT = word("10[ .-]?(?:bits?|бит)|hi10p?|main ?10")
_DV_RE = word("dv|dovi|dolby ?vision")
# An HDR layer a player without Dolby Vision can show instead ("DV HDR", "DoVi.HDR10+", "DV HLG").
_HDR_LAYER = word(r"hdr10\+|hdr10p|hdr10 ?plus|hdr10|hdr|hlg")

_HDRS: list[tuple[re.Pattern[str], str]] = [
    (word("dv|dovi|dolby ?vision"), "DV"),
    (word(r"hdr10\+|hdr10p|hdr10 ?plus"), "HDR10+"),
    (word("hdr10|hdr|hlg"), "HDR"),
]

_DDP_RE = jregex(B + r"(?:ddp|dd\+|e-?ac-?3)(?:\s?(\d)[ .](\d))?" + E, ignore_case=True)
_DD_RE = jregex(B + r"(dd|ac-?3)(?:\s?(\d)[ .](\d))?" + E, ignore_case=True)

_ATMOS_RE = word("atmos")
_TRUEHD_RE = word("true-?hd")
_DTSHD_RE = word("dts-?hd(?:[ .-]?ma)?|dts-?x|dts:x")
_DTS_RE = word("dts")
_LATER_AUDIO: list[tuple[re.Pattern[str], str]] = [
    (word(r"aac(?:\s?\d[ .]\d)?"), "AAC"),
    (word("flac"), "FLAC"),
    (word("mp3"), "MP3"),
    (word("opus"), "Opus"),
]


def _detect_audio_format(lower: str) -> str:
    if _ATMOS_RE.search(lower):
        return "Atmos"
    if _TRUEHD_RE.search(lower):
        return "TrueHD"
    if _DTSHD_RE.search(lower):
        return "DTS-HD"
    if _DTS_RE.search(lower):
        return "DTS"
    ddp = _DDP_RE.search(lower)
    if ddp is not None:
        a = ddp.group(1) or ""
        b = ddp.group(2) or ""
        return f"DDP{a}.{b}" if a else "DDP"
    dd = _DD_RE.search(lower)
    if dd is not None:
        if dd.group(1) != "dd":
            return "AC3"
        a = dd.group(2) or ""
        b = dd.group(3) or ""
        return f"DD{a}.{b}" if a else "DD"
    return next((label for regex, label in _LATER_AUDIO if regex.search(lower)), "")


_YEAR_IN_BRACKETS = jregex(r"[(\[]\s*((?:19|20)\d{2})(?!\d)")
_YEAR = jregex(B + r"((?:19|20)\d{2})" + E)


def _detect_year(lower: str) -> int | None:
    """ "(1994)" or "[2022]" first; otherwise the last bare year (scene names put it after the title)."""
    m = _YEAR_IN_BRACKETS.search(lower)
    if m is not None:
        return int(m.group(1))
    last = None
    for m in _YEAR.finditer(lower):
        last = m
    return int(last.group(1)) if last is not None else None


# ── Seasons and episodes ─────────────────────────────────────────────────────


class _EpisodeInfo:
    def __init__(self, seasons: list[int], episodes: list[int], complete: bool) -> None:
        self.seasons = seasons
        self.episodes = episodes
        self.complete = complete


# S01E02, S1E2, S01.E02, S01E02E03, S01E02-E05, S01E02-05.
_SXE = jregex(B + r"s(\d{1,3})[ .]?e(\d{1,4})((?:-?e\d{1,4}){0,40})(?:-(\d{1,4}))?" + E)
_SXE_CHAIN = jregex(r"(-?)e(\d{1,4})")

# S01E01-S05E13: from one season's episode to another's.
_SXE_CROSS = jregex(B + r"s(\d{1,2})[ .]?e(\d{1,4})\s?-\s?s(\d{1,2})[ .]?e(\d{1,4})" + E)

# 1x05, [01x01-09 из 09]; not audio channels glued to a codec ("DTS.5.1x265").
_X_NOTATION = jregex(B + r"(?<!\d[.,])(\d{1,2})x(\d{1,3})(?:\s?-\s?(\d{1,3}))?" + E)

# S01-S03, S01-03, S01-S02-S03-S04-S05.
_SEASON_RANGE = jregex(B + r"s(\d{1,2})((?:\s?-\s?s?\d{1,2}){1,40})" + E)
_NUMBER = jregex(r"\d{1,4}")

# A lone S01 / [S01].
_SEASON_TOKEN = jregex(B + r"s(\d{1,2})" + E)

# A list item must not be glued to letters/digits nor be the "5" of "5.1".
_LIST_END = r"(?![\p{L}\p{N}])(?![.,]\d)"

# A number that counts something ("10 bit", "10-bit", "12 Episodes", "10 серий"), not a season (B15, B19).
# Not when the word labels numbers after it ("Season 1-2 Episodes 1-24": "2" is a season, B21).
_NOT_A_COUNT = (
    r"(?![ .\-]*+(?:bits?|episodes?|eps?|серий|серии|серия|эпизод\p{L}*|parts?|частей|части)(?![\p{L}\p{N}])"
    r"(?![ .:]*+\d{1,4}(?:\s*+[-–]\s*+\d{1,4})?(?![\p{L}\p{N}])))"
)

# Season 1, Seasons 1-3, Season 1 to 8, Season 1 2 & 3, Seasons 1, 2, 3 (B16: at most 40 items).
_SEASON_EN = jregex(
    B
    + r"seasons?[ .:]*+(\d{1,2})"
    + E
    + r"((?:\s*+(?:-|–|to|,|&|and|\+)\s*+\d{1,2}"
    + _LIST_END
    + _NOT_A_COUNT
    + r"|\s++\d{1,2}"
    + _LIST_END
    + _NOT_A_COUNT
    + r"){0,40})",
)

# "Season 2 - 05 - Title", "Season 2 - 10 - Title", "Season 1 - 2" (file stem): an episode of that season (B20).
_SEASON_DASH_EPISODE = jregex(B + r"season[ .]?(\d{1,2}) - (\d{1,3})(?= - |\s*$)")
_LIST_ITEM = jregex(r"(-|–|to|,|&|and|\+)?\s*(\d{1,2})")

# "1 сезон", "1-3 сезоны", "2-й сезон".
_SEASON_RU_BEFORE = jregex(B + r"(\d{1,2})(?:\s*+[-–]\s*+(\d{1,2}))?\s*+(?:-?(?:й|ый|ой))?\s*+сезон")

# "Сезон 1", "Сезоны 1-3", "сезон: 2".
_SEASON_RU_AFTER = jregex(B + r"сезон\p{L}*+[:\s]*+(\d{1,2})(?:\s*+[-–]\s*+(\d{1,2}))?" + E)

# "Серия 5", "Серии 1-5", "серии: 1-8".
_EPISODE_RU_AFTER = jregex(B + r"сери[яиюй]\p{L}*+[:\s]*+(\d{1,4})(?:\s*+[-–]\s*+(\d{1,4}))?" + E)

# "5 серия", "1-5 серии", "5-я серия". A single number before plural "серий"/"серии"
# ("16 серий из 16", "33 серии из 33", "(13 серий)") is an episode COUNT, not an episode.
_EPISODE_RU_BEFORE = jregex(B + r"(\d{1,4})(?:\s*+[-–]\s*+(\d{1,4}))?\s*+(-?(?:я|й|ая))?\s*+(сери[яиюй])")


def _is_episode_count(m: re.Match[str]) -> bool:
    return not m.group(2) and not m.group(3) and m.group(4) in ("серий", "серии")


# "Episode 5", "Ep 05", "Episodes 1-5".
_EPISODE_EN = jregex(B + r"(?:episodes?|ep)[ .]?(\d{1,4})(?:\s?-\s?(\d{1,4}))?" + E)

# A lone "E05" / "E01-E03".
_EPISODE_TOKEN = jregex(B + r"e(\d{1,4})(?:\s?-\s?e?(\d{1,4}))?" + E)

_COMPLETE = word(r"complete|полн\p{L}* сезон|все сезоны|все серии")


def _span(a: int, b: int | None, max_span: int) -> list[int]:
    """a..b for a sane range, else just the numbers given."""
    if b is None or b == a:
        return [a]
    if b > a and b - a <= max_span:
        return list(range(a, b + 1))
    return sorted({a, b})


def _extend_episodes(lst: list[int], n: int, is_range: bool) -> None:
    """Adds [n] to [lst]; for a range ("E02-E05") also everything between the last one and [n]."""
    prev = lst[-1]
    if is_range and n > prev and n - prev <= 2000:
        lst.extend(range(prev + 1, n + 1))
    else:
        lst.append(n)


def _int(m: re.Match[str], group: int) -> int | None:
    value = m.group(group)
    return int(value) if value else None


def _number_list(first: int, tail: str, max_span: int) -> list[int]:
    """[first] then the "2 & 3", " to 5", ", 4" items of [tail]; "-"/"–"/"to" make a range."""
    out = [first]
    for m in _LIST_ITEM.finditer(tail):
        n = int(m.group(2))
        sep = m.group(1) or ""
        prev = out[-1]
        if sep in ("-", "–", "to") and n > prev and n - prev <= max_span:
            out.extend(range(prev + 1, n + 1))
        else:
            out.append(n)
    return sorted(set(out))


def _season_chain(first: int, tail: str) -> list[int]:
    """S01 then "-S02-S03" / "-03": each link a range from the one before."""
    out = [first]
    for m in _NUMBER.finditer(tail):
        n = int(m.group(0))
        prev = out[-1]
        if n > prev and n - prev <= 100:
            out.extend(range(prev + 1, n + 1))
        else:
            out.append(n)
    return sorted(set(out))


def _parse_episodes(lower: str) -> _EpisodeInfo:
    seasons: list[int] = []
    episodes: list[int] = []
    # a cross-season range ("S01E01-S05E13") names no single episode: a pack
    no_episodes = False

    cross = _SXE_CROSS.search(lower)
    sxe = _SXE.search(lower) if cross is None else None
    if cross is not None:
        s1 = int(cross.group(1))
        s2 = int(cross.group(3))
        if s1 == s2:
            seasons = [s1]
            episodes = _span(int(cross.group(2)), _int(cross, 4), 2000)
        else:
            seasons = _span(s1, s2, 100)
            no_episodes = True
    elif sxe is not None:
        season = int(sxe.group(1))
        lst = [int(sxe.group(2))]
        for link in _SXE_CHAIN.finditer(sxe.group(3) or ""):
            _extend_episodes(lst, int(link.group(2)), is_range=link.group(1) == "-")
        end = _int(sxe, 4)
        if end is not None:
            _extend_episodes(lst, end, is_range=True)
        seasons = [season]
        episodes = sorted(set(lst))
    else:
        m = _X_NOTATION.search(lower)
        if m is not None:
            seasons = [int(m.group(1))]
            episodes = _span(int(m.group(2)), _int(m, 3), 2000)

    if not seasons:
        m = _SEASON_RANGE.search(lower)
        if m is not None:
            seasons = _season_chain(int(m.group(1)), m.group(2))
    if not seasons:
        seasons = sorted({int(m.group(1)) for m in _SEASON_TOKEN.finditer(lower)})
    if not seasons and not episodes:
        m = _SEASON_DASH_EPISODE.search(lower)
        if m is not None:
            seasons = [int(m.group(1))]
            episodes = [int(m.group(2))]
    if not seasons:
        en = _SEASON_EN.search(lower)
        if en is not None:
            seasons = _number_list(int(en.group(1)), en.group(2) or "", 100)
        else:
            m = _SEASON_RU_BEFORE.search(lower) or _SEASON_RU_AFTER.search(lower)
            if m is not None:
                seasons = _span(int(m.group(1)), _int(m, 2), 100)
    if not episodes and not no_episodes:
        after = _EPISODE_RU_AFTER.search(lower)
        before = _EPISODE_RU_BEFORE.search(lower) if after is None else None
        if after is not None:
            found = after
        elif before is not None:
            found = None if _is_episode_count(before) else before
        else:
            found = _EPISODE_EN.search(lower) or _EPISODE_TOKEN.search(lower)
        if found is not None:
            episodes = _span(int(found.group(1)), _int(found, 2), 2000)
    return _EpisodeInfo(seasons, episodes, _COMPLETE.search(lower) is not None)


# ── Russian audio ────────────────────────────────────────────────────────────


class _AudioGuess:
    def __init__(self, russian: bool, voice: Voiceover) -> None:
        self.russian = russian
        self.voice = voice


_CYRILLIC = jregex(r"[\u0400-\u04FF]")

# Letters Ukrainian (or Belarusian) has and Russian doesn't.
_UKRAINIAN_LETTERS = jregex(r"[\u0456\u0457\u0454\u0491]")

# Subtitle languages ("Sub Rus", "Subs: Rus, Eng", "RusSub", "Субтитры: русские") are not audio.
_SUBTITLE_PHRASES = [
    jregex(
        B
        + r"(?:sub(?:s|titles?)?|суб(?:титры|т)?)\.?\s*+[:\-(]?\s*+"
        + r"(?:(?:rus|eng|ru|en|ukr|рус\p{L}*+|англ\p{L}*+|укр\p{L}*+)"
        + E
        + r"[\s,./+&]*+){1,12}",
    ),
    jregex(B + r"(?:rus|eng|ru|en|рус\p{L}*+)\s*+[-.]?\s*+sub(?:s|titles?)?" + E),
]

# Each marker means Russian audio; its voiceover kind (UNKNOWN = Russian, kind not said).
_VOICE_MARKERS: list[tuple[re.Pattern[str], Voiceover]] = [
    (word(r"дубляж|дубл|дб|дублир\p{L}*|дублированн\p{L}*|невафильм|nevafilm|sdi media"), Voiceover.DUB),
    (
        word(
            r"mvo|многоголос\p{L}*|пм|лм|lostfilm|lost film|newstudio|new studio|hdrezka(?: studio)?|rezka|"
            r"jaskier|alexfilm|baibako|tvshows|coldfilm|amedia|ideafilm|novamedia|red head sound|rhs|"
            r"пифагор|le-production|movie dubbing",
        ),
        Voiceover.MVO,
    ),
    (word(r"dvo|двухголос\p{L}*|пд|лд|кубик в кубе|kubik(?:[ .&]?(?:v|in)?[ .&]?kube)?"), Voiceover.DVO),
    (
        word(
            r"avo|одноголос\p{L}*|авторск\p{L}*|ло|ап|гаврилов\p{L}*|gavrilov|живов\p{L}*|володарск\p{L}*|"
            r"сыендук|михалев\p{L}*|сербин\p{L}*|пучков\p{L}*|гоблин\p{L}*|goblin",
        ),
        Voiceover.AVO,
    ),
    (word(r"rus|russian|рус|русск\p{L}*|профессиональн\p{L}*|любительск\p{L}*|хабар"), Voiceover.UNKNOWN),
]

# Latin words other languages use too ("Telugu Dubbed", "VO + Sub esp"): Russian only with Cyrillic in
# the name or another Russian marker, or in a Latin name that names no other language.
_WEAK_MARKERS: list[tuple[re.Pattern[str], Voiceover]] = [
    (word("dub|dubbed"), Voiceover.DUB),
    (word("vo"), Voiceover.AVO),
]

# Means a Russian track only in a Cyrillic name ("Фильм ... | iTunes" = the licensed dub).
_CYRILLIC_NAME_MARKERS: list[tuple[re.Pattern[str], Voiceover]] = [
    (word("itunes"), Voiceover.DUB),
]

# Kinozal's "ПО" (single-voice) code, only inside its code list ("ДБ, ПО (Омикрон), АП"): "по" is also a word.
# Matched only after the first "/", so a title list ("Тинки-Винки, Дипси, Ляля, По / …") never counts (B14).
_KINOZAL_PO = jregex(r"(?:^|[/,])\s*(?:\d\s*[xх]\s*)?по\s*(?=[,(/]|$)")

# Kinozal's audio slot holding only "СТ" (subtitles): "/ СТ /".
_KINOZAL_SUBS_ONLY = jregex(r"(?:^|/)\s*(?:\d\s*[xх]\s*)?ст\s*(?=/|$)")

# Ukrainian track, also counted "2xUkr".
_UKR_HINT = jregex(
    r"(?:(?<![\p{L}\p{N}])|(?<=\d[xх]))(?:ukr|укр|украинск\p{L}*|україн\p{L}*)(?![\p{L}\p{N}])",
)

# An English track named ("[EN / EN Sub]", "Original Eng"); "ru" next to it keeps the name Russian.
_ENG_HINT = word("eng|en")
_RU_WORD = word("ru")

# Other audio languages: a Latin name with one of these and a bare "Dubbed"/"VO" is not Russian.
_FOREIGN_LANGUAGE = word(
    "telugu|tamil|hindi|malayalam|kannada|bengali|punjabi|marathi|urdu|esp|spa|spanish|español|espanol|"
    "castellano|latino|lat|ita|italian|fre|french|fra|vf|vff|vfq|vostfr|ger|german|deu|por|portuguese|pt|"
    "tur|turkish|ara|arabic|chi|chinese|jpn|japanese|kor|korean|pol|polish|pl|cze|czech|cz|hun|hungarian|"
    "eng|english|ukr|ukrainian|swe|swedish|dutch|nl",
)

# Rutracker-style audio codes after "|": "| D, P, A", "| D P P2 A", Cyrillic "| А". O / Sub = original audio only.
_AUDIO_CODE = jregex(r"(d|д|[pр]\d?|l\d?|[aа]|[oо]|sub|subs)(?:\s*\(.*\))?")
_BARE_AUDIO_CODE = jregex(r"d|д|[pр]\d?|l\d?|[aа]|[oо]|sub|subs")
_WHITESPACE = jregex(r"\s+")
_ITEM_SEPARATORS = re.compile(r"[,;+/]")


def _latin_code(code: str) -> str:
    """Cyrillic look-alikes ("Д", "Р", "А", "О") as the Latin code letter."""
    return code.replace("д", "d").replace("р", "p").replace("а", "a").replace("о", "o")


def _audio_codes(item: str) -> list[str]:
    """The codes in one comma-separated item: "a (гоблин)" → [a]; "d p p2 a" → all four, only if every word
    is a code.
    """
    t = trim(item)
    if not t:
        return []
    m = _AUDIO_CODE.fullmatch(t)
    if m is not None:
        return [_latin_code(m.group(1))]
    words = _WHITESPACE.split(t)
    if len(words) > 1 and all(_BARE_AUDIO_CODE.fullmatch(w) for w in words):
        return [_latin_code(w) for w in words]
    return []


def _code_voice(code: str) -> Voiceover | None:
    if code == "d":
        return Voiceover.DUB
    if code in ("p", "l"):
        return Voiceover.MVO
    if code in ("p2", "l2"):
        return Voiceover.DVO
    if code in ("p1", "l1", "a"):
        return Voiceover.AVO
    return None


# Says "not Russian" when no Russian marker is found (in label mode, anywhere; else only after "|").
_NOT_RUSSIAN_HINT = word(r"оригинал\p{L}*|original|sub|subs|субтитр\p{L}*|ukr|укр\p{L}*|україн\p{L}*")
_LABEL_NOT_RUSSIAN = word(r"eng|english|en|ua|англ\p{L}*|o|orig")


def _guess_audio(lower: str, label_mode: bool) -> _AudioGuess:
    """Russian audio and its voiceover kind from a lowercased name. [label_mode] is for a provider's audio
    label ("Дубляж", "LostFilm", "eng"): there Cyrillic alone isn't enough when it says "original".
    """
    text = lower
    for regex in _SUBTITLE_PHRASES:
        text = regex.sub(" ", text)
    explicit = False
    voice = Voiceover.UNKNOWN

    def mark(kind: Voiceover) -> None:
        nonlocal explicit, voice
        explicit = True
        if kind.rank > voice.rank:
            voice = kind

    for regex, kind in _VOICE_MARKERS:
        if regex.search(text):
            mark(kind)
    if _LICENSE_MARKER.search(text if label_mode else _without_title(text)):
        mark(Voiceover.DUB)
    slash = text.find("/")
    after_title = "" if slash < 0 else text[slash + 1 :]
    if _KINOZAL_PO.search(after_title):
        mark(Voiceover.AVO)
    original_hint = False
    list_parts = [] if label_mode else text.split("|")[1:]
    for part in list_parts:
        for item in _ITEM_SEPARATORS.split(part):
            for code in _audio_codes(item):
                code_kind = _code_voice(code)
                if code_kind is None:
                    original_hint = True
                else:
                    mark(code_kind)
        if _NOT_RUSSIAN_HINT.search(part):
            original_hint = True
    cyrillic = _CYRILLIC.search(lower) is not None
    ukrainian = _UKR_HINT.search(text) is not None
    if not ukrainian:
        # Latin "Dub"/"VO": Russian with Cyrillic or another Russian marker, or when no other language is named
        foreign = _FOREIGN_LANGUAGE.search(text) is not None
        for regex, kind in _WEAK_MARKERS:
            if regex.search(text) and (cyrillic or explicit or not foreign):
                mark(kind)
        if cyrillic:
            for regex, kind in _CYRILLIC_NAME_MARKERS:
                if regex.search(text):
                    mark(kind)
    if label_mode and (_NOT_RUSSIAN_HINT.search(text) or _LABEL_NOT_RUSSIAN.search(text)):
        original_hint = True
    if ukrainian:
        original_hint = True
    if not label_mode:
        for_eng = _without_original_title(text)
        if _ENG_HINT.search(for_eng) and not _RU_WORD.search(for_eng):
            original_hint = True
        if _KINOZAL_SUBS_ONLY.search(text):
            original_hint = True
    if explicit:
        return _AudioGuess(True, voice)
    russian = cyrillic and not original_hint and _UKRAINIAN_LETTERS.search(lower) is None
    return _AudioGuess(russian, Voiceover.UNKNOWN)


def _without_original_title(text: str) -> str:
    """[text] without the original title of "Русское название / Original Title (2015) …" (B13): there "En" is a
    title word ("En man som heter Ove"), not an English track. Only when a Cyrillic title comes before " / ";
    the original title runs to the first "(", "[", "|" or " / ".
    """
    slash = text.find(" / ")
    if slash < 0 or not _CYRILLIC.search(text[:slash]):
        return text
    start = slash + 3
    ends = [text.find("(", start), text.find("[", start), text.find("|", start), text.find(" / ", start)]
    found = [e for e in ends if e >= 0]
    end = min(found) if found else len(text)
    return text[:start] + " " + text[end:]


# "Лицензия" = the licensed Russian dub, but also a title word ("Лицензия на убийство", B18).
_LICENSE_MARKER = word(r"лицензи\p{L}*")


def _without_title(text: str) -> str:
    """[text] without its title part: everything before the first "(", "[" or "|" (B18). A name with none of
    them has no part known to be outside the title, so it is kept whole.
    """
    found = [e for e in (text.find("("), text.find("["), text.find("|")) if e >= 0]
    if not found:
        return text
    return text[min(found) :]


_RU_LANGUAGE_CODES = frozenset({"ru", "rus", "russian", "рус", "русский", "ru-ru"})


def is_russian_audio_label(label: str) -> bool:
    """Whether one provider audio label ("rus", "Дубляж", "LostFilm") is a Russian track."""
    text = trim(take(label, MAX_NAME_CHARS)).lower()
    return text in _RU_LANGUAGE_CODES or _guess_audio(text, label_mode=True).russian


def audio_label_voiceover(label: str) -> Voiceover:
    """The Russian voiceover kind one provider audio label names (UNKNOWN when it names none)."""
    return _guess_audio(trim(take(label, MAX_NAME_CHARS)).lower(), label_mode=True).voice


# ── The parser ───────────────────────────────────────────────────────────────


def parse(name: str) -> ReleaseInfo:
    """The built-in parser (:data:`DefaultReleaseParser`)."""
    # B16: a provider name is untrusted; real names are far shorter, and the regexes stay cheap
    lower = take(name, MAX_NAME_CHARS).lower()
    cam_sound = _CAM_SOUND.search(lower) is not None
    for_source = _FILE_EXT_TS.sub(" ", _CAM_SOUND.sub(" ", lower))
    source = next((label for regex, label in _SOURCES if regex.search(for_source)), "")
    resolution = detect_resolution(lower)
    if resolution is Resolution.UNKNOWN and source in _SD_SOURCES:
        resolution = Resolution.SD
    codec = next((label for regex, label in _CODECS if regex.search(lower)), "")
    hdr = next((label for regex, label in _HDRS if regex.search(lower)), "")
    hdr_layer = _HDR_LAYER.search(lower) is not None
    if not _DV_RE.search(lower):
        dv = DolbyVision.NONE
    elif hdr_layer:
        dv = DolbyVision.WITH_FALLBACK
    else:
        dv = DolbyVision.ONLY
    episode_info = _parse_episodes(lower)
    audio = _guess_audio(lower, label_mode=False)
    return ReleaseInfo(
        resolution=resolution,
        source=source,
        codec=codec,
        hdr=hdr,
        ten_bit=_TEN_BIT.search(lower) is not None,
        dolby_vision=dv,
        hdr10=hdr_layer,
        audio=_detect_audio_format(lower),
        season=episode_info.seasons[0] if len(episode_info.seasons) == 1 else None,
        episodes=tuple(episode_info.episodes),
        seasons=tuple(episode_info.seasons),
        is_pack=episode_info.complete
        or len(episode_info.episodes) > 1
        or (bool(episode_info.seasons) and not episode_info.episodes),
        year=_detect_year(_DIMENSIONS.sub(" ", lower)),
        is_cam=cam_sound or source in _CAM_SOURCES,
        russian_audio=audio.russian,
        voiceover=audio.voice if audio.russian else Voiceover.UNKNOWN,
    )
