package io.github.shikaban33.releasepicker

// Picking among a few candidates opened side by side (a live probe): the app opens them in its
// torrent engine for a few seconds, scores each with [probeScore] and lets [pickProbed] choose.

/** A later candidate wins on bytes only with at least this many times the current pick's bytes... */
const val PROBE_BYTES_FACTOR = 3

/** ...and at least this many bytes (a few KB either way is noise). */
const val PROBE_MIN_BYTES = 1L shl 20

/** The probe can end early once its pick has this much and [PROBE_BYTES_FACTOR] times everyone else. */
const val PROBE_CLEAR_BYTES = 4L shl 20

/**
 * One candidate's health as one number: 0 = dead (no metadata or no peer),
 * else 1 + bytes received. [probeBytes] reads the bytes back.
 */
fun probeScore(peers: Int, bytes: Long, hasMetadata: Boolean): Long =
    if (!hasMetadata || peers <= 0) 0L else 1L + bytes.coerceAtLeast(0)

/** Bytes in a [probeScore] (0 for a dead one). */
fun probeBytes(score: Long): Long = (score - 1).coerceAtLeast(0)

/**
 * The candidate to play, given [scores] in candidate order (best first by
 * quality, seeders and trust). The order stands unless a later one is clearly
 * healthier:
 * - the earliest live one (metadata and peers) beats dead ones before it;
 * - after that, a later one wins only with ≥ [PROBE_BYTES_FACTOR] × the
 *   current pick's bytes and ≥ [PROBE_MIN_BYTES] (never for a small difference).
 * Nobody live: the first (the order's pick).
 */
fun pickProbed(scores: List<Long>): Int {
    var best = scores.indexOfFirst { it > 0 }
    if (best < 0) return 0
    for (j in best + 1 until scores.size) {
        val bytes = probeBytes(scores[j])
        if (scores[j] > 0 && bytes >= PROBE_MIN_BYTES && bytes >= probeBytes(scores[best]) * PROBE_BYTES_FACTOR) best = j
    }
    return best
}

/** The probe can stop: its pick has ≥ [PROBE_CLEAR_BYTES] and ≥ [PROBE_BYTES_FACTOR] × every other's bytes. */
fun probeClear(scores: List<Long>): Boolean {
    if (scores.isEmpty()) return false
    val winner = pickProbed(scores)
    val bytes = probeBytes(scores[winner])
    if (scores[winner] <= 0 || bytes < PROBE_CLEAR_BYTES) return false
    return scores.indices.all { it == winner || probeBytes(scores[it]) * PROBE_BYTES_FACTOR <= bytes }
}
