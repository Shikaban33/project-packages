package io.github.shikaban33.torrentengine

import io.github.shikaban33.torrentengine.gobind.torrentengine.Reader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.Closeable
import java.io.InputStream
import java.io.InterruptedIOException

/**
 * A seekable reader of one file of a torrent ([TorrentSession.openStream]).
 * Reads wait for the data to download; a read away from the last position is
 * a seek (the download moves there). Bytes are returned as soon as their
 * 16 KiB blocks arrive, before the whole piece is hash-checked, unless
 * [TorrentEngineConfig.verifiedReads] is set (then only checked pieces).
 *
 * One read at a time: reads from several threads are serialized. [close] may
 * be called from any thread and ends a read that is waiting.
 */
class TorrentStream internal constructor(
    private val reader: Reader,
    /** The file being read. */
    val file: TorrentFileInfo,
    private val onClose: (TorrentStream) -> Unit,
) : Closeable {
    @Volatile var isClosed: Boolean = false
        private set

    private val lock = Any()
    private var scratch = ByteArray(0)

    /** The file's length in bytes. */
    val size: Long get() = file.size

    /** How many bytes after the reading position are fetched ahead (the upper bound; it starts small after a seek). */
    fun setReadAhead(bytes: Long) {
        if (bytes > 0) ignoreErrors { reader.setReadahead(bytes) }
    }

    /**
     * Read-ahead as playing time: [seconds] of the file at its average bitrate
     * (size / [durationMs]), at least [minBytes] and at most [maxBytes].
     * Call it once the player knows the duration.
     */
    @JvmOverloads
    fun setReadAheadSeconds(seconds: Int, durationMs: Long, minBytes: Long = 16L shl 20, maxBytes: Long = 256L shl 20) {
        setReadAhead(readAheadForDuration(size, durationMs, seconds, minBytes, maxBytes))
    }

    /**
     * Reads up to [length] bytes at [position] into [buffer] from [offset],
     * waiting for them to download (for as long as it takes; also while the
     * network is not allowed). Returns the count (at least 1), or -1 at the end
     * of the file.
     *
     * @throws InterruptedIOException when the thread is interrupted while waiting.
     * @throws TorrentClosedException when the stream or its session is closed.
     */
    @JvmOverloads
    fun read(position: Long, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int {
        require(position >= 0) { "negative position" }
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size) { "bad offset/length" }
        if (length == 0) return 0
        if (position >= size) return -1
        while (true) {
            if (isClosed) throw TorrentClosedException()
            if (Thread.interrupted()) throw InterruptedIOException()
            val began = System.nanoTime()
            val n = try {
                if (offset == 0) {
                    reader.readAt(position, buffer, length.toLong(), READ_SLICE_MS)
                } else {
                    // gomobile copies whole arrays across: read into a scratch buffer and copy
                    synchronized(lock) {
                        val want = minOf(length, SCRATCH_BYTES)
                        if (scratch.size < want) scratch = ByteArray(want)
                        val got = reader.readAt(position, scratch, want.toLong(), READ_SLICE_MS)
                        if (got > 0) System.arraycopy(scratch, 0, buffer, offset, got.toInt())
                        got
                    }
                }
            } catch (e: Exception) {
                if (isClosed) throw TorrentClosedException()
                // The Go side reports a closed torrent this way
                throw TorrentClosedException(e.message ?: "read failed")
            }
            if (n > 0) return n.toInt()
            if (n < 0) return -1
            // Nothing yet (timeout slice, or a newer read took over): try again, without spinning
            if (System.nanoTime() - began < 20_000_000) {
                try {
                    Thread.sleep(20)
                } catch (_: InterruptedException) {
                    throw InterruptedIOException()
                }
            }
        }
    }

    /** [read] for coroutines: runs on [Dispatchers.IO], and cancelling the coroutine ends the wait. */
    suspend fun readSuspending(position: Long, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int =
        runInterruptible(Dispatchers.IO) { read(position, buffer, offset, length) }

    /** An [InputStream] over the file from [start] on (blocking; [InputStream.skip] seeks). Closing it closes this stream. */
    @JvmOverloads
    fun inputStream(start: Long = 0): InputStream = object : InputStream() {
        private var pos = start.coerceIn(0, size)
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = this@TorrentStream.read(pos, b, off, len)
            if (n > 0) pos += n
            return n
        }

        override fun skip(n: Long): Long {
            val to = (pos + maxOf(0L, n)).coerceAtMost(size)
            val skipped = to - pos
            pos = to
            return skipped
        }

        override fun available(): Int = 0

        override fun close() = this@TorrentStream.close()
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        ignoreErrors { reader.close() }
        onClose(this)
    }

    private companion object {
        /** How long one Go read waits: the latency of interrupts and close. */
        const val READ_SLICE_MS = 250L
        const val SCRATCH_BYTES = 256 * 1024
    }
}
