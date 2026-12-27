"""Release groups ("[Group] Show - 05", "Show S01E05 ... H.264-GROUP") and "the same release in other
qualities": the group of a name, the show's title as the name writes it, a variant key that ignores quality,
the short label of one variant, and the grouping of a search's results into groups of merged cards.
Port of ``ReleaseGroups.kt``: same rules, same results.
"""

from __future__ import annotations

import re
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass
from typing import Generic, TypeVar

from ._jvm import is_whitespace, jregex, take, trim
from .pick import ReleaseCandidate
from .release_info import MAX_NAME_CHARS, B, DefaultReleaseParser, E, ParserLike, ReleaseInfo, parser_fn

T = TypeVar("T")


@dataclass(frozen=True)
class ReleaseGroup:
    """The group that made a release, as written (``name``) and as compared (``key``)."""

    name: str
    key: str


# ── Group ────────────────────────────────────────────────────────────────────

# A video file's extension at the end of the name.
_EXT = jregex(r"\.(?:mkv|mp4|avi|m4v|webm|ts|mov|wmv|flv)$", ignore_case=True)

# A leading "[Group]" / "【Group】", or "(Group)".
_LEAD_BRACKET = jregex(r"^\s*[\[【]([^\]】]{1,48})[\]】]")
_LEAD_PAREN = jregex(r"^\s*\(([^)]{1,48})\)")

# Any "[...]" / "【...】" (an all-bracket name's parts).
_ANY_BRACKET = jregex(r"[\[【]([^\]】]{1,200})[\]】]")

# Trailing "(...)" groups: alt titles and notes after a scene group ("-VARYG (Show, Multi-Subs)").
_TRAIL_PARENS = jregex(r"(?:\s*\((?:[^()]|\([^()]*\))*\))+\s*$")

# A scene group at the end: "H.264-VARYG", "H 264-VARYG", "x265-Tsundere-Raws", "]- AF", " -ToonsHub".
# Never " - Name" (spaces on both sides: an episode title or a subtitle).
_SCENE = jregex(
    r"(?:(?<=[^\s-])-\s?|(?<=[\])])-\s?|(?<=\s)-)"
    r"([A-Za-z0-9][A-Za-z0-9.&]{1,23}(?:-(?:raws|subs?|fansubs?))?)\s*$",
    ignore_case=True,
)

# One word of a tag: resolution, CRC, episode or range, year, season/episode, source, codec, audio, language
# and batch words. A bracket (or scene suffix) made only of these is not a group.
_TAG_WORD = (
    r"\d{3,4}[pi]|4k|uhd|fhd|hd|sd|\d{3,4}\s?[x×]\s?\d{3,4}|[0-9a-f]{8}"
    r"|\d{1,4}(?:\s*[-~]\s*\d{1,4})?(?:v\d{1,2})?|\d\.\d|(?:19|20)\d\d"
    r"|s\d{1,3}(?:\s?e\d{1,4})?|e?p?\d{1,4}(?:v\d{1,2})?"
    r"|(?:box|vol(?:ume)?|part|cour)[ .]?\d{1,3}"
    r"|bd|bd-?rip|bd-?remux|blu-?ray|bdmv|remux|dvd|dvd-?rip|web|web-?dl|web-?rip|hdtv|tv|dl|rip|ray"
    r"|hevc|avc|x\.?26[45]|h\.?\s?26[45]|av1|vp9|(?:10|8)-?bits?|hi10p?|hdr(?:10)?"
    r"|aac(?:\d\.\d)?|flac|opus|mp3|e?ac-?3|ddp?(?:\d\.\d)?|dts|audio|dual|dual-?audio"
    r"|multi|multi-?subs?|multi-?audio|subs?|subbed|softsubs?|dub|dubs|dubbed|eng|english|jp|jpn|jap|vostfr"
    r"|jp-?en|raw|raws|batch|complete|weekly|end|mkv|mp4|hentai|uncensored|uncen"
    r"|ova|oad|ona|movie|special|sp|cr|nf|amzn|hidive|bili|bilibili|b-?global"
)
_NOT_A_GROUP = jregex(
    "(?:" + _TAG_WORD + r")(?:[\s,+&/_.-]+(?:" + _TAG_WORD + "))*",
    ignore_case=True,
)

# A short label in Chinese/Japanese/Korean script only ("台配", "中台配", "简繁内封"): a tag.
_CJK_LABEL = jregex(r"[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af\uf900-\ufaff]{1,4}")

_NOT_LETTER_OR_DIGIT = jregex(r"[^\p{L}\p{N}]+")
_LETTER = jregex(r"\p{L}")
_ASCII_LETTER = jregex(r"[A-Za-z]")


def release_group_key(group: str) -> str:
    """Comparison key of a group name: lower case, letters and digits only ("Erai-raws" → "erairaws")."""
    return _NOT_LETTER_OR_DIGIT.sub("", group.lower())


def _is_tag(text: str) -> bool:
    return (
        _NOT_A_GROUP.fullmatch(text) is not None
        or _CJK_LABEL.fullmatch(text) is not None
        or release_group_key(text) == ""
    )


def _lead(text: str) -> re.Match[str] | None:
    return _LEAD_BRACKET.search(text) or _LEAD_PAREN.search(text)


@dataclass(frozen=True)
class _Parts:
    """A name cut into its group and the rest."""

    text: str  # the name (take, trim, extension stripped)
    group: ReleaseGroup | None
    title_part: str  # where the title is: after a leading group, before a scene group, else the whole text
    body: str  # [text] without the group (a scene name's trailing "(...)" kept)
    words: str  # where extras and volume numbers count: [body] without a scene name's trailing "(...)"


def _group_of(inner: str) -> ReleaseGroup:
    return ReleaseGroup(inner, release_group_key(inner))


def _parts(name: str) -> _Parts:
    text = _EXT.sub("", trim(take(name, MAX_NAME_CHARS)))
    m = _lead(text)
    if m is not None:
        inner = trim(m.group(1))
        if not _is_tag(inner):
            rest = text[m.end() :]
            return _Parts(text, _group_of(inner), rest, rest, rest)
        # "[1080p][Group] Show": the second bracket, once
        m2 = _lead(text[m.end() :])
        if m2 is not None:
            inner2 = trim(m2.group(1))
            if not _is_tag(inner2):
                rest = text[m.end() + m2.end() :]
                body = text[: m.end()] + rest
                return _Parts(text, _group_of(inner2), rest, body, body)
    stripped = _EXT.sub("", _TRAIL_PARENS.sub("", text))
    s = _SCENE.search(stripped)
    if s is not None:
        group = s.group(1)
        if _ASCII_LETTER.search(group) is not None and not _is_tag(group):
            before = stripped[: s.start()]
            # stripped is a prefix of text: what follows it are the trailing "(...)"
            return _Parts(text, _group_of(group), before, before + text[len(stripped) :], before)
    return _Parts(text, None, text, text, text)


def release_group(name: str) -> ReleaseGroup | None:
    """[name]'s release group, or None when the name shows none.

    A leading "[Group]" / "【Group】" / "(Group)" unless it is a tag (resolution, CRC, episode, year, source,
    codec, audio, language or batch words, a short CJK label): then the next leading bracket, once. Otherwise
    a scene suffix "-GROUP" ("H.264-VARYG", "-Tsundere-Raws", " -ToonsHub (B-Global).mkv"). " - Name" with
    spaces and a trailing "[GRP]" are not groups.
    """
    return _parts(name).group


# ── Title ────────────────────────────────────────────────────────────────────

_LEADING_JUNK = jregex(r"^[\s\-–:|]+")

# Where the title ends: a bracket, " - 05", a season/episode marker, a resolution, a source or codec word,
# batch words, a year.
_TITLE_CUT = jregex(
    r"[\[({【]"
    r"|\s[-~]\s*\d{1,4}(?:v\d{1,2})?(?![\p{L}\p{N}])(?!-\p{L})|"
    + B
    + r"(?:s\d{1,3}(?:\s?e\d{1,4})?|e\d{1,4}|ep\.?\s?\d{1,4}|episodes?\s?\d{1,4}|seasons?\s?\d{1,2}"
    r"|\d{1,2}(?:st|nd|rd|th)\s+season|\d{3,4}[pi]|4k|uhd|\d{3,4}\s?[x×]\s?\d{3,4}"
    r"|bd(?:-?rip|-?remux|mv)?|blu-?ray|br-?rip|remux|dvd(?:-?rip)?|web(?:-?dl|-?rip)?|hdtv"
    r"|hevc|avc|x\.?26[45]|h\.?\s?26[45]|av1|(?:10|8)-?bits?|hi10p?|aac|flac|opus|cr|nf|amzn|dsnp|hidive"
    r"|batch|complete|repack|proper|multi(?:-?subs?)?|dual(?:-?audio)?|(?:19|20)\d{2})" + E,
    ignore_case=True,
)

_TITLE_TRIM = " -:~_.,;|+/"


def _trim_title(text: str) -> str:
    start = 0
    end = len(text)
    while start < end and (text[start] in _TITLE_TRIM or is_whitespace(text[start])):
        start += 1
    while end > start and (text[end - 1] in _TITLE_TRIM or is_whitespace(text[end - 1])):
        end -= 1
    return text[start:end]


def _title_of(parts: _Parts) -> str:
    t = parts.title_part.replace("_", " ")
    if " " not in t:
        t = t.replace(".", " ")  # "Show.S01E05.1080p.WEB"
    t = _LEADING_JUNK.sub("", t)
    for _ in range(8):  # tags before the title ("[台配] Show", "[1080p] Show")
        m = _lead(t)
        if m is None or not _is_tag(trim(m.group(1))):
            break
        t = _LEADING_JUNK.sub("", t[m.end() :])
    if t.startswith(("[", "【")):
        # an all-bracket name ("[Group][Title][BOX12][1080P]"): the first bracket that reads like a title
        title = ""
        for b in _ANY_BRACKET.finditer(t):
            inner = trim(b.group(1))
            if len(_LETTER.findall(inner)) >= 3 and not _is_tag(inner):
                title = inner
                break
        t = title
    cut = _TITLE_CUT.search(t, 1) if len(t) > 1 else None
    if cut is not None:
        t = t[: cut.start()]
    return _trim_title(t)


def release_title(name: str) -> str:
    """The show's title as the name writes it (after the group, before the first episode/season/tech
    marker); "" if none."""
    return _title_of(_parts(name))


def _title_key(title: str) -> str:
    # "Ginpachi's" and "Ginpachis" are one title: apostrophes go, other punctuation becomes a space
    return trim(_NOT_LETTER_OR_DIGIT.sub(" ", _APOSTROPHES.sub("", title.lower())))


_APOSTROPHES = re.compile("['\u2019`]")


# ── Variant key ──────────────────────────────────────────────────────────────

# Disc releases (never merged with web or TV ones).
_DISC = jregex(
    B + r"(?:bd(?:-?rip|-?remux|mv|\d{2,3})?(?:\d{3,4}[pi])?|blu-?ray|br-?rip|remux)" + E,
    ignore_case=True,
)
_DVD = jregex(B + r"(?:dvd(?:-?rip|5|9|-?r)?)" + E, ignore_case=True)

# "Vol.2", "BOX12", "Part 2", "Cour 2", "Vol.1-3": a different release of the same show.
_NUMBERED = jregex(
    B + r"(vol(?:ume)?|box|part|cour)[ .]?(\d{1,3})(?:\s?[-~]\s?(\d{1,3}))?" + E,
    ignore_case=True,
)

# "3rd Season" (the built-in parser reads no season from it).
_ORDINAL_SEASON = jregex(B + r"(\d{1,2})(?:st|nd|rd|th)\s+season" + E, ignore_case=True)

# Extras: a different release from the episodes (tag, pattern with an optional number group).
_EXTRAS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("ncop", jregex(B + r"nc[ ._-]?op(\d{0,2})" + E, ignore_case=True)),
    ("nced", jregex(B + r"nc[ ._-]?ed(\d{0,2})" + E, ignore_case=True)),
    ("nc", jregex(B + r"(?:creditless|nc)()" + E, ignore_case=True)),
    ("op", jregex(B + r"op(\d{0,2})" + E, ignore_case=True)),
    ("ed", jregex(B + r"ed(\d{0,2})" + E, ignore_case=True)),
    ("ost", jregex(B + r"(?:ost|soundtracks?)()" + E, ignore_case=True)),
    ("pv", jregex(B + r"(?:pv(\d{0,2})|trailers?|previews?|teasers?)" + E, ignore_case=True)),
    ("corner", jregex(B + r"corner()" + E, ignore_case=True)),
    ("sp", jregex(B + r"(?:specials?|sp(\d{0,2}))" + E, ignore_case=True)),
    ("ova", jregex(B + r"(?:ova|oad)(\d{0,2})" + E, ignore_case=True)),
    ("ova", jregex(B + r"ona()" + E, ignore_case=True)),
    ("movie", jregex(B + r"(?:movies?|film|gekijouban)()" + E, ignore_case=True)),
    ("extra", jregex(B + r"(?:extras?|bonus|menus?)()" + E, ignore_case=True)),
)


def _number_list(values: Sequence[int]) -> str:
    """Sorted distinct numbers, runs of 3 or more as "a-b": (1, 2, 3, 5, 6) → "1-3,5,6"."""
    sorted_values = sorted(set(values))
    out: list[str] = []
    i = 0
    while i < len(sorted_values):
        j = i
        while j + 1 < len(sorted_values) and sorted_values[j + 1] == sorted_values[j] + 1:
            j += 1
        if j - i >= 2:
            out.append(f"{sorted_values[i]}-{sorted_values[j]}")
            i = j + 1
        else:
            out.append(str(sorted_values[i]))
            i += 1
    return ",".join(out)


def _tag_number(text: str | None) -> str:
    return str(int(text)) if text else ""


def _numbered(text: str) -> list[str]:
    out = set()
    for m in _NUMBERED.finditer(text):
        word = m.group(1).lower()
        word = "vol" if word.startswith("vol") else word
        tag = word + str(int(m.group(2)))
        if m.group(3):
            tag += "-" + str(int(m.group(3)))
        out.add(tag)
    return sorted(out)


def _extras(text: str) -> list[str]:
    out = set()
    for tag, pattern in _EXTRAS:
        for m in pattern.finditer(text):
            out.add(tag + _tag_number(m.group(1)))
    return sorted(out)


def _disc_class(body: str) -> str:
    if _DISC.search(body) is not None:
        return "bd"
    if _DVD.search(body) is not None:
        return "dvd"
    return ""


def _variant_key(parts: _Parts, info: ReleaseInfo, group_key: str | None) -> str:
    if parts.group is None or group_key is None:
        return "|" + parts.text
    words = parts.words
    seasons = list(info.seasons)
    if not seasons:
        ordinal = _ORDINAL_SEASON.search(words)
        if ordinal is not None:
            seasons = [int(ordinal.group(1))]
    # one episode: the episode names the release ("S03E11 Tokyo Colony Part 5" is an episode title)
    numbered = "" if len(info.episodes) == 1 and not info.is_pack else ",".join(_numbered(words))
    return (
        f"{group_key}|{_title_key(_title_of(parts))}"
        f"|s={_number_list(seasons)}|e={_number_list(info.episodes)}"
        f"|{'pack' if info.is_pack else ''}|{_disc_class(parts.body)}"
        f"|n={numbered}|x={','.join(_extras(words))}"
    )


def variant_key(name: str, parser: ParserLike = DefaultReleaseParser) -> str:
    """Identifies a release apart from its quality: names with equal keys are one release in different
    qualities.

    ``<group>|<title>|s=<seasons>|e=<episodes>|<pack>|<disc>|n=<vol/box/part/cour>|x=<extras>``. Resolution,
    codec, bit depth, HDR, audio, streaming service, DUAL/MULTi, dub, CRC, REPACK/v2, the episode's title and
    a scene name's trailing alt titles don't count; disc (BD, DVD) vs web and extras (NCOP, OST, PV, SP,
    OVA, movie...) do. A name with no group gets "|" + the name; group_releases and merge_variants never merge
    such names, even identical ones. Treat it as opaque.
    """
    parts = _parts(name)
    group = parts.group
    if group is None:
        return "|" + parts.text
    return _variant_key(parts, parser_fn(parser)(name), group.key)


# ── Variant label ────────────────────────────────────────────────────────────

_LABEL_RES = jregex(r"(?<!\d)(2160|1080|720|576|480|360)[pi]" + E, ignore_case=True)
_LABEL_DIMENSIONS = jregex(B + r"(\d{3,4})\s?[x×х]\s?(\d{3,4})" + E, ignore_case=True)
_LABEL_4K = jregex(B + r"(?:4k|uhd)" + E, ignore_case=True)

_SERVICES: tuple[tuple[re.Pattern[str], str], ...] = (
    (jregex(B + r"(?:cr|crunchyroll)" + E, ignore_case=True), "CR"),
    (jregex(B + r"(?:nf|netflix)" + E, ignore_case=True), "NF"),
    (jregex(B + r"(?:amzn|amazon)" + E, ignore_case=True), "AMZN"),
    (jregex(B + r"(?:dsnp|disney\+?)" + E, ignore_case=True), "DSNP"),
    (jregex(B + r"hidive" + E, ignore_case=True), "HIDIVE"),
    (
        jregex(
            B + r"(?:bili(?:bili)?(?:[ .-]?(?:intl|international|global))?|b-?global|b-?intl)" + E,
            ignore_case=True,
        ),
        "BILI",
    ),
    (jregex(B + r"adn" + E, ignore_case=True), "ADN"),
    (jregex(B + r"abema(?:tv)?" + E, ignore_case=True), "ABEMA"),
    (jregex(B + r"hulu" + E, ignore_case=True), "HULU"),
    (jregex(B + r"u-?next" + E, ignore_case=True), "U-NEXT"),
    (jregex(B + r"baha(?:mut)?" + E, ignore_case=True), "Baha"),
    (jregex(B + r"(?:iq|iqiyi)" + E, ignore_case=True), "iQIYI"),
)

_LABEL_CODECS: tuple[tuple[re.Pattern[str], str], ...] = (
    (jregex(B + r"(?:x\.?265|h\.?\s?265|hevc)" + E, ignore_case=True), "HEVC"),
    (jregex(B + r"(?:x\.?264|h\.?\s?264|avc)" + E, ignore_case=True), "AVC"),
    (jregex(B + r"av1" + E, ignore_case=True), "AV1"),
    (jregex(B + r"vp9" + E, ignore_case=True), "VP9"),
)

_LABEL_AUDIO: tuple[tuple[re.Pattern[str], str], ...] = (
    (jregex(B + r"dual(?:[ -]?audio)?" + E, ignore_case=True), "DUAL"),
    (jregex(B + r"multi(?![ -]?sub)(?:[ -]?audio)?" + E, ignore_case=True), "MULTi"),
    (jregex(B + r"(?:(?:eng(?:lish)?[ -]?)?dub(?:bed|s)?)" + E, ignore_case=True), "Dub"),
)

_LABEL_REPACK = jregex(B + r"(?:repack\d?|proper|rerip)" + E, ignore_case=True)
_LABEL_VERSION = jregex(r"(?:(?<=\d)|(?<![\p{L}\p{N}]))v([2-9])" + E, ignore_case=True)


def _label_resolution(text: str) -> str:
    best = 0
    for m in _LABEL_RES.finditer(text):
        best = max(best, int(m.group(1)))
    for m in _LABEL_DIMENSIONS.finditer(text):
        best = max(best, int(m.group(2)))
    if best > 0:
        return f"{best}p"
    return "4K" if _LABEL_4K.search(text) is not None else ""


def _label_of(parts: _Parts) -> str:
    text = parts.body
    out: list[str] = []
    resolution = _label_resolution(text)
    if resolution:
        out.append(resolution)
    for pattern, label in _SERVICES:
        if pattern.search(text) is not None:
            out.append(label)
            break
    for pattern, label in _LABEL_CODECS:
        if pattern.search(text) is not None:
            out.append(label)
            break
    for pattern, label in _LABEL_AUDIO:
        if pattern.search(text) is not None:
            out.append(label)
    if _LABEL_REPACK.search(text) is not None:
        out.append("REPACK")
    version = _LABEL_VERSION.search(text)
    if version is not None:
        out.append("v" + version.group(1))
    return " · ".join(out)


def variant_label(name: str) -> str:
    """The short text of one variant's button: resolution, streaming service, codec, then DUAL / MULTi /
    Dub, REPACK, v2 ("1080p · CR · HEVC", "720p", "1080p · NF · DUAL"); "" when the name names none."""
    return _label_of(_parts(name))


# ── Grouping ─────────────────────────────────────────────────────────────────


@dataclass(frozen=True)
class ReleaseVariants(Generic[T]):
    """One release in its qualities: ``members`` most seeders first (then leechers, then input order), and
    ``labels[i]`` the :func:`variant_label` of ``members[i]``."""

    key: str
    members: tuple[T, ...]
    labels: tuple[str, ...]

    @property
    def best(self) -> T:
        return self.members[0]


@dataclass(frozen=True)
class GroupedReleases(Generic[T]):
    """One release group's results (``group`` None = names with no group, always the last bucket):
    ``variants`` ordered by their best member's seeders, then leechers, then input order."""

    group: ReleaseGroup | None
    variants: tuple[ReleaseVariants[T], ...]

    @property
    def best(self) -> T:
        return self.variants[0].best

    @property
    def size(self) -> int:
        return sum(len(v.members) for v in self.variants)


@dataclass
class _Entry:
    item: object
    index: int
    seeders: int
    leechers: int
    group: ReleaseGroup | None
    group_key: str | None
    key: str  # cards merge on it (unique for a name with no group)
    card_key: str  # ReleaseVariants.key
    label: str


def _attr_name(item: object) -> str:
    return item.name  # type: ignore[attr-defined]


def _attr_seeders(item: object) -> int:
    return item.seeders  # type: ignore[attr-defined]


def _attr_leechers(item: object) -> int:
    return item.leechers  # type: ignore[attr-defined]


def _entries(
    items: Sequence[T],
    parser: ParserLike,
    aliases: Mapping[str, str] | None,
    name: Callable[[T], str],
    seeders: Callable[[T], int],
    leechers: Callable[[T], int],
    key: Callable[[T], str | None] | None,
) -> list[_Entry]:
    parse_fn = parser_fn(parser)
    aliases = aliases or {}
    seen: set[str] = set()
    out: list[_Entry] = []
    for index, item in enumerate(items):
        if key is not None:
            k = key(item)
        elif isinstance(item, ReleaseCandidate):
            k = item.key
        else:
            k = None
        if k is not None:
            if k in seen:
                continue
            seen.add(k)
        n = name(item)
        parts = _parts(n)
        group = parts.group
        if group is not None:
            group_key: str | None = aliases.get(group.key, group.key)
            card_key = _variant_key(parts, parse_fn(n), group_key)
            merge_key = card_key
        else:
            group_key = None
            card_key = "|" + parts.text
            merge_key = f"#{index}"  # never merged, not even with the same name
        out.append(
            _Entry(
                item=item,
                index=index,
                seeders=max(0, seeders(item)),
                leechers=max(0, leechers(item)),
                group=group,
                group_key=group_key,
                key=merge_key,
                card_key=card_key,
                label=_label_of(parts),
            )
        )
    out.sort(key=lambda e: (-e.seeders, -e.leechers, e.index))
    return out


def group_releases(
    items: Sequence[T],
    parser: ParserLike = DefaultReleaseParser,
    aliases: Mapping[str, str] | None = None,
    *,
    name: Callable[[T], str] = _attr_name,
    seeders: Callable[[T], int] = _attr_seeders,
    leechers: Callable[[T], int] = _attr_leechers,
    key: Callable[[T], str | None] | None = None,
) -> list[GroupedReleases[T]]:
    """[items] by release group, the same release in several qualities merged into one card
    (:func:`variant_key`).

    Cards and the variants inside them: most seeders first, then leechers, then input order (negative
    counts count as 0). Groups: by their best card's seeders, then leechers; the bucket of names with no
    group (``group`` None, every name its own card) always last. Nothing is dropped; the same torrent is
    listed once (``key``: an item's identity, e.g. its info hash; None = no check; default: a
    :class:`ReleaseCandidate`'s ``key``). Each name is parsed once.

    ``name`` / ``seeders`` / ``leechers`` read an item (default: its attributes of those names), so a
    :class:`ReleaseCandidate` or an app's own search result can be passed as is. ``aliases`` maps a group
    key to another ("emberencodes" → "ember") to merge groups.
    """
    entries = _entries(items, parser, aliases, name, seeders, leechers, key)
    buckets: dict[str | None, list[_Entry]] = {}
    for e in entries:
        buckets.setdefault(e.group_key, []).append(e)
    out: list[GroupedReleases[T]] = []
    for group_key, members in buckets.items():
        if group_key is None:
            continue
        best = members[0].group
        assert best is not None
        out.append(GroupedReleases(ReleaseGroup(best.name, group_key), tuple(_cards_of(members))))
    if None in buckets:
        out.append(GroupedReleases(None, tuple(_cards_of(buckets[None]))))
    return out


def merge_variants(
    items: Sequence[T],
    parser: ParserLike = DefaultReleaseParser,
    aliases: Mapping[str, str] | None = None,
    *,
    name: Callable[[T], str] = _attr_name,
    seeders: Callable[[T], int] = _attr_seeders,
    leechers: Callable[[T], int] = _attr_leechers,
    key: Callable[[T], str | None] | None = None,
) -> list[ReleaseVariants[T]]:
    """The flat list of merged cards (no group headers), most seeders first (then leechers, then input
    order). Same rules as :func:`group_releases`."""
    entries = _entries(items, parser, aliases, name, seeders, leechers, key)
    return _cards_of(entries)


def _cards_of(entries: list[_Entry]) -> list[ReleaseVariants]:
    """[entries] (already in order) as cards, in the order of their best member."""
    cards: dict[str, list[_Entry]] = {}
    for e in entries:
        cards.setdefault(e.key, []).append(e)
    return [
        ReleaseVariants(members[0].card_key, tuple(m.item for m in members), tuple(m.label for m in members))
        for members in cards.values()
    ]
