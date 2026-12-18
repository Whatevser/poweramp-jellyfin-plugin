package com.powerfin.bridge.provider

import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.data.TrackEntity
import com.powerfin.bridge.network.JellyfinApiClient
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * Lightweight localhost-only (127.0.0.1) HTTP 1.1 streaming & caching bridge for Poweramp Dynamic URLs:
 *
 * 1. Cached locally on phone -> serves straight from disk with exact Content-Length, HTTP 206 byte ranges,
 *    and accurate MIME type derived from the cached file (100% offline!).
 * 2. Uncached on phone -> streams through Powerfin's [JellyfinApiClient.httpClientFor] (so HTTP/HTTPS
 *    Forward Proxies with Basic Auth, Reverse Proxies with Basic Auth + custom headers, TLS SNI, and
 *    connection pooling ALL work seamlessly!).
 *    - Relays live chunked transcodes (`Transfer-Encoding: chunked`, `Accept-Ranges: none`) straight to
 *      Poweramp on the first 16 KB chunk (~100-200ms start, zero tail-seeking hang!).
 *    - Relays known-length / HTTP 206 range seeks with full seeking support.
 *    - Simultaneously tees complete byte-0 streams into the offline cache in 1x bandwidth (zero duplicate downloads!).
 */
class LocalCachedAudioServer(
    private val db: PowerfinDatabase,
    private val cacheManager: TrackCacheManager,
    private val api: JellyfinApiClient = JellyfinApiClient()
) {
    private val authToken: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    private val workerPool = Executors.newCachedThreadPool()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    @Synchronized
    fun ensureStarted(): Int {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && port > 0) {
            return port
        }
        val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort
        workerPool.execute { acceptLoop(socket) }
        return port
    }

    fun buildTrackUrl(trackId: String): String {
        val activePort = ensureStarted()
        return "http://127.0.0.1:$activePort/track/$trackId?t=$authToken"
    }

    fun buildCachedTrackUrl(trackId: String): String = buildTrackUrl(trackId)

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            workerPool.execute { handleClient(client) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 30_000
                s.tcpNoDelay = true
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                val out = s.getOutputStream()

                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeSimpleResponse(out, 400, "Bad Request")
                    return
                }
                val method = parts[0].uppercase()
                val rawTarget = parts[1]
                if (method != "GET" && method != "HEAD") {
                    writeSimpleResponse(out, 405, "Method Not Allowed")
                    return
                }

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                val pathPart = rawTarget.substringBefore('?')
                val queryPart = rawTarget.substringAfter('?', "")
                val token = queryPart.split('&')
                    .mapNotNull { kv ->
                        val idx = kv.indexOf('=')
                        if (idx > 0) kv.substring(0, idx) to kv.substring(idx + 1) else null
                    }
                    .firstOrNull { it.first == "t" }?.second

                if (token != authToken || !pathPart.startsWith("/track/")) {
                    writeSimpleResponse(out, 403, "Forbidden")
                    return
                }

                val trackId = URLDecoder.decode(pathPart.removePrefix("/track/"), "UTF-8")
                val track = db.getTrackById(trackId)
                if (track == null) {
                    writeSimpleResponse(out, 404, "Not Found")
                    return
                }

                // 1. Offline-first fast path: serve from local cache with exact MIME & byte-range seeking.
                val cachedFile = cacheManager.getCachedAudioFile(track)
                if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0L) {
                    db.touchTrackAccess(track.id)
                    val mimeType = TrackCacheManager.resolveMimeTypeForFile(cachedFile, track.mimeType)
                    serveFile(out, cachedFile, mimeType, rangeHeader, method == "HEAD")
                    return
                }

                // 2. Online streaming + single-pass caching proxy path.
                val config = db.loadConfig()
                if (!config.isConfigured || !cacheManager.isNetworkAvailable()) {
                    writeSimpleResponse(out, 503, "Service Unavailable")
                    return
                }

                if (method == "HEAD") {
                    val expectedMime = resolveExpectedMimeType(config, track)
                    val isTranscoding = config.serverMode == ServerMode.POWERFIN_PLUGIN &&
                        !config.preferredCodec.equals("original", ignoreCase = true)
                    val headers = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: $expectedMime\r\n")
                        append("Accept-Ranges: ${if (isTranscoding) "none" else "bytes"}\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    return
                }

                // Avoid spurious read timeouts if Poweramp pauses playback mid-stream.
                s.soTimeout = 0
                proxyLiveStreamAndCache(out, config, track, rangeHeader)
            }
        }
    }

    private fun proxyLiveStreamAndCache(
        out: OutputStream,
        config: AppConfig,
        track: TrackEntity,
        rangeHeader: String?
    ) {
        val request = api.buildAudioRequest(config, track, rangeHeader = rangeHeader)
        val call = api.httpClientFor(config).newCall(request)

        var partFile: File? = null
        var partOut: FileOutputStream? = null
        var committed = false
        var headersSent = false

        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 416) {
                        val contentRange = resp.header("Content-Range")
                        val headers = buildString {
                            append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                            if (!contentRange.isNullOrBlank()) {
                                append("Content-Range: $contentRange\r\n")
                            }
                            append("Content-Length: 0\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headers.toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                    } else {
                        writeSimpleResponse(out, resp.code, resp.message.ifBlank { "Upstream Error" })
                    }
                    return
                }

                val body = resp.body
                if (body == null) {
                    writeSimpleResponse(out, 502, "Empty Upstream Body")
                    return
                }

                val statusCode = resp.code
                val upstreamMime = resp.header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: resolveExpectedMimeType(config, track)
                val streamHeader = resp.header("X-Powerfin-Stream")
                val cachedCodec = TrackCacheManager.resolveCachedCodecTag(config, streamHeader)
                val contentRange = resp.header("Content-Range")
                val contentLength = body.contentLength()
                val isChunkedLive = contentLength < 0L
                val shouldCache = isFullStreamFromByteZero(statusCode, contentRange, contentLength)

                val responseHeaders = buildString {
                    if (isChunkedLive) {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: $upstreamMime\r\n")
                        append("Accept-Ranges: none\r\n")
                        append("Transfer-Encoding: chunked\r\n")
                        append("Connection: close\r\n\r\n")
                    } else {
                        val reason = if (statusCode == 206) "Partial Content" else "OK"
                        append("HTTP/1.1 $statusCode $reason\r\n")
                        append("Content-Type: $upstreamMime\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("Content-Length: $contentLength\r\n")
                        if (statusCode == 206 && !contentRange.isNullOrBlank()) {
                            append("Content-Range: $contentRange\r\n")
                        }
                        append("Connection: close\r\n\r\n")
                    }
                }
                out.write(responseHeaders.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                headersSent = true

                if (shouldCache) {
                    partFile = cacheManager.createStreamingPartFile(config, track, upstreamMime)
                    partOut = runCatching { FileOutputStream(partFile!!) }.getOrNull()
                }

                val buf = ByteArray(STREAM_CHUNK_BYTES)
                val input = body.byteStream()
                var bytesRelayed = 0L
                var clientDisconnected = false
                var reachedEof = false

                while (true) {
                    val read = input.read(buf)
                    if (read == -1) {
                        reachedEof = true
                        break
                    }
                    if (read == 0) continue

                    try {
                        if (isChunkedLive) {
                            writeChunk(out, buf, read)
                        } else {
                            out.write(buf, 0, read)
                            if (bytesRelayed == 0L) {
                                out.flush()
                            }
                        }
                    } catch (_: IOException) {
                        // Poweramp closed socket (e.g. track skipped or seek reconnect)
                        clientDisconnected = true
                        call.cancel()
                        break
                    }

                    if (partOut != null) {
                        try {
                            partOut!!.write(buf, 0, read)
                        } catch (_: IOException) {
                            runCatching { partOut!!.close() }
                            partOut = null
                            partFile?.delete()
                            partFile = null
                        }
                    }

                    bytesRelayed += read.toLong()
                }

                if (!clientDisconnected) {
                    runCatching {
                        if (isChunkedLive) {
                            out.write(FINAL_CHUNK)
                        }
                        out.flush()
                    }
                }

                runCatching { partOut?.flush() }
                runCatching { partOut?.close() }
                partOut = null

                val completeLenOk = contentLength < 0L || bytesRelayed == contentLength
                val candidate = partFile
                if (shouldCache && reachedEof && !clientDisconnected && bytesRelayed > 0L && completeLenOk && candidate != null) {
                    committed = cacheManager.commitStreamedAudioFile(config, track, candidate, upstreamMime, cachedCodec)
                }
            }
        } catch (_: Exception) {
            if (!headersSent) {
                runCatching { writeSimpleResponse(out, 502, "Bad Gateway") }
            }
        } finally {
            runCatching { partOut?.close() }
            if (!committed) {
                partFile?.let { runCatching { it.delete() } }
            }
        }
    }

    private fun serveFile(
        out: OutputStream,
        file: File,
        mimeType: String,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        val totalLen = file.length()
        var start = 0L
        var end = (totalLen - 1L).coerceAtLeast(0L)
        var partial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            val spec = rangeHeader.substring("bytes=".length).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startStr = spec.substring(0, dash).trim()
                val endStr = spec.substring(dash + 1).trim()
                val parsedStart = startStr.toLongOrNull()
                val parsedEnd = endStr.toLongOrNull()

                if (parsedStart != null) {
                    start = parsedStart.coerceAtLeast(0L)
                    end = (parsedEnd ?: (totalLen - 1L)).coerceAtMost(totalLen - 1L)
                    partial = true
                } else if (parsedEnd != null && parsedEnd > 0L) {
                    start = (totalLen - parsedEnd).coerceAtLeast(0L)
                    end = totalLen - 1L
                    partial = true
                }
            }
        }

        if (totalLen == 0L || start >= totalLen || start > end) {
            val headers = buildString {
                append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                append("Content-Range: bytes */$totalLen\r\n")
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            return
        }

        val contentLen = end - start + 1L
        val statusLine = if (partial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val headers = buildString {
            append("$statusLine\r\n")
            append("Content-Type: $mimeType\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: $contentLen\r\n")
            if (partial) {
                append("Content-Range: bytes $start-$end/$totalLen\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (headOnly) {
            out.flush()
            return
        }

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(64 * 1024)
            var remaining = contentLen
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read.toLong()
            }
        }
        out.flush()
    }

    private fun writeChunk(out: OutputStream, data: ByteArray, length: Int) {
        val header = "${length.toString(16)}\r\n".toByteArray(Charsets.ISO_8859_1)
        out.write(header)
        out.write(data, 0, length)
        out.write(CRLF)
        out.flush()
    }

    private fun writeSimpleResponse(out: OutputStream, code: Int, reason: String) {
        val resp = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun resolveExpectedMimeType(config: AppConfig, track: TrackEntity): String {
        if (config.serverMode == ServerMode.POWERFIN_PLUGIN) {
            when (config.preferredCodec.lowercase()) {
                "opus" -> return "audio/ogg"
                "aac" -> return "audio/mp4"
                "mp3" -> return "audio/mpeg"
            }
        }
        return track.mimeType.ifBlank { "audio/mpeg" }
    }

    companion object {
        private const val STREAM_CHUNK_BYTES = 16 * 1024
        private val CRLF = "\r\n".toByteArray(Charsets.ISO_8859_1)
        private val FINAL_CHUNK = "0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        private val CONTENT_RANGE_REGEX = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        /**
         * Returns true only when the upstream response represents the entire audio file starting
         * at byte 0 (either HTTP 200 full/chunked, or HTTP 206 `bytes 0-(total-1)/total`), so
         * mid-song seek requests never overwrite the local offline cache with partial slices.
         */
        internal fun isFullStreamFromByteZero(
            statusCode: Int,
            contentRange: String?,
            contentLength: Long
        ): Boolean {
            if (statusCode == 200) return true
            if (statusCode != 206 || contentRange.isNullOrBlank()) return false
            val match = CONTENT_RANGE_REGEX.find(contentRange.trim()) ?: return false
            val start = match.groupValues[1].toLongOrNull() ?: return false
            val end = match.groupValues[2].toLongOrNull() ?: return false
            val total = match.groupValues[3].toLongOrNull() ?: return false
            if (start != 0L || total <= 0L || end != total - 1L) return false
            return contentLength < 0L || contentLength == total
        }
    }
}
