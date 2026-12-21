package io.github.shikaban33.torrentengine

import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * Where and how the engine may use the network.
 *
 * @property allowed false: the engine holds no socket at all (opened torrents
 *   stay open and wait; reads block until it is allowed again). Use it for
 *   "torrents only over a VPN" while no VPN is up.
 * @property bindAddresses local IP addresses (e.g. the VPN interface's
 *   "10.8.0.2", "fd00::2") every socket is bound to: peers over TCP and uTP,
 *   DHT, UDP and HTTP trackers, web seeds and [TorrentSource.TorrentUrl]
 *   downloads. Empty: any interface. When the list is not empty and has no
 *   address of a family (IPv4/IPv6), that family is switched off; when none
 *   of them is usable, the engine stays stopped ([TorrentEngine.problem]).
 */
data class NetworkPolicy(
    val allowed: Boolean = true,
    val bindAddresses: List<String> = emptyList(),
) {
    companion object {
        /** Any interface. */
        @JvmField val ANY = NetworkPolicy()

        /** No network at all. */
        @JvmField val BLOCKED = NetworkPolicy(allowed = false)
    }
}

/**
 * Which files of a torrent may be read, preloaded or served. Enforced in the
 * Go core too: nothing is ever downloaded for a file it refuses (apart from
 * the bytes of a neighbour that share a boundary piece, which BitTorrent
 * can't avoid; they never become a file on disk, see README "Safety").
 *
 * Only a file's **last** extension counts, so `movie.mkv.exe` is not a video.
 */
class FileFilter private constructor(
    /** Lower-case extensions without the dot; null = any file. */
    val extensions: Set<String>?,
) {
    /** Whether the file at [path] ("/" or "\" separated) may be streamed. */
    fun allows(path: String): Boolean = fileAllowed(path, extensions)

    override fun toString(): String = extensions?.joinToString(",", "FileFilter(", ")") ?: "FileFilter(any)"

    companion object {
        /** Video containers. */
        @JvmField
        val VIDEO_EXTENSIONS: Set<String> = setOf(
            "mkv", "mp4", "m4v", "avi", "webm", "mov", "ts", "wmv", "flv", "m2ts", "mts", "mpg", "mpeg", "vob",
        )

        /** Video files only (the default). */
        @JvmField val VIDEO = FileFilter(VIDEO_EXTENSIONS)

        /** Any file. */
        @JvmField val ANY = FileFilter(null)

        /** Files whose last extension is one of [extensions] ("mkv", ".MP4", ...). At least one is required. */
        @JvmStatic
        fun extensions(extensions: Collection<String>): FileFilter {
            val set = normalizeExtensions(extensions)
            require(set.isNotEmpty()) { "at least one extension is required (use FileFilter.ANY for any file)" }
            return FileFilter(set)
        }

        @JvmStatic
        fun extensions(vararg extensions: String): FileFilter = extensions(extensions.asList())
    }
}

/**
 * The engine's settings, fixed at [TorrentEngine.create].
 *
 * @property cacheDir piece data: one `<infohash>.go` folder per torrent (see
 *   [TorrentSession.cacheEntry]). The engine never deletes it on its own:
 *   prune it yourself (keep the entries of open sessions), or close sessions
 *   with `deleteData = true`.
 * @property stateDir saved `.torrent` metadata (`meta/`) and the DHT routing
 *   table, so a reopened torrent and the next start are fast.
 * @property fileFilter files that may be streamed; default: videos only.
 * @property network the network policy at start; change it with
 *   [TorrentEngine.setNetwork] or [networkUpdates].
 * @property networkUpdates optional stream of policies the engine follows
 *   (e.g. a VPN monitor); collected until [TorrentEngine.close].
 * @property uploadLimitKbps upload limit in KB/s, 0 = none. The engine uploads
 *   only while it downloads (no seeding of complete torrents).
 * @property maxConnectionsPerTorrent peer connections per torrent.
 * @property readAheadBytes default upper bound of what a [TorrentStream]
 *   fetches after its reading position (it starts small after a seek and grows).
 * @property extraTrackers announce URLs (udp, http, https) added to every torrent.
 * @property debugLogging the Go library's debug output (to stderr / logcat).
 * @property verifiedReads true: streams return only hash-checked data (whole
 *   verified pieces), so a bad peer's bytes never reach the player, at the
 *   cost of waiting for a whole piece at the start and after every seek.
 *   false (default): bytes are returned as soon as their 16 KiB blocks
 *   arrive, before the hash check; a bad peer can cause a playback glitch.
 */
data class TorrentEngineConfig(
    val cacheDir: File,
    val stateDir: File,
    val fileFilter: FileFilter = FileFilter.VIDEO,
    val network: NetworkPolicy = NetworkPolicy.ANY,
    val networkUpdates: Flow<NetworkPolicy>? = null,
    val uploadLimitKbps: Int = 0,
    val maxConnectionsPerTorrent: Int = 50,
    val readAheadBytes: Long = 32L shl 20,
    val extraTrackers: List<String> = emptyList(),
    val debugLogging: Boolean = false,
    val verifiedReads: Boolean = false,
)
