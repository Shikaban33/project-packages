package io.github.shikaban33.torrentengine

// Pure helpers: plain values in and out, no Android or native calls, so JVM
// unit tests can cover them.

/** "mkv", ".MP4 " → {"mkv", "mp4"}; blanks dropped. */
internal fun normalizeExtensions(extensions: Collection<String>): Set<String> =
    extensions.map { it.trim().removePrefix(".").lowercase() }.filter { it.isNotEmpty() }.toSet()

/** Same rule as the Go core's fileAllowed: only the last extension counts; null = any file. */
internal fun fileAllowed(path: String, extensions: Set<String>?): Boolean {
    if (extensions == null) return true
    val name = path.replace('\\', '/').substringAfterLast('/')
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext.isNotEmpty() && ext in extensions
}

/** The comma-separated list the Go core takes ("" = any file). */
internal fun extensionList(filter: FileFilter): String = filter.extensions?.sorted()?.joinToString(",").orEmpty()

private val HEX_HASH = Regex("[0-9a-fA-F]{40}")
private val BASE32_HASH = Regex("[A-Za-z2-7]{32}")

/** A bare-hash magnet for a v1 info hash (40 hex or 32 base32 characters); null if [hash] is neither. */
internal fun magnetForInfoHash(hash: String): String? {
    val h = hash.trim()
    return when {
        HEX_HASH.matches(h) -> "magnet:?xt=urn:btih:${h.lowercase()}"
        BASE32_HASH.matches(h) -> "magnet:?xt=urn:btih:${h.uppercase()}"
        else -> null
    }
}

/** Announce URLs, one per line, for the Go core: only udp, http and https; duplicates and blanks dropped. */
internal fun trackerLines(trackers: List<String>): String =
    trackers.map { it.trim() }
        .filter { t -> t.isNotEmpty() && listOf("udp://", "http://", "https://").any { t.startsWith(it, ignoreCase = true) } }
        .distinct()
        .joinToString("\n")

/** The file name (last path segment) of a torrent path. */
internal fun fileNameOf(path: String): String = path.replace('\\', '/').substringAfterLast('/')

// ── Loopback HTTP server ─────────────────────────────────────────────────────

/**
 * [s] percent-encoded as one URL path segment: every byte of its UTF-8 form
 * except the unreserved characters (A-Z a-z 0-9 - . _ ~) becomes %XX. Spaces,
 * brackets, '#', '?', '%' and non-ASCII names are all safe for any player.
 */
internal fun encodePathSegment(s: String): String {
    val out = StringBuilder(s.length + 16)
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt() and 0xff
        val ch = c.toChar()
        if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
            out.append(ch)
        } else {
            out.append('%').append(HEX_DIGITS[c shr 4]).append(HEX_DIGITS[c and 0xf])
        }
    }
    return out.toString()
}

private const val HEX_DIGITS = "0123456789ABCDEF"

/** The path of a stream URL: /<token>/<infohash>/<fileIndex>/<encoded file name>. */
internal fun streamPath(token: String, infoHash: String, fileIndex: Int, fileName: String): String =
    "/$token/$infoHash/$fileIndex/${encodePathSegment(fileName.ifEmpty { "file" })}"

/** What a request path asks for. */
internal data class StreamTarget(val token: String, val infoHash: String, val fileIndex: Int)

/** Parses a request target made by [streamPath] (the name segment is ignored; a query is dropped); null if malformed. */
internal fun parseStreamPath(target: String): StreamTarget? {
    val path = target.substringBefore('?').substringBefore('#')
    val parts = path.trim('/').split('/')
    if (parts.size < 3 || parts.size > 4) return null
    val index = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
    if (parts[0].isEmpty() || !HEX_HASH.matches(parts[1])) return null
    return StreamTarget(parts[0], parts[1].lowercase(), index)
}

private val RANGE_HEADER = Regex("""bytes=(\d*)-(\d*)""")

/** Bytes [start]..[end] (inclusive) to send; [partial] when a Range header asked for them (206). */
internal data class ByteRange(val start: Long, val end: Long, val partial: Boolean)

/**
 * The part of a [size]-byte file a Range header ([range], null when absent)
 * asks for: one "bytes=a-b", "bytes=a-" or "bytes=-n" range. Null when it
 * can't be served (416): malformed, several ranges, starting past the end,
 * or an empty file asked for a range.
 */
internal fun parseByteRange(range: String?, size: Long): ByteRange? {
    if (range == null) return ByteRange(0, size - 1, partial = false)
    val match = RANGE_HEADER.matchEntire(range.trim()) ?: return null
    val (from, to) = match.destructured
    var start: Long
    var end = size - 1
    if (from.isEmpty()) {
        // "bytes=-N": the last N bytes
        val n = to.toLongOrNull() ?: return null
        if (n <= 0) return null
        start = maxOf(0L, size - n)
    } else {
        start = from.toLongOrNull() ?: return null
        if (to.isNotEmpty()) end = minOf(end, to.toLongOrNull() ?: return null)
    }
    if (start >= size || start > end) return null
    return ByteRange(start, end, partial = true)
}

/** The response header for sending [range] of a [size]-byte file named [fileName]. */
internal fun responseHeader(range: ByteRange, size: Long, fileName: String): String = buildString {
    append(if (range.partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
    append("Content-Type: ${mimeTypeOf(fileName)}\r\n")
    append("Accept-Ranges: bytes\r\n")
    append("Content-Length: ${if (size <= 0) 0 else range.end - range.start + 1}\r\n")
    if (range.partial) append("Content-Range: bytes ${range.start}-${range.end}/$size\r\n")
    append("Cache-Control: no-store\r\n")
    append("Connection: close\r\n\r\n")
}

/** A body-less response ([size]: the file size, for a 416's Content-Range). */
internal fun statusHeader(status: String, size: Long? = null): String {
    val extra = if (size != null) "Content-Range: bytes */$size\r\n" else ""
    return "HTTP/1.1 $status\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n"
}

/** A MIME type players accept for [name]'s extension; application/octet-stream when unknown. */
internal fun mimeTypeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "mkv" -> "video/x-matroska"
    "mp4", "m4v" -> "video/mp4"
    "webm" -> "video/webm"
    "avi" -> "video/x-msvideo"
    "mov" -> "video/quicktime"
    "ts", "m2ts", "mts" -> "video/mp2t"
    "mpg", "mpeg", "vob" -> "video/mpeg"
    "wmv" -> "video/x-ms-wmv"
    "flv" -> "video/x-flv"
    "mp3" -> "audio/mpeg"
    "flac" -> "audio/flac"
    "m4a" -> "audio/mp4"
    "ogg", "oga" -> "audio/ogg"
    "opus" -> "audio/opus"
    "srt" -> "application/x-subrip"
    "vtt" -> "text/vtt"
    "ass", "ssa" -> "text/x-ssa"
    else -> "application/octet-stream"
}

// ── Reads ────────────────────────────────────────────────────────────────────

/** Bytes to read ahead for [seconds] of a file of [fileSize] bytes lasting [durationMs], within [min]..[max]. */
internal fun readAheadForDuration(fileSize: Long, durationMs: Long, seconds: Int, min: Long, max: Long): Long {
    if (durationMs <= 0 || fileSize <= 0 || seconds <= 0) return min
    val bytesPerSecond = fileSize * 1000.0 / durationMs
    return (bytesPerSecond * seconds).toLong().coerceIn(min, maxOf(min, max))
}

// ── Errors ───────────────────────────────────────────────────────────────────

/** Runs [block] and drops any exception: for close, cancel and cleanup calls whose failure changes nothing. */
internal inline fun ignoreErrors(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
        // nothing to do: the thing is gone or going anyway
    }
}
