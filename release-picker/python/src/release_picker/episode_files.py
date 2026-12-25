"""Files inside a torrent: which one holds an episode (samples and extras folders skipped).
Port of ``EpisodeFiles.kt``.
"""

from __future__ import annotations

import re
from collections.abc import Callable, Sequence
from typing import TypeVar

from ._jvm import is_blank, is_digit, is_letter_or_digit, jregex, take, trim, utf16_len
from .release_info import MAX_NAME_CHARS, B, DefaultReleaseParser, E, ParserLike, parser_fn, word

T = TypeVar("T")

_EXTRA_WORDS = (
    r"extras?|featurettes?|bonus(?:es)?|samples?|trailers?|behind[ ._-]the[ ._-]scenes|deleted[ ._-]scenes|"
    r"interviews?|special[ ._-]features|доп\.?[ ._-]*материалы|дополнительные[ ._-]материалы|бонусы|допы|трейлеры"
)
_EXTRA_DIR = jregex("(?:" + _EXTRA_WORDS + ")", ignore_case=True)

# "Season 1 Extras", "Breaking Bad S01 - Bonus": a folder name ending in an extras word.
_EXTRA_DIR_END = jregex(r"[ ._\-\[(](?:" + _EXTRA_WORDS + r")[\])]?$", ignore_case=True)

# Season / disc numbers in a folder name ("Extras Season 1", "Бонусы (Сезон 2)").
_SEASON_IN_DIR = jregex(
    B
    + r"(?:seasons?|сезоны?|disc|disk|диск)[ ._-]*\d{1,2}"
    + E
    + "|"
    + B
    + r"\d{1,2}[ ._-]*(?:сезон|season)"
    + E
    + "|"
    + B
    + r"s\d{1,2}"
    + E,
    ignore_case=True,
)


def _is_extra_dir(directory: str, is_root: bool) -> bool:
    """A folder of extras. The first folder (usually the torrent's own name, e.g. "Show Complete Season 1-5 +
    Extras") counts only when it is exactly an extras word; deeper folders also when the name ends in one or
    is one plus a season / disc number.
    """
    d = trim(directory).lower()
    if _EXTRA_DIR.fullmatch(d):
        return True
    if is_root:
        return False
    if _EXTRA_DIR_END.search(d):
        return True
    rest = _SEASON_IN_DIR.sub(" ", d).strip(" ._-()[]")
    return rest != d and _EXTRA_DIR.fullmatch(rest) is not None


_SAMPLE = word("sample")
_LEADING_NUMBER = jregex(r"^\s*(?:e|ep|episode)?[ .]?(\d{1,3})" + E)
_DASH_NUMBER = jregex(r"\s-\s(\d{1,3})" + E)
_PATH_SEPARATORS = re.compile(r"[/\\]")


def _path_parts(path: str) -> list[str]:
    return [p for p in _PATH_SEPARATORS.split(path) if not is_blank(p)]


def _stem_of(name: str) -> str:
    """File name without a short extension ("Show.S01E05.mkv" → "Show.S01E05")."""
    dot = name.rfind(".")
    ext = "" if dot < 0 else name[dot + 1 :]
    strip = 2 <= utf16_len(ext) <= 4 and all(is_letter_or_digit(c) for c in ext) and not all(is_digit(c) for c in ext)
    return name[:dot] if strip else name


def file_episode(path: str, parser: ParserLike = DefaultReleaseParser) -> tuple[int | None, tuple[int, ...]]:
    """(season, episodes) of a file in a torrent, from its [path] ("/" or "\\" separated); the season may come
    from a folder ("Season 1/05.mkv"). [parser] reads the file and folder names.
    """
    parse = parser_fn(parser)
    parts = _path_parts(path)
    if not parts:
        return None, ()
    name = parts[-1]
    stem = take(_stem_of(name), MAX_NAME_CHARS)
    info = parse(stem)
    episodes = tuple(info.episodes)
    if not episodes:
        lower = stem.lower()
        m = _LEADING_NUMBER.search(lower) or _DASH_NUMBER.search(lower)
        if m is not None:
            episodes = (int(m.group(1)),)
    season = info.season
    if season is None and not info.seasons:
        for directory in reversed(parts[:-1]):
            season = parse(directory).season
            if season is not None:
                break
    return season, episodes


def is_extra_file(path: str) -> bool:
    """Whether [path] is a sample or lies in an extras folder (never an episode)."""
    parts = _path_parts(path)
    if not parts:
        return True
    if _SAMPLE.search(parts[-1].lower()):
        return True
    return any(_is_extra_dir(d, is_root=i == 0) for i, d in enumerate(parts[:-1]))


def find_episode_file(
    files: Sequence[T],
    season: int,
    episode: int,
    path: Callable[[T], str],
    size: Callable[[T], int],
    parser: ParserLike = DefaultReleaseParser,
) -> T | None:
    """The file of [files] holding [episode] of [season] ([path] and [size] read each file): skips samples and
    extras folders, prefers a file whose season is known and matches over one with no season, then the largest.
    """
    exact: list[T] = []
    unknown_season: list[T] = []
    for file in files:
        p = path(file)
        if is_extra_file(p):
            continue
        file_season, episodes = file_episode(p, parser)
        if episode not in episodes:
            continue
        if file_season == season:
            exact.append(file)
        elif file_season is None:
            unknown_season.append(file)
    pool = exact or unknown_season
    if not pool:
        return None
    # the first of the largest, like Kotlin's maxByOrNull
    return max(pool, key=size)
