"""Release safety: a size that fits the resolution and runtime, and no red-flag words in the name.
Port of ``Safety.kt``.
"""

from __future__ import annotations

from collections.abc import Iterable
from enum import Enum

from ._jvm import high_surrogate, is_blank, is_letter_or_digit, jregex, trim
from .release_info import Resolution

# ── Size sanity ──────────────────────────────────────────────────────────────


class SizeVerdict(Enum):
    """Result of the size-vs-resolution-and-runtime check.

    - OK: plausible size (or above the floor).
    - TOO_SMALL: below the floor: amber badge, never auto-picked.
    - FAKE: below 25 % of the floor, or a movie under 50 MB: hidden unless "Show all".
    - UNKNOWN: not enough information (size 0, unknown runtime, unknown episode count).
    """

    OK = "OK"
    TOO_SMALL = "TOO_SMALL"
    FAKE = "FAKE"
    UNKNOWN = "UNKNOWN"


#: "MB" in the size rules is a mebibyte.
SAFETY_MB = 1024 * 1024

#: A movie below this is FAKE whatever the runtime or resolution.
MIN_MOVIE_BYTES = 50 * SAFETY_MB

#: Below this fraction of the floor a release is FAKE rather than TOO_SMALL.
FAKE_FRACTION = 0.25

#: With a guessed (default) runtime the FAKE tier is this fraction of the floor: short films and cartoons pass.
GUESSED_FAKE_FRACTION = 0.10

#: Typical runtimes to assume when the catalog has none. With an unknown runtime :func:`size_verdict` uses
#: them for the FAKE tier only (never TOO_SMALL); a caller may also pass them.
DEFAULT_MOVIE_RUNTIME_MIN = 100
DEFAULT_EPISODE_RUNTIME_MIN = 40


def min_mb_per_minute(r: Resolution) -> float:
    """Minimum plausible MB per minute of video: conservative floors below efficient HEVC/AV1 encodes."""
    if r is Resolution.UHD:
        return 20.0
    if r is Resolution.FHD:
        return 7.0
    if r is Resolution.HD:
        return 3.5
    return 1.5


def size_verdict(
    size_bytes: int,
    r: Resolution,
    runtime_min: int | None,
    is_movie: bool,
    episodes_in_pack: int | None,
) -> SizeVerdict:
    """Size sanity of a release.

    - ``size_bytes <= 0`` (unknown) → UNKNOWN.
    - A movie under 50 MB → FAKE, whatever else is known.
    - Runtime unknown (None or ≤ 0) → FAKE when the per-item size is under 10 % of the floor for the default
      runtime (movie 100 min, episode 40 min), else UNKNOWN.
    - Series: per-episode size = ``size_bytes / episodes_in_pack`` (1 for a single episode);
      ``episodes_in_pack`` None (unknown count) → UNKNOWN. Ignored for movies.
    - floor = ``runtime_min × min_mb_per_minute(r)`` MB; per-item size < 25 % of the floor → FAKE,
      < floor → TOO_SMALL, else OK. Comparisons are strict: exactly the floor is OK.
    """
    if size_bytes <= 0:
        return SizeVerdict.UNKNOWN
    if is_movie and size_bytes < MIN_MOVIE_BYTES:
        return SizeVerdict.FAKE
    if is_movie:
        per_item = float(size_bytes)
    else:
        if episodes_in_pack is None:
            return SizeVerdict.UNKNOWN
        # Kotlin: sizeBytes.toDouble() / count (a double division, not Python's exact int / int)
        per_item = float(size_bytes) / max(1, episodes_in_pack)
    if runtime_min is None or runtime_min <= 0:
        # Runtime unknown: only the FAKE tier, at 10 % of the typical runtime's floor (an episode
        # under 28 MB or a movie under 70 MB at 1080p). Never TOO_SMALL on a guessed runtime.
        assumed = DEFAULT_MOVIE_RUNTIME_MIN if is_movie else DEFAULT_EPISODE_RUNTIME_MIN
        assumed_floor = assumed * min_mb_per_minute(r) * SAFETY_MB
        return SizeVerdict.FAKE if per_item < assumed_floor * GUESSED_FAKE_FRACTION else SizeVerdict.UNKNOWN
    floor = runtime_min * min_mb_per_minute(r) * SAFETY_MB
    if per_item < floor * FAKE_FRACTION:
        return SizeVerdict.FAKE
    if per_item < floor:
        return SizeVerdict.TOO_SMALL
    return SizeVerdict.OK


# ── Name red flags ───────────────────────────────────────────────────────────

# Red-flag words in a release name. Word-aware: a word must not be glued to other letters/digits on its
# left ("Crackle", "Firecracker" are fine); English words allow only plural/past endings on the right;
# Russian words allow any case ending ("Пароль", "пароля", "кодеки") but not "кодекс" (a legal code, a
# common title word).
_SUSPICIOUS_NAME_FLAGS = [
    jregex(p)
    for p in (
        r"(?<![\p{L}\p{N}])passwords?(?![\p{L}\p{N}])",
        r"(?<![\p{L}\p{N}])codecs?(?![\p{L}\p{N}])",
        r"(?<![\p{L}\p{N}])keygens?(?![\p{L}\p{N}])",
        r"(?<![\p{L}\p{N}])crack(s|ed)?(?![\p{L}\p{N}])",
        r"(?<![\p{L}\p{N}])парол[\p{L}]*",
        r"(?<![\p{L}\p{N}])кодек(?!с)[\p{L}]*",
        r"\.(exe|scr|apk)(?![\p{L}\p{N}])",
        # Bounded: an unbounded `readme.*pass` is quadratic on "readme readme readme ..."
        r"(?<![\p{L}\p{N}])readme.{0,80}pass",
    )
]

#: Longest release name (or title) looked at, in UTF-16 units; real names are far shorter, and the regexes stay cheap.
_MAX_FLAG_CHARS = 512


def _is_bidi_char(c: str) -> bool:
    """Unicode bidi / direction marks and zero-width characters (they hide or break up a word)."""
    return (
        c == "\u061c"
        or "\u200b" <= c <= "\u200f"
        or "\u202a" <= c <= "\u202e"
        or c == "\u2060"
        or "\u2066" <= c <= "\u2069"
        or c == "\ufeff"
    )


def _flag_text(text: str) -> str:
    """[text] with bidi/zero-width characters removed, cut to _MAX_FLAG_CHARS kept UTF-16 units, lower case.
    Strips while copying, so the cost is bounded by the kept characters, not by the full length (F2-L1).
    """
    out: list[str] = []
    units = 0
    for c in text:
        if units >= _MAX_FLAG_CHARS:
            break
        if _is_bidi_char(c):
            continue
        w = 2 if c > "\uffff" else 1
        if units + w > _MAX_FLAG_CHARS:
            # Kotlin copies UTF-16 units: only the high surrogate fits
            out.append(high_surrogate(c))
            break
        out.append(c)
        units += w
    return "".join(out).lower()


def suspicious_name(name: str, titles: str | Iterable[str] = "") -> bool:
    """True when a release name carries a red flag: password/пароль, codec/кодек, .exe/.scr/.apk, keygen, crack.

    [titles] is the catalog title, or several (the Russian and the original name): each is not a flag.
    Zero-width and bidi characters are stripped from all of them first, each title is removed from the name
    once (at word boundaries), and only what is left is tested. So "Password (2019) [password: 123]" with
    title "Password" still flags.
    """
    title_list = [titles] if isinstance(titles, str) else list(titles)
    text = _flag_text(name)
    for title in title_list:
        if is_blank(title):
            continue
        text = _without_title_once(text, trim(_flag_text(title)))
    return any(flag.search(text) for flag in _SUSPICIOUS_NAME_FLAGS)


def _without_title_once(text: str, title: str) -> str:
    """[text] with the first occurrence of [title] that stands as whole words (not glued to a letter or digit
    on either side) replaced by a space; [text] unchanged for a blank title.
    """
    if not title:
        return text
    start = 0
    while True:
        at = text.find(title, start)
        if at < 0:
            return text
        end = at + len(title)
        left_ok = at == 0 or not is_letter_or_digit(text[at - 1])
        right_ok = end == len(text) or not is_letter_or_digit(text[end])
        if left_ok and right_ok:
            return text[:at] + " " + text[end:]
        start = at + 1
