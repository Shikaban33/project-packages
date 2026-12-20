package io.github.shikaban33.torrentengine

import android.util.Log
import io.github.shikaban33.torrentengine.gobind.torrentengine.Client
import io.github.shikaban33.torrentengine.gobind.torrentengine.Torrent
import io.github.shikaban33.torrentengine.gobind.torrentengine.Torrentengine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.IOException

/** The engine failed to open a torrent or to read (bad source, network refused, ...). */
open class TorrentEngineException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The session, stream or engine was closed. */
class TorrentClosedException(message: String = "closed") : TorrentEngineException(message)

/**
 * A BitTorrent streaming engine: open any torrent ([TorrentSource]), list its
 * files, and read any allowed file at any position while it downloads
 * ([TorrentSession.openStream]), or hand a player a loopback URL
 * ([TorrentSession.streamUrl]).
 *
 * One engine per process is the intended use. The Go core (and its native
 * library) starts with the first [open], not at [create]. All blocking calls
 * (`*Blocking`, [TorrentStream.read]) must run off the main thread; the
 * suspend functions switch to [Dispatchers.IO] themselves.
 *
 * ```
 * val engine = TorrentEngine.create(TorrentEngineConfig(cacheDir = File(cacheDir, "torrents"), stateDir = File(filesDir, "torrent-state")))
 * val session = engine.open(TorrentSource.Magnet("magnet:?xt=urn:btih:..."))
 * session.awaitMetadata()
 * val file = session.largestStreamableFile() ?: error("no video")
 * player.setMediaItem(MediaItem.fromUri(session.streamUrl(file.index)))
 * ```
 */
class TorrentEngine private constructor(val config: TorrentEngineConfig) : Closeable {
    private val lock = Any()
    private var client: Client? = null
    @Volatile private var closed = false
    @Volatile private var policy: NetworkPolicy = config.network
    @Volatile private var uploadLimitKbps: Int = config.uploadLimitKbps
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = HashMap<String, MutableList<TorrentSession>>()
    private var server: StreamServer? = null

    init {
        config.networkUpdates?.let { updates ->
            scope.launch {
                updates.collect {
                    try {
                        setNetwork(it)
                    } catch (e: Exception) {
                        // Keep following the updates; the next one may work
                        Log.w(LOG_TAG, "network policy not applied", e)
                    }
                }
            }
        }
    }

    /** The network policy in force. */
    val network: NetworkPolicy get() = policy

    /**
     * Changes the network policy. `allowed = false` closes every socket at
     * once (sessions stay open and their reads wait); new bind addresses
     * rebuild the sockets on them before anything is sent.
     */
    fun setNetwork(policy: NetworkPolicy) {
        this.policy = policy
        val c = synchronized(lock) { client } ?: return
        c.setNetwork(policy.allowed, policy.bindAddresses.joinToString(","))
    }

    /** Upload limit in KB/s, 0 = none. */
    fun setUploadLimit(kbps: Int) {
        uploadLimitKbps = kbps
        synchronized(lock) { client }?.setUploadLimit(kbps.coerceAtLeast(0).toLong())
    }

    /** Whether the Go core has sockets now (started, and the network is allowed). */
    val isRunning: Boolean get() = synchronized(lock) { client }?.running() ?: false

    /**
     * Why the core isn't running although the network is allowed (e.g. the bind
     * address is gone), or else the last internal error (a Go panic the core
     * recovered from) since it last started; null when fine.
     */
    val problem: String? get() = synchronized(lock) { client }?.problem()?.ifEmpty { null }

    /** Opens [source] (or joins the session already open on that torrent). Never waits for peers. */
    suspend fun open(source: TorrentSource, trackers: List<String> = emptyList()): TorrentSession =
        withContext(Dispatchers.IO) { openBlocking(source, trackers) }

    /**
     * Blocking [open]: returns once the torrent is in the engine; metadata may
     * arrive later ([TorrentSession.awaitMetadata]). [trackers]: extra announce
     * URLs for this torrent. A [TorrentSource.TorrentUrl] blocks for its download.
     * Each call returns a new [TorrentSession]; the torrent stays in the engine
     * until every session on it is closed.
     */
    fun openBlocking(source: TorrentSource, trackers: List<String> = emptyList()): TorrentSession {
        val c = client()
        val lines = trackerLines(config.extraTrackers + trackers)
        val torrent: Torrent = try {
            when (source) {
                is TorrentSource.Magnet -> {
                    val meta = source.metadata?.takeIf { it.isNotEmpty() }
                    if (meta == null) {
                        c.open(source.uri, null, lines)
                    } else {
                        // Metadata that isn't this magnet's torrent: open the magnet alone
                        runCatching { c.open(source.uri, meta, lines) }.getOrElse { c.open(source.uri, null, lines) }
                    }
                }
                is TorrentSource.TorrentBytes -> c.open("", source.bytes, lines)
                is TorrentSource.TorrentFile -> {
                    val f = source.file
                    if (!f.isFile || f.length() > MAX_TORRENT_FILE_BYTES) throw TorrentEngineException("not a .torrent file: $f")
                    c.open("", f.readBytes(), lines)
                }
                is TorrentSource.TorrentUrl -> c.openURL(source.url, lines, source.timeoutMs.coerceAtLeast(1))
                is TorrentSource.InfoHash -> {
                    val magnet = magnetForInfoHash(source.hash) ?: throw TorrentEngineException("not an info hash: ${source.hash}")
                    c.open(magnet, null, lines)
                }
            }
        } catch (e: TorrentEngineException) {
            throw e
        } catch (e: Exception) {
            throw TorrentEngineException(e.message ?: "can't open the torrent", e)
        }
        val session = TorrentSession(this, torrent, torrent.infoHash())
        synchronized(lock) {
            if (closed) {
                ignoreErrors { torrent.close(false) }
                throw TorrentClosedException("engine closed")
            }
            sessions.getOrPut(session.infoHash) { ArrayList() } += session
        }
        return session
    }

    /** Saves what makes the next start fast (the DHT routing table). Never throws. */
    fun saveState() {
        ignoreErrors { synchronized(lock) { client }?.saveState() }
    }

    /** Saves state and stops everything: sessions, streams, the HTTP server. Data stays on disk. */
    override fun close() {
        val (c, all, srv) = synchronized(lock) {
            if (closed) return
            closed = true
            val all = sessions.values.flatten()
            sessions.clear()
            Triple(client.also { client = null }, all, server.also { server = null })
        }
        scope.cancel()
        ignoreErrors { srv?.close() }
        all.forEach { ignoreErrors { it.close() } }
        c?.let {
            ignoreErrors { it.saveState() }
            ignoreErrors { it.close() }
        }
    }

    // ── Internal ─────────────────────────────────────────────────────────────

    private fun client(): Client = synchronized(lock) {
        if (closed) throw TorrentClosedException("engine closed")
        client ?: run {
            val p = policy
            val cfg = Torrentengine.newConfig().apply {
                dataDir = config.cacheDir.apply { mkdirs() }.path
                metaDir = File(config.stateDir, "meta").path
                stateDir = config.stateDir.path
                uploadLimitKbps = this@TorrentEngine.uploadLimitKbps.coerceAtLeast(0).toLong()
                networkAllowed = p.allowed
                bindAddresses = p.bindAddresses.joinToString(",")
                allowedExtensions = extensionList(config.fileFilter)
                maxConnections = config.maxConnectionsPerTorrent.coerceAtLeast(1).toLong()
                readaheadBytes = config.readAheadBytes.coerceAtLeast(1L shl 20)
                verifiedReads = config.verifiedReads
                debug = config.debugLogging
            }
            val c = try {
                Torrentengine.newClient(cfg)
            } catch (e: Exception) {
                throw TorrentEngineException(e.message ?: "can't start the engine", e)
            }
            client = c
            // The policy may have changed while the client was being made
            val now = policy
            if (now != p) c.setNetwork(now.allowed, now.bindAddresses.joinToString(","))
            c
        }
    }

    internal fun sessionClosed(session: TorrentSession) {
        synchronized(lock) {
            val list = sessions[session.infoHash] ?: return
            list.remove(session)
            if (list.isEmpty()) sessions.remove(session.infoHash)
        }
    }

    /** A live session on [infoHash], for the HTTP server. */
    internal fun liveSession(infoHash: String): TorrentSession? = synchronized(lock) {
        sessions[infoHash]?.lastOrNull { !it.isClosed }
    }

    internal fun server(): StreamServer = synchronized(lock) {
        if (closed) throw TorrentClosedException("engine closed")
        server ?: StreamServer(this).also { server = it }
    }

    companion object {
        private const val MAX_TORRENT_FILE_BYTES = 16L shl 20
        private const val LOG_TAG = "TorrentEngine"

        /** Makes an engine. Cheap: nothing starts until the first [open]. */
        @JvmStatic
        fun create(config: TorrentEngineConfig): TorrentEngine = TorrentEngine(config)
    }
}
