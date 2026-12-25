"""Picking among a few candidates opened side by side (a live probe): the app opens them in its torrent
engine for a few seconds, scores each with :func:`probe_score` and lets :func:`pick_probed` choose.
Port of ``Probe.kt`` (Kotlin ``Long`` arithmetic, wrapping included).
"""

from __future__ import annotations

from collections.abc import Sequence

from ._jvm import i64

#: A later candidate wins on bytes only with at least this many times the current pick's bytes...
PROBE_BYTES_FACTOR = 3

#: ...and at least this many bytes (a few KB either way is noise).
PROBE_MIN_BYTES = 1 << 20

#: The probe can end early once its pick has this much and PROBE_BYTES_FACTOR times everyone else.
PROBE_CLEAR_BYTES = 4 << 20


def probe_score(peers: int, bytes: int, has_metadata: bool) -> int:  # noqa: A002
    """One candidate's health as one number: 0 = dead (no metadata or no peer), else 1 + bytes received.
    :func:`probe_bytes` reads the bytes back.
    """
    if not has_metadata or peers <= 0:
        return 0
    return i64(1 + max(bytes, 0))


def probe_bytes(score: int) -> int:
    """Bytes in a :func:`probe_score` (0 for a dead one)."""
    return max(i64(score - 1), 0)


def pick_probed(scores: Sequence[int]) -> int:
    """The candidate to play, given [scores] in candidate order (best first by quality, seeders and trust).
    The order stands unless a later one is clearly healthier:

    - the earliest live one (metadata and peers) beats dead ones before it;
    - after that, a later one wins only with ≥ PROBE_BYTES_FACTOR × the current pick's bytes and
      ≥ PROBE_MIN_BYTES (never for a small difference).

    Nobody live: the first (the order's pick).
    """
    best = next((i for i, s in enumerate(scores) if s > 0), -1)
    if best < 0:
        return 0
    for j in range(best + 1, len(scores)):
        b = probe_bytes(scores[j])
        if scores[j] > 0 and b >= PROBE_MIN_BYTES and b >= i64(probe_bytes(scores[best]) * PROBE_BYTES_FACTOR):
            best = j
    return best


def probe_clear(scores: Sequence[int]) -> bool:
    """The probe can stop: its pick has ≥ PROBE_CLEAR_BYTES and ≥ PROBE_BYTES_FACTOR × every other's bytes."""
    if not scores:
        return False
    winner = pick_probed(scores)
    b = probe_bytes(scores[winner])
    if scores[winner] <= 0 or b < PROBE_CLEAR_BYTES:
        return False
    return all(i == winner or i64(probe_bytes(scores[i]) * PROBE_BYTES_FACTOR) <= b for i in range(len(scores)))
