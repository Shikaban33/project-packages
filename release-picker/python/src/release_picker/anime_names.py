"""Anime naming on top of the built-in parser: "Show - 05", "Show S2 - 05", "Show Season 3 - 12", "[05]",
underscores for spaces, "01 ~ 12" ranges and "Batch". Port of ``AnimeNames.kt``: same rules, same results.
"""

from __future__ import annotations

import dataclasses

from ._jvm import jregex, take
from .release_info import MAX_NAME_CHARS, ReleaseInfo, parse

_NOT_GLUED_LEFT = r"(?<![\p{L}\p{N}])"
_NOT_GLUED_RIGHT = r"(?![\p{L}\p{N}])"
_EP = r"(\d{1,4})(?:v\d{1,2})?"
# "Show - 3-nen Z-gumi - 11": a number glued to a word by "-" is part of the title
_NOT_WORD_AFTER = r"(?!-\p{L})"

# "Show - 05", "Show - 05v2", "Show - 01 ~ 12", "Show - 01-12" (a range is a batch)
_DASH_EPISODE = jregex(r"\s-\s+" + _EP + r"(?:\s*[-~]\s*" + _EP + ")?" + _NOT_GLUED_RIGHT + _NOT_WORD_AFTER)

# "Show S2 - 05", "Show S2 - 01-12", "Show Season 3 - 12 [1080p]": that season's episode 5 (or 1-12). The
# built-in parser reads "S2 - 05" and "Season 3 - 12 [" as season ranges, scene forms anime names don't use.
_SEASON_DASH_EPISODE = jregex(
    _NOT_GLUED_LEFT
    + r"(?:s|season ?)(\d{1,2})\s+-\s+"
    + _EP
    + r"(?:\s*[-~]\s*"
    + _EP
    + ")?"
    + _NOT_GLUED_RIGHT
    + _NOT_WORD_AFTER,
    ignore_case=True,
)

# "[05]", "[05v2]". Three digits at most: "[2024]" is a year
_BRACKET_EPISODE = jregex(r"\[(\d{1,3})(?:v\d{1,2})?\]")

# "[01-12]", "(01 ~ 24)": a batch
_BRACKET_RANGE = jregex(r"[\[(](\d{1,3})\s*[-~]\s*(\d{1,3})[\])]")

# Words that make a release a batch whatever numbers it names
_BATCH = jregex(_NOT_GLUED_LEFT + "(?:batch|complete)" + _NOT_GLUED_RIGHT, ignore_case=True)

#: Longest episode range taken as a batch ("01-12"); anything wider is not a range.
MAX_EPISODE_RANGE = 2000


def _span(first: int, last: int | None) -> tuple[int, ...]:
    if last is not None and last > first and last - first <= MAX_EPISODE_RANGE:
        return tuple(range(first, last + 1))
    return (first,)


def _opt_int(text: str | None) -> int | None:
    return int(text) if text else None


def _anime_episodes(text: str, year: int | None) -> tuple[int, ...]:
    m = _DASH_EPISODE.search(text)
    if m:
        first = int(m.group(1))
        # "Movie - 2019": a year, not episode 2019
        if not (len(m.group(1)) == 4 and first == year):
            return _span(first, _opt_int(m.group(2)))
    m = _BRACKET_RANGE.search(text)
    if m:
        return _span(int(m.group(1)), int(m.group(2)))
    m = _BRACKET_EPISODE.search(text)
    if m:
        return (int(m.group(1)),)
    return ()


def parse_anime(name: str) -> ReleaseInfo:
    """The built-in parser plus anime naming. Used where the built-in parser names no episode; its answer
    stands otherwise ("S01E05", "E05", "Episode 5", "Season 2 - 05 - Title").
    """
    base = parse(name)
    text = take(name, MAX_NAME_CHARS).replace("_", " ")
    batch = _BATCH.search(text) is not None
    season_episode = _SEASON_DASH_EPISODE.search(text) if not base.episodes else None
    if season_episode is not None:
        season = int(season_episode.group(1))
        episodes = _span(int(season_episode.group(2)), _opt_int(season_episode.group(3)))
        return dataclasses.replace(
            base,
            season=season,
            seasons=(season,),
            episodes=episodes,
            is_pack=batch or len(episodes) > 1,
        )
    episodes = _anime_episodes(text, base.year) if not base.episodes else ()
    if episodes:
        return dataclasses.replace(base, episodes=episodes, is_pack=batch or len(episodes) > 1)
    if batch and not base.is_pack:
        return dataclasses.replace(base, is_pack=True)
    return base


class _AnimeReleaseParser:
    """A :class:`~release_picker.release_info.ReleaseParser` for anime naming (:func:`parse_anime`)."""

    def parse(self, name: str) -> ReleaseInfo:
        return parse_anime(name)

    def __repr__(self) -> str:
        return "AnimeReleaseParser"


AnimeReleaseParser = _AnimeReleaseParser()
