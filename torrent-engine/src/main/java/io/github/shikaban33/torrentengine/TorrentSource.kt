package io.github.shikaban33.torrentengine

import java.io.File

/** What to open: any torrent, from any of these. */
sealed class TorrentSource {
    /**
     * A magnet link. [metadata]: the bytes of this torrent's .torrent file if
     * you already have them (e.g. saved earlier): the metadata fetch from
     * peers is skipped. If they turn out not to be this magnet's torrent, the
     * magnet is opened alone.
     */
    class Magnet @JvmOverloads constructor(val uri: String, val metadata: ByteArray? = null) : TorrentSource() {
        override fun toString(): String = "Magnet($uri${if (metadata != null) ", metadata=${metadata.size} B" else ""})"
    }

    /** The bytes of a .torrent file. */
    class TorrentBytes(val bytes: ByteArray) : TorrentSource() {
        override fun toString(): String = "TorrentBytes(${bytes.size} B)"
    }

    /** A .torrent file on disk. */
    data class TorrentFile(val file: File) : TorrentSource()

    /**
     * A .torrent file at an http(s) URL. It is downloaded by the engine
     * itself, under the same network policy as every other socket (refused
     * while the network isn't allowed, bound to the bind addresses). A redirect
     * to a magnet link opens that magnet.
     */
    data class TorrentUrl @JvmOverloads constructor(val url: String, val timeoutMs: Long = 30_000) : TorrentSource()

    /** A v1 info hash: 40 hex or 32 base32 characters. Peers come from the DHT and [TorrentEngineConfig.extraTrackers]. */
    data class InfoHash(val hash: String) : TorrentSource()

    companion object {
        /**
         * Guesses the source from text: a magnet link, an http(s) URL, a bare
         * info hash, or a path to a .torrent file. Null when it is none of them.
         */
        @JvmStatic
        fun parse(text: String): TorrentSource? {
            val t = text.trim()
            return when {
                t.startsWith("magnet:", ignoreCase = true) -> Magnet(t)
                t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true) -> TorrentUrl(t)
                magnetForInfoHash(t) != null -> InfoHash(t)
                t.endsWith(".torrent", ignoreCase = true) && File(t).isFile -> TorrentFile(File(t))
                else -> null
            }
        }
    }
}
