package io.github.shikaban33.torrentengine

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.concurrent.thread

/**
 * The engine's HTTP server on 127.0.0.1 (one per engine, started by the first
 * [TorrentSession.streamUrl]). Serves any allowed file of any open session,
 * with Range support, so any player (ExoPlayer, VLC, a WebView) can stream
 * and seek. Reads wait for the data to download.
 *
 * Only this device can connect, and every URL carries a random token, so
 * other apps can't read streams by guessing the port. A newer request for a
 * file ends the older one still running (a player's seek), so an abandoned
 * connection doesn't keep asking for pieces nobody needs.
 */
internal class StreamServer(private val engine: TorrentEngine) : Closeable {
    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val token = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    @Volatile private var closed = false
    private val clients: MutableSet<Socket> = Collections.synchronizedSet(HashSet())
    /** The stream serving each file ("<infohash>/<index>") right now. */
    private val current = ConcurrentHashMap<String, TorrentStream>()
    private val workers = Executors.newFixedThreadPool(MAX_CONNECTIONS) { r ->
        Thread(r, "torrent-engine-http").apply { isDaemon = true }
    }

    init {
        thread(name = "torrent-engine-http-accept", isDaemon = true) {
            while (!closed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break // closed (anything thrown here would end the app: uncaught on this thread)
                }
                if (clients.size >= MAX_CONNECTIONS * 2) {
                    ignoreErrors { client.close() } // something is flooding us
                    continue
                }
                clients += client
                try {
                    workers.execute { serve(client) }
                } catch (_: RejectedExecutionException) {
                    clients -= client
                    ignoreErrors { client.close() }
                }
            }
        }
    }

    val port: Int get() = socket.localPort

    fun url(infoHash: String, file: TorrentFileInfo): String =
        "http://127.0.0.1:$port" + streamPath(token, infoHash, file.index, file.name)

    private fun serve(client: Socket) {
        // Everything is caught: an exception escaping a pool thread is uncaught and ends the app
        try {
            serveClient(client)
        } catch (_: Throwable) {
            // the connection is gone
        } finally {
            Thread.interrupted()
        }
    }

    private fun serveClient(client: Socket) {
        client.use {
            try {
                // The whole request header must arrive in time, not just each byte
                client.soTimeout = HEADER_TIMEOUT_MS
                // The header goes out in its own small write (each seek is a new connection)
                client.tcpNoDelay = true
                val deadline = System.currentTimeMillis() + HEADER_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val requestLine = readLine(input, deadline) ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input, deadline) ?: return
                    if (line.isEmpty()) break
                    if (headers.size >= MAX_HEADERS) return
                    val colon = line.indexOf(':')
                    if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
                client.soTimeout = 0
                respond(requestLine, headers, client.getOutputStream())
            } catch (_: IOException) {
                // the player closed the connection (seek, stop), or the stream closed
            } catch (_: RuntimeException) {
                // a torrent closed mid-read
            } catch (_: OutOfMemoryError) {
                // a read buffer when memory is short: drop this connection, the player reconnects
            } finally {
                clients -= client
            }
        }
    }

    private fun respond(requestLine: String, headers: Map<String, String>, out: OutputStream) {
        val parts = requestLine.split(' ')
        val method = parts.getOrNull(0)
        if (method != "GET" && method != "HEAD") return status(out, "405 Method Not Allowed")
        val target = parseStreamPath(parts.getOrNull(1).orEmpty())
        if (target == null || !MessageDigest.isEqual(target.token.toByteArray(), token.toByteArray())) {
            return status(out, "404 Not Found")
        }
        val session = engine.liveSession(target.infoHash) ?: return status(out, "404 Not Found")
        val file = session.files().getOrNull(target.fileIndex) ?: return status(out, "404 Not Found")
        if (!file.streamable) return status(out, "403 Forbidden")

        val size = file.size
        val range = parseByteRange(headers["range"], size) ?: return status(out, "416 Range Not Satisfiable", size)
        if (method == "HEAD" || size <= 0) {
            out.write(responseHeader(range, size, file.name).toByteArray(Charsets.US_ASCII))
            out.flush()
            return
        }
        val stream = try {
            session.openStream(file.index)
        } catch (_: IOException) {
            return status(out, "404 Not Found")
        }
        val key = "${target.infoHash}/${file.index}"
        // A newer request (the player seeked) ends the older one
        current.put(key, stream)?.close()
        try {
            out.write(responseHeader(range, size, file.name).toByteArray(Charsets.US_ASCII))
            out.flush()
            val buffer = ByteArray(CHUNK)
            var position = range.start
            while (position <= range.end && !closed && !stream.isClosed) {
                val n = stream.read(position, buffer, 0, minOf(CHUNK.toLong(), range.end - position + 1).toInt())
                if (n <= 0) break
                out.write(buffer, 0, n)
                position += n
            }
            out.flush()
        } finally {
            current.remove(key, stream)
            stream.close()
        }
    }

    private fun status(out: OutputStream, status: String, size: Long? = null) {
        out.write(statusHeader(status, size).toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    /** One CRLF-terminated header line (null at the end of the stream, after the deadline, or if too long). */
    private fun readLine(input: InputStream, deadline: Long): String? {
        val sb = StringBuilder()
        while (true) {
            if (System.currentTimeMillis() > deadline) return null
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= MAX_LINE) return null
            sb.append(c.toChar())
        }
    }

    override fun close() {
        closed = true
        ignoreErrors { socket.close() }
        current.values.toList().forEach { ignoreErrors { it.close() } }
        current.clear()
        // Unblocks threads stuck writing to a connection that stopped reading
        synchronized(clients) { clients.toList() }.forEach { ignoreErrors { it.close() } }
        workers.shutdownNow()
    }

    private companion object {
        const val CHUNK = 256 * 1024
        const val HEADER_TIMEOUT_MS = 10_000
        const val MAX_LINE = 8 * 1024
        const val MAX_HEADERS = 64
        const val MAX_CONNECTIONS = 8
    }
}
