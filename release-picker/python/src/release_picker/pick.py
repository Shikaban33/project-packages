"""Ranking a search's releases, and the "Watch" pick: which release to play first, and the fallbacks.
Port of ``Pick.kt``.
"""

from __future__ import annotations

import dataclasses
import math
from collections.abc import Callable, Iterable, Sequence
from dataclasses import dataclass
from typing import Generic, TypeVar

from ._jvm import i32, is_blank, jregex, take, trim
from .device_caps import DeviceCaps
from .release_info import (
    DefaultReleaseParser,
    DolbyVision,
    ParserLike,
    ReleaseInfo,
    Resolution,
    parser_fn,
)
from .safety import SizeVerdict, size_verdict, suspicious_name

T = TypeVar("T")


@dataclass(frozen=True)
class ReleaseCandidate(Generic[T]):
    """One release to rank or pick: what the picker reads of it, and the app's own object in ``item``
    (rank_releases and pick_watch_candidates hand the candidates back, so the app gets ``item`` back).

    - name: the release (torrent) name, read by the parser.
    - key: identifies the torrent (e.g. its info hash): the same torrent is picked once, and a skip set may name it.
    - magnet: its info hash is matched against a skip set too (:func:`info_hash_of`).
    - size_bytes: total size in bytes, 0 = unknown.
    - trusted: the provider marks the uploader as trusted.
    - file_name: the file inside the torrent this release points at, if known: fills in what the name lacks.
    - language_match: has the audio language the app wants (e.g. Russian). Leave True when the app doesn't care.
    - audio_rank: how good that audio is (higher first, e.g. dubbing over a single voice); only counts with
      language_match.
    """

    item: T
    name: str
    key: str
    magnet: str = ""
    size_bytes: int = 0
    seeders: int = 0
    leechers: int = 0
    trusted: bool = False
    file_name: str = ""
    language_match: bool = True
    audio_rank: int = 0


@dataclass(frozen=True)
class PickPrefs:
    """Settings that steer :func:`rank_releases` and :func:`pick_watch_candidates`.

    - max_bytes: 0 = no limit.
    - runtime_min: the title's (or episode's) runtime in minutes, for the size sanity check
      (:func:`~release_picker.safety.size_verdict`); None = unknown.
    - show_all: keeps FAKE-sized results.
    - language_only: drops candidates without ReleaseCandidate.language_match.
    - titles: every name of the title searched for: each is excused from the name red flags
      (:func:`~release_picker.safety.suspicious_name`).
    """

    preferred: Resolution = Resolution.FHD
    hide_cam: bool = True
    max_bytes: int = 0
    language_only: bool = False
    runtime_min: int | None = None
    show_all: bool = False
    titles: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        if isinstance(self.titles, str):
            raise TypeError("titles is a list of names, not one string")
        object.__setattr__(self, "titles", tuple(self.titles))


_DEFAULT_PREFS = PickPrefs()


def resolution_score(resolution: Resolution, preferred: Resolution) -> int:
    """Exact +3, one step lower +2, any higher +1, else 0."""
    if resolution is Resolution.UNKNOWN or preferred is Resolution.UNKNOWN:
        return 0
    diff = resolution.rank - preferred.rank
    if diff == 0:
        return 3
    if diff == -1:
        return 2
    if diff > 0:
        return 1
    return 0


class _Ranked(Generic[T]):
    def __init__(self, c: ReleaseCandidate[T], info: ReleaseInfo, size: SizeVerdict, flagged: bool) -> None:
        self.c = c
        self.info = info
        self.size = size
        # TOO_SMALL or a suspicious name: listed, but ranked after everything else (never the best pick)
        self.flagged = flagged


def _size_verdict_of(size_bytes: int, info: ReleaseInfo, season: int | None, prefs: PickPrefs) -> SizeVerdict:
    """Size sanity: a movie when neither the request nor the name speaks of seasons/episodes."""
    is_movie = season is None and not info.seasons and not info.episodes and not info.is_pack
    episodes_in_pack = None if is_movie or not info.episodes else len(info.episodes)
    return size_verdict(size_bytes, info.resolution, prefs.runtime_min, is_movie, episodes_in_pack)


def _info_of(c: ReleaseCandidate[object], parse: Callable[[str], ReleaseInfo]) -> ReleaseInfo:
    """The release name's info; season/episodes and resolution fall back to the file name when the name lacks them."""
    info = parse(c.name)
    if is_blank(c.file_name):
        return info
    knows_episodes = bool(info.seasons) or bool(info.episodes) or info.is_pack
    if knows_episodes and info.resolution is not Resolution.UNKNOWN:
        return info
    file = parse(c.file_name)
    merged = info
    if not knows_episodes:
        merged = dataclasses.replace(
            merged,
            season=file.season,
            episodes=file.episodes,
            seasons=file.seasons,
            is_pack=file.is_pack,
        )
    if merged.resolution is Resolution.UNKNOWN:
        merged = dataclasses.replace(merged, resolution=file.resolution)
    return merged


def _matches_request(info: ReleaseInfo, season: int, episode: int | None) -> bool:
    if episode is None:
        return not info.seasons or season in info.seasons
    return info.contains(season, episode)


def _excused(prefs: PickPrefs) -> list[str]:
    return list(dict.fromkeys(t for t in prefs.titles if not is_blank(t)))


_LN2 = math.log(2.0)


def _log2(x: float) -> float:
    """Kotlin's log2: ln(x) / ln(2) (not C's log2, which can differ in the last bit)."""
    return math.log(x) / _LN2


def rank_releases(
    candidates: Sequence[ReleaseCandidate[T]],
    prefs: PickPrefs = _DEFAULT_PREFS,
    season: int | None = None,
    episode: int | None = None,
    parser: ParserLike = DefaultReleaseParser,
) -> list[ReleaseCandidate[T]]:
    """[candidates] best first, for [season]/[episode] (None = a movie, or a whole season).

    Drops: FAKE-sized results unless PickPrefs.show_all, candidates without ReleaseCandidate.language_match
    when PickPrefs.language_only, CAM when PickPrefs.hide_cam, over PickPrefs.max_bytes, releases known not to
    hold the requested season/episode, and 0-seeder results unless nothing else is left. TOO_SMALL sizes and
    suspicious names go last, FAKE sizes (kept by show_all) after them. Then: resolution match
    (:func:`resolution_score`), audio (ReleaseCandidate.audio_rank with a language match),
    log2(seeders+1) (+1 for a single-episode release when an episode is asked), seeders.
    """
    parse = parser_fn(parser)
    excused_titles = _excused(prefs)
    pool: list[_Ranked[T]] = []
    for c in candidates:
        info = _info_of(c, parse)
        size = _size_verdict_of(c.size_bytes, info, season, prefs)
        flagged = size is SizeVerdict.TOO_SMALL or suspicious_name(c.name, excused_titles)
        pool.append(_Ranked(c, info, size, flagged))
    if not prefs.show_all:
        pool = [r for r in pool if r.size is not SizeVerdict.FAKE]
    if prefs.language_only:
        pool = [r for r in pool if r.c.language_match]
    if prefs.hide_cam:
        pool = [r for r in pool if not r.info.is_cam]
    if prefs.max_bytes > 0:
        pool = [r for r in pool if r.c.size_bytes <= prefs.max_bytes]
    if season is not None:
        pool = [r for r in pool if _matches_request(r.info, season, episode)]
    seeded = [r for r in pool if r.c.seeders > 0]
    if seeded:
        pool = seeded

    def health(r: _Ranked[T]) -> float:
        bonus = 1.0 if episode is not None and len(r.info.episodes) == 1 and not r.info.is_pack else 0.0
        return _log2(max(r.c.seeders, 0) + 1.0) + bonus

    # FAKE (only here with show_all) after TOO_SMALL / suspicious, which come after everything else
    def tier(r: _Ranked[T]) -> int:
        if r.size is SizeVerdict.FAKE:
            return 2
        if r.flagged:
            return 1
        return 0

    def key(r: _Ranked[T]) -> tuple[int, int, int, float, int]:
        audio = i32(r.c.audio_rank + 1) if r.c.language_match else 0
        return (
            tier(r),
            -resolution_score(r.info.resolution, prefs.preferred),
            -audio,
            -health(r),
            -r.c.seeders,
        )

    # sorted() is stable, like Kotlin's sortedWith
    return [r.c for r in sorted(pool, key=key)]


#: A trusted release is "close enough" to the most-seeded one at this share of its seeders or more.
TRUSTED_SEED_RATIO = 0.7

#: ...and only with at least this many seeders (a 3-vs-4 race is not worth trusting over).
TRUSTED_MIN_SEEDERS = 5

#: The preferred resolution's best release is "weak" below this many seeders (weight)...
WATCH_WEAK_SEEDERS = 10

#: ...and then loses to the next tier only when that tier's best has at least this many times its seeders.
WATCH_LOWER_TIER_FACTOR = 3


def pick_watch_release(
    ranked: Sequence[ReleaseCandidate[T]],
    prefs: PickPrefs = _DEFAULT_PREFS,
    season: int | None = None,
    episode: int | None = None,
    caps: DeviceCaps = DeviceCaps.ANY,
    skip: Iterable[str] = (),
    parser: ParserLike = DefaultReleaseParser,
) -> ReleaseCandidate[T] | None:
    """The release Watch plays: the first of :func:`pick_watch_candidates` (same arguments), or the first of
    [ranked] when there is no candidate. The on-screen order stays rank_releases'; only this pick differs.
    """
    picked = pick_watch_candidates(ranked, prefs, season, episode, caps, skip, max_count=1, parser=parser)
    if picked:
        return picked[0]
    return ranked[0] if ranked else None


# "urn:btih:<hash>" in a magnet: 40 hex or 32 base32 characters.
_MAGNET_BTIH = jregex(r"urn:btih:([0-9a-zA-Z]{32,40})(?![0-9a-zA-Z])", ignore_case=True)
_HEX40 = jregex(r"[0-9a-f]{40}")
_BASE32_32 = jregex(r"[a-z2-7]{32}")


def info_hash_of(magnet: str) -> str | None:
    """[magnet]'s v1 info hash as lower-case 40-hex (a base32 one is converted), or None when it has none."""
    m = _MAGNET_BTIH.search(take(magnet, 4096))
    if m is None:
        return None
    raw = m.group(1).lower()
    if _HEX40.fullmatch(raw):
        return raw
    if not _BASE32_32.fullmatch(raw):
        return None
    # base32: 32 chars × 5 bits = 160 bits = 20 bytes
    out: list[str] = []
    buffer = 0
    bits = 0
    for c in raw:
        v = ord(c) - ord("a") if "a" <= c <= "z" else ord(c) - ord("2") + 26
        buffer = (buffer << 5) | v
        bits += 5
        while bits >= 4:
            bits -= 4
            out.append("0123456789abcdef"[(buffer >> bits) & 0xF])
        buffer &= (1 << bits) - 1
    return "".join(out)


def decodable_on(info: ReleaseInfo, caps: DeviceCaps) -> bool:
    """Whether this device can play [info] smoothly (Watch's pick, :func:`pick_watch_candidates`):

    - Dolby Vision only (no HDR layer named) needs a DV decoder, at any resolution;
    - up to 720p anything else goes (a software decoder copes);
    - 1080p, 2160p and unknown resolution need a hardware decoder: HEVC → DeviceCaps.hevc, and
      DeviceCaps.hevc10bit when 10-bit / HDR / DV; AV1 → DeviceCaps.av1; VP9 → DeviceCaps.vp9;
      10-bit H.264 → DeviceCaps.h264_10bit (almost no device has it);
    - an unknown codec is allowed.
    """
    if info.dolby_vision is DolbyVision.ONLY and not caps.dolby_vision:
        return False
    if info.resolution is Resolution.HD or info.resolution is Resolution.SD:
        return True
    deep = info.ten_bit or bool(info.hdr) or info.dolby_vision is not DolbyVision.NONE
    if info.codec == "x265":
        return caps.hevc and (not deep or caps.hevc10bit)
    if info.codec == "AV1":
        return caps.av1
    if info.codec == "VP9":
        return caps.vp9
    if info.codec == "x264":
        return not info.ten_bit or caps.h264_10bit
    return True


def _with_file_video(info: ReleaseInfo, file_name: str, parse: Callable[[str], ReleaseInfo]) -> ReleaseInfo:
    """[info] with the video format from [file_name] when the release name names no codec."""
    if info.codec or is_blank(file_name):
        return info
    file = parse(file_name)
    return dataclasses.replace(
        info,
        codec=file.codec,
        ten_bit=info.ten_bit or file.ten_bit,
        hdr=info.hdr or file.hdr,
        hdr10=info.hdr10 or file.hdr10,
        dolby_vision=info.dolby_vision if info.dolby_vision is not DolbyVision.NONE else file.dolby_vision,
    )


class _Candidate(Generic[T]):
    # identity equality, like the Kotlin local class (list.remove takes this exact one)
    def __init__(
        self,
        index: int,
        result: ReleaseCandidate[T],
        resolution: Resolution,
        weight: int,
        safe: bool,
        playable: bool,
        skipped: bool,
    ) -> None:
        self.index = index
        self.result = result
        self.resolution = resolution
        self.weight = weight
        self.safe = safe
        self.playable = playable
        self.skipped = skipped


def pick_watch_candidates(
    ranked: Sequence[ReleaseCandidate[T]],
    prefs: PickPrefs = _DEFAULT_PREFS,
    season: int | None = None,
    episode: int | None = None,
    caps: DeviceCaps = DeviceCaps.ANY,
    skip: Iterable[str] = (),
    max_count: int = 3,
    parser: ParserLike = DefaultReleaseParser,
) -> list[ReleaseCandidate[T]]:
    """Up to [max_count] releases Watch may play, best first, out of [ranked] (rank_releases' output with the
    same [prefs], [season], [episode]). The first is Watch's pick; the others are fallbacks for when it fails.

    Candidates: the safe ones only, i.e. not FAKE or TOO_SMALL sized, no suspicious name, no CAM when
    PickPrefs.hide_cam; among those, the seeded ones (0 seeders count only when every candidate has 0).
    Among those, in this order, the first group that isn't empty:

    1. playable on this device (:func:`decodable_on` with [caps]) and not in [skip];
    2. not in [skip] (the pick as if every codec played);
    3. all of them.

    [skip] holds info hashes (lower-case 40-hex, :func:`info_hash_of`) or ReleaseCandidate.key values of
    releases that failed. No safe candidate → [ranked] in its order, narrowed the same way (skip / codec).

    Weight = seeders, doubled for a single-episode release when one episode is asked (the same preference
    rank_releases gives with its +1 on log2(seeders)).

    Quality tiers, with P = PickPrefs.preferred:

    - preferred: resolution == P;
    - step down: one step below P (720p for 1080p);
    - higher: anything above P (2160p for 1080p: big, slower to stream), tried only after step down;
    - lower: known resolutions further below (SD for 1080p);
    - unknown: UNKNOWN resolution, the last resort.

    Preferred comes first, except when its best weight is under WATCH_WEAK_SEEDERS and the step-down tier's
    best weight is ≥ WATCH_LOWER_TIER_FACTOR × that (1080p with 5 seeders vs 720p with 15 or more → 720p; vs
    720p with 14 → 1080p); only if step down doesn't qualify, the higher tier gets the same test. With no
    preferred release: step down, then higher, then lower, then unknown. P == UNKNOWN: one tier. After the
    first tier, the others follow in the order preferred, step down, higher, lower, unknown.

    Within a tier, one at a time out of what is left of it: top = its highest weight. A trusted candidate is
    close when its weight ≥ TRUSTED_SEED_RATIO × top and it has ≥ TRUSTED_MIN_SEEDERS seeders. If any
    trusted candidate is close, pick among those; otherwise among the whole tier. Pick the highest weight;
    ties → more leechers, then the earlier place in [ranked] (rank_releases' audio preference).
    The same torrent (ReleaseCandidate.key) is listed once.
    """
    if not ranked or max_count <= 0:
        return []
    parse = parser_fn(parser)
    skip_keys = {trim(s).lower() for s in skip}
    excused_titles = _excused(prefs)

    all_candidates: list[_Candidate[T]] = []
    for index, r in enumerate(ranked):
        info = _info_of(r, parse)
        size = _size_verdict_of(r.size_bytes, info, season, prefs)
        unsafe = (
            size is SizeVerdict.FAKE
            or size is SizeVerdict.TOO_SMALL
            or suspicious_name(r.name, excused_titles)
            or (prefs.hide_cam and info.is_cam)
        )
        single = episode is not None and len(info.episodes) == 1 and not info.is_pack
        seeders = max(r.seeders, 0)
        skipped = False
        if skip_keys:
            if r.key in skip_keys:
                skipped = True
            else:
                magnet_hash = info_hash_of(r.magnet)
                skipped = magnet_hash is not None and magnet_hash in skip_keys
        all_candidates.append(
            _Candidate(
                index,
                r,
                info.resolution,
                seeders * 2 if single else seeders,
                safe=not unsafe,
                playable=decodable_on(_with_file_video(info, r.file_name, parse), caps),
                skipped=skipped,
            ),
        )

    def narrowed(pool: list[_Candidate[T]]) -> list[_Candidate[T]]:
        return [c for c in pool if c.playable and not c.skipped] or [c for c in pool if not c.skipped] or pool

    def distinct_take(lst: list[_Candidate[T]]) -> list[ReleaseCandidate[T]]:
        seen: set[str] = set()
        out: list[ReleaseCandidate[T]] = []
        for c in lst:
            if len(out) >= max_count:
                break
            if c.result.key not in seen:
                seen.add(c.result.key)
                out.append(c.result)
        return out

    safe = [c for c in all_candidates if c.safe]
    if not safe:
        return distinct_take(narrowed(all_candidates))
    seeded = [c for c in safe if c.result.seeders > 0]
    candidates = narrowed(seeded or safe)

    def best_of(tier: list[_Candidate[T]]) -> _Candidate[T]:
        top = max(c.weight for c in tier)
        close_trusted = [
            c
            for c in tier
            if c.result.trusted and c.result.seeders >= TRUSTED_MIN_SEEDERS and c.weight >= top * TRUSTED_SEED_RATIO
        ]
        return min(close_trusted or tier, key=lambda c: (-c.weight, -c.result.leechers, c.index))

    def ordered(tier: list[_Candidate[T]]) -> list[_Candidate[T]]:
        """[tier] in pick order: the best of what is left, again and again."""
        left = list(tier)
        out: list[_Candidate[T]] = []
        while left:
            best = best_of(left)
            out.append(best)
            left.remove(best)
        return out

    preferred = prefs.preferred
    if preferred is Resolution.UNKNOWN:
        return distinct_take(ordered(candidates))
    known = [c for c in candidates if c.resolution is not Resolution.UNKNOWN]
    unknown = [c for c in candidates if c.resolution is Resolution.UNKNOWN]
    main = [c for c in known if c.resolution is preferred]
    # 720p (one step down) is tried before 2160p (above): 4K is big and slower to stream
    step_down = [c for c in known if c.resolution.rank == preferred.rank - 1]
    higher = [c for c in known if c.resolution.rank > preferred.rank]
    lower = [c for c in known if c.resolution.rank < preferred.rank - 1]
    tiers = [main, step_down, higher, lower, unknown]
    if not main:
        first = step_down or higher or lower or unknown
    else:
        main_top = max(c.weight for c in main)

        # alt_top > 0: with every candidate at 0 seeders the preferred resolution stays
        def beats_weak_main(tier: list[_Candidate[T]]) -> bool:
            if not tier:
                return False
            alt_top = max(c.weight for c in tier)
            return main_top < WATCH_WEAK_SEEDERS and alt_top > 0 and alt_top >= main_top * WATCH_LOWER_TIER_FACTOR

        if beats_weak_main(step_down):
            first = step_down
        elif beats_weak_main(higher):
            first = higher
        else:
            first = main
    order = ordered(first)
    for tier in tiers:
        if tier is first:
            continue
        order.extend(ordered(tier))
    return distinct_take(order)
