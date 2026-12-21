package io.github.shikaban33.torrentengine

import io.github.shikaban33.torrentengine.gobind.torrentengine.Torrent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.Collections

/** A file of a torrent. [streamable]: the engine's [FileFilter] allows it and it isn't empty. */
data class TorrentFileInfo(
    val index: Int,
    /** Path inside the torrent, "/" separated, starting with the torrent's name. */
    val path: String,
    val size: Long,
    val streamable: Boolean,
) {
    /** The last path segment. */
    val name: String get() = fileNameOf(path)
}

/** A snapshot of a torrent's state. Times are milliseconds after the torrent was opened; null = not yet. */
data class TorrentStats(
    val hasMetadata: Boolean,
    /** Where the metadata came from: "cache" (saved earlier), "torrent" (given at open), "peers"; null before. */
    val metadataSource: String?,
    val peers: Int,
    val seeds: Int,
    val downloadBytesPerSecond: Long,
    val bytesCompleted: Long,
    val totalBytes: Long,
    val metadataMs: Long?,
    val firstPeerMs: Long?,
    /** The first readable bytes (blocks, not a whole piece). */
    val firstDataMs: Long?,
    /** The network is not allowed, or the core could not start: nothing is sent or fetched. */
    val waitingForNetwork: Boolean,
    /** Why the core isn't running ([TorrentEngine.problem]); null when fine. */
    val problem: String?,
)

/**
 * Fetches parts of a file ahead of the player (see [TorrentSession.preload]).
 * What it fetched stays in the cache after [cancel].
 */
class Preload internal constructor(private val go: io.github.shikaban33.torrentengine.gobind.torrentengine.Preload) {
    /** Bytes the preload set out to fetch. */
    val totalBytes: Long get() = runCatching { go.totalBytes() }.getOrDefault(0)

    /** Bytes of it that are here. */
    val doneBytes: Long get() = runCatching { go.doneBytes() }.getOrDefault(0)

    /** Bytes readable from the file's start (urgent preloads with a head; 0 for background ones). */
    val headBytes: Long get() = runCatching { go.headBytes() }.getOrDefault(0)

    val isDone: Boolean get() = runCatching { go.done() }.getOrDefault(false)

    fun cancel() {
        ignoreErrors { go.cancel() }
    }
}

/**
 * One opened torrent. Get it from [TorrentEngine.open]; [close] it when done.
 * Thread-safe.
 */
class TorrentSession internal constructor(
    private val engine: TorrentEngine,
    private val torrent: Torrent,
    /** The v1 info hash, lowercase hex. */
    val infoHash: String,
) : Closeable {
    @Volatile var isClosed: Boolean = false
        private set

    private val streams: MutableSet<TorrentStream> = Collections.synchronizedSet(HashSet())
    private val preloads: MutableSet<Preload> = Collections.synchronizedSet(HashSet())

    val hasMetadata: Boolean get() = !isClosed && runCatching { torrent.hasMetadata() }.getOrDefault(false)

    /** Waits up to [timeoutMs] for the metadata; true once known, false on timeout or close. Cancellable. */
    suspend fun awaitMetadata(timeoutMs: Long = Long.MAX_VALUE): Boolean = withContext(Dispatchers.IO) {
        val end = if (timeoutMs == Long.MAX_VALUE) Long.MAX_VALUE else System.currentTimeMillis() + timeoutMs
        var known = false
        while (!known) {
            ensureActive()
            if (isClosed) break
            val left = end - System.currentTimeMillis()
            if (left <= 0) {
                known = hasMetadata
                break
            }
            // Short slices, so cancellation is noticed quickly
            val began = System.currentTimeMillis()
            known = runCatching { torrent.waitMetadata(minOf(left, WAIT_SLICE_MS)) }.getOrDefault(false)
            // A wait that came back at once without metadata (torrent closing): don't spin
            if (!known && System.currentTimeMillis() - began < 20) delay(100)
        }
        known
    }

    /** Blocking [awaitMetadata]. */
    fun awaitMetadataBlocking(timeoutMs: Long): Boolean =
        !isClosed && runCatching { torrent.waitMetadata(timeoutMs.coerceAtLeast(0)) }.getOrDefault(false)

    /** The torrent's name (from the magnet's dn before metadata); null if unknown. */
    val name: String? get() = runCatching { torrent.name() }.getOrNull()?.ifEmpty { null }

    /** Every file of the torrent, in torrent order; empty before metadata. */
    fun files(): List<TorrentFileInfo> {
        if (!hasMetadata) return emptyList()
        val filter = engine.config.fileFilter
        val n = torrent.numFiles().toInt()
        return (0 until n).map { i ->
            val path = torrent.filePath(i.toLong())
            val size = torrent.fileSize(i.toLong())
            TorrentFileInfo(i, path, size, streamable = size > 0 && filter.allows(path))
        }
    }

    /** The files that may be streamed, in torrent order. */
    fun streamableFiles(): List<TorrentFileInfo> = files().filter { it.streamable }

    /** The largest streamable file (usually the movie); null if none or before metadata. */
    fun largestStreamableFile(): TorrentFileInfo? = streamableFiles().maxByOrNull { it.size }

    /** Piece size in bytes (0 before metadata). */
    val pieceLength: Long get() = runCatching { torrent.pieceLength() }.getOrDefault(0)

    /** Downloaded and verified bytes of a file. */
    fun fileBytesCompleted(fileIndex: Int): Long = runCatching { torrent.fileBytesCompleted(fileIndex.toLong()) }.getOrDefault(0)

    /**
     * A seekable reader of one file. Fetches nothing until its first read;
     * then it fetches from the reading position on, with a read-ahead of up
     * to [readAheadBytes]. Close it when done. Needs metadata.
     *
     * @throws TorrentEngineException if the file doesn't exist, isn't allowed by the [FileFilter], or there is no metadata yet.
     */
    @JvmOverloads
    fun openStream(fileIndex: Int, readAheadBytes: Long = engine.config.readAheadBytes): TorrentStream {
        if (isClosed) throw TorrentClosedException()
        val file = files().getOrNull(fileIndex) ?: throw TorrentEngineException(
            if (hasMetadata) "no file $fileIndex" else "no metadata yet",
        )
        val reader = try {
            torrent.newReader(fileIndex.toLong())
        } catch (e: Exception) {
            throw TorrentEngineException(e.message ?: "can't read the file", e)
        }
        val stream = TorrentStream(reader, file) { streams -= it }
        if (readAheadBytes > 0) stream.setReadAhead(readAheadBytes)
        streams += stream
        if (isClosed) {
            stream.close()
            throw TorrentClosedException()
        }
        return stream
    }

    /**
     * Fetches the first [headBytes] and last [tailBytes] of a file, and
     * [resumeBytes] from [resumeAt] (a resume point; 0 for none), before
     * anything reads it. Players read the end of a file early (MKV cues, MP4
     * index), so a tail of a few MB makes the start faster.
     *
     * [background] = false: fetched like a playing stream, for the file about
     * to play. true: fetched below everything a reader wants (the next episode).
     */
    @JvmOverloads
    fun preload(
        fileIndex: Int,
        headBytes: Long,
        tailBytes: Long = DEFAULT_TAIL_BYTES,
        resumeAt: Long = 0,
        resumeBytes: Long = 0,
        background: Boolean = false,
    ): Preload {
        if (isClosed) throw TorrentClosedException()
        val go = try {
            torrent.preload(fileIndex.toLong(), headBytes, tailBytes, resumeAt, resumeBytes, background)
        } catch (e: Exception) {
            throw TorrentEngineException(e.message ?: "can't preload the file", e)
        }
        return Preload(go).also { preloads += it }
    }

    /** A snapshot of the torrent's state. The download speed is measured between calls (about once a second). */
    fun stats(): TorrentStats {
        val s = runCatching { torrent.stats() }.getOrNull()
            ?: return TorrentStats(false, null, 0, 0, 0, 0, 0, null, null, null, waitingForNetwork = false, problem = null)
        return TorrentStats(
            hasMetadata = s.hasMetadata,
            metadataSource = s.metadataFrom.ifEmpty { null },
            peers = s.peers.toInt(),
            seeds = s.seeds.toInt(),
            downloadBytesPerSecond = s.downloadBytesPerSecond,
            bytesCompleted = s.bytesCompleted,
            totalBytes = s.totalBytes,
            metadataMs = s.metadataMs.takeIf { it >= 0 },
            firstPeerMs = s.firstPeerMs.takeIf { it >= 0 },
            firstDataMs = s.firstDataMs.takeIf { it >= 0 },
            waitingForNetwork = s.waitingForNetwork,
            problem = s.problem.ifEmpty { null },
        )
    }

    /** [stats] every [intervalMs] until the session closes (or the collector stops). */
    fun statsFlow(intervalMs: Long = 1000): Flow<TorrentStats> = flow {
        while (!isClosed) {
            emit(stats())
            delay(intervalMs.coerceAtLeast(100))
        }
    }.flowOn(Dispatchers.IO)

    /** Asks the trackers for peers again (e.g. when stuck with no peers). */
    fun reannounce() {
        ignoreErrors { torrent.reannounce() }
    }

    /** The torrent's folder name in [TorrentEngineConfig.cacheDir] ("<infohash>.go"): keep it when pruning the cache. */
    val cacheEntry: String get() = runCatching { torrent.cacheEntry() }.getOrDefault("$infoHash.go")

    /**
     * A URL any player can stream the file from:
     * `http://127.0.0.1:<port>/<token>/<infohash>/<index>/<percent-encoded name>`.
     * Range requests (seeking) are supported; reads wait for the data. Only
     * this device can connect, and the random token keeps other apps from
     * guessing it. The URL works while this torrent has an open session.
     * A newer request for the same file ends an older one (a player's seek).
     * Needs metadata.
     *
     * @throws TorrentEngineException if the file doesn't exist or isn't streamable.
     */
    fun streamUrl(fileIndex: Int): String {
        if (isClosed) throw TorrentClosedException()
        val file = files().getOrNull(fileIndex) ?: throw TorrentEngineException(
            if (hasMetadata) "no file $fileIndex" else "no metadata yet",
        )
        if (!file.streamable) throw TorrentEngineException("file not streamable: ${file.path}")
        return engine.server().url(infoHash, file)
    }

    /**
     * Closes this session: its streams and preloads stop. When it was the
     * last session on the torrent, the torrent leaves the engine, and
     * [deleteData] also removes its downloaded data (the saved metadata stays).
     */
    fun close(deleteData: Boolean) {
        synchronized(this) {
            if (isClosed) return
            isClosed = true
        }
        synchronized(streams) { streams.toList() }.forEach { it.close() }
        synchronized(preloads) { preloads.toList() }.forEach { it.cancel() }
        preloads.clear()
        engine.sessionClosed(this)
        ignoreErrors { torrent.close(deleteData) }
    }

    /** [close] keeping the data. */
    override fun close() = close(deleteData = false)

    companion object {
        /** A tail that covers the index of nearly every MKV/MP4 file. */
        const val DEFAULT_TAIL_BYTES = 4L shl 20
        private const val WAIT_SLICE_MS = 500L
    }
}
