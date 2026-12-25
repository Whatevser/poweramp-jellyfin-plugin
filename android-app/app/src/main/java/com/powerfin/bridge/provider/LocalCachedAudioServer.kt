package com.powerfin.bridge.provider

import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.data.TrackEntity
import com.powerfin.bridge.network.JellyfinApiClient
import okhttp3.Call
import java.io.BufferedReader
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Localhost-only (127.0.0.1) HTTP 1.1 byte-range streaming & single-pass caching bridge for
 * Poweramp Dynamic URLs:
 *
 * 1. Cached locally on phone -> serves straight from disk with exact Content-Length, HTTP 206
 *    byte ranges, HTTP/1.1 Keep-Alive, and accurate MIME type (100% offline).
 * 2. Uncached on phone -> launches ONE shared background download ([ActivePhoneDownload]) via
 *    Powerfin's [JellyfinApiClient.httpClientFor] (supporting HTTP/HTTPS Forward Proxies with
 *    Basic Auth, Reverse Proxies with Basic Auth + custom headers, TLS SNI, and connection pooling).
 *    - Automatically resumes truncated upstream downloads via `Range: bytes=<written>-` up to
 *      [MAX_UPSTREAM_RESUME_RETRIES] times so proxy/network hiccups near track end never clip
 *      the last 5-10 seconds of audio.
 *    - Persists loopback auth token & preferred port across `:provider` restarts so Poweramp's
 *      FFmpeg HTTP reconnect (`Range:` resume) can recover seamlessly if Android restarts `:provider`.
 *    - Records lightweight transfer diagnostics in [PlaybackTraceStore] for zero-overhead debugging.
 */
class LocalCachedAudioServer(
    private val db: PowerfinDatabase,
    private val cacheManager: TrackCacheManager,
    private val api: JellyfinApiClient = JellyfinApiClient(),
    private val traceStore: PlaybackTraceStore? = null
) {
    private val authToken: String = runCatching { db.getOrCreateLoopbackToken() }.getOrElse {
        ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }

    private val workerPool = Executors.newCachedThreadPool()
    private val sessionsLock = Any()
    private val activeDownloads = ConcurrentHashMap<String, ActivePhoneDownload>()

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

        val loopback = InetAddress.getByName("127.0.0.1")
        val savedPort = runCatching { db.getPreferredLoopbackPort() }.getOrDefault(0)
        val candidates = buildList {
            if (savedPort in 1024..65535) add(savedPort)
            if (DEFAULT_PREFERRED_PORT != savedPort) add(DEFAULT_PREFERRED_PORT)
            add(0) // Ephemeral OS-assigned fallback
        }

        var boundSocket: ServerSocket? = null
        for (candidate in candidates) {
            val attempt = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(loopback, candidate), 64)
                }
            }.getOrNull()
            if (attempt != null) {
                boundSocket = attempt
                break
            }
        }

        val socket = boundSocket ?: ServerSocket(0, 64, loopback)
        serverSocket = socket
        port = socket.localPort
        runCatching { db.savePreferredLoopbackPort(port) }
        traceStore?.append("PROVIDER_STARTED port=$port")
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
                s.tcpNoDelay = true
                runCatching { s.sendBufferSize = SOCKET_SEND_BUFFER_BYTES }
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                val out = s.getOutputStream()

                var requestsHandled = 0
                while (requestsHandled < MAX_KEEPALIVE_REQUESTS) {
                    s.soTimeout = KEEPALIVE_IDLE_TIMEOUT_MS
                    val requestLine = try {
                        reader.readLine()
                    } catch (_: IOException) {
                        null
                    } ?: break

                    if (requestLine.isBlank()) continue
                    requestsHandled++

                    val parts = requestLine.split(' ')
                    if (parts.size < 2) {
                        writeSimpleResponse(out, 400, "Bad Request", keepAlive = false)
                        break
                    }
                    val method = parts[0].uppercase()
                    val rawTarget = parts[1]
                    val httpVersion = parts.getOrNull(2)?.uppercase() ?: "HTTP/1.1"
                    if (method != "GET" && method != "HEAD") {
                        writeSimpleResponse(out, 405, "Method Not Allowed", keepAlive = false)
                        break
                    }

                    var rangeHeader: String? = null
                    var connectionHeader: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        when {
                            line.startsWith("Range:", ignoreCase = true) ->
                                rangeHeader = line.substringAfter(':').trim()
                            line.startsWith("Connection:", ignoreCase = true) ->
                                connectionHeader = line.substringAfter(':').trim()
                        }
                    }

                    val clientWantsKeepAlive = when {
                        connectionHeader.equals("close", ignoreCase = true) -> false
                        connectionHeader.equals("keep-alive", ignoreCase = true) -> true
                        else -> httpVersion == "HTTP/1.1"
                    }
                    val allowKeepAlive = clientWantsKeepAlive && requestsHandled < MAX_KEEPALIVE_REQUESTS

                    val pathPart = rawTarget.substringBefore('?')
                    val queryPart = rawTarget.substringAfter('?', "")
                    val token = queryPart.split('&')
                        .mapNotNull { kv ->
                            val idx = kv.indexOf('=')
                            if (idx > 0) kv.substring(0, idx) to kv.substring(idx + 1) else null
                        }
                        .firstOrNull { it.first == "t" }?.second

                    if (token != authToken || !pathPart.startsWith("/track/")) {
                        writeSimpleResponse(out, 403, "Forbidden", keepAlive = false)
                        break
                    }

                    val trackId = URLDecoder.decode(pathPart.removePrefix("/track/"), "UTF-8")
                    val track = db.getTrackById(trackId)
                    if (track == null) {
                        writeSimpleResponse(out, 404, "Not Found", keepAlive = allowKeepAlive)
                        if (!allowKeepAlive) break
                        continue
                    }

                    // 1. Offline-first fast path: serve from local cache with exact MIME & HTTP 206 ranges.
                    val cachedFile = cacheManager.getCachedAudioFile(track)
                    if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0L) {
                        db.touchTrackAccess(track.id)
                        val mimeType = TrackCacheManager.resolveMimeTypeForFile(cachedFile, track.mimeType)
                        s.soTimeout = 0
                        val canContinue = serveFile(
                            out = out,
                            track = track,
                            file = cachedFile,
                            mimeType = mimeType,
                            rangeHeader = rangeHeader,
                            headOnly = method == "HEAD",
                            keepAlive = allowKeepAlive
                        )
                        if (!canContinue || !allowKeepAlive) break
                        continue
                    }

                    // 2. Online shared single-pass download + seekable byte-range serving path.
                    val config = db.loadConfig()
                    if (!config.isConfigured || !cacheManager.isNetworkAvailable()) {
                        writeSimpleResponse(out, 503, "Service Unavailable", keepAlive = false)
                        traceStore?.append("OFFLINE \"${shortTitle(track)}\" 503")
                        break
                    }

                    s.soTimeout = 0
                    val canContinue = serveFromSharedDownload(
                        out = out,
                        config = config,
                        track = track,
                        rangeHeader = rangeHeader,
                        headOnly = method == "HEAD",
                        keepAlive = allowKeepAlive
                    )
                    if (!canContinue || !allowKeepAlive) break
                }

                // Graceful TCP FIN flush so loopback clients always drain buffered tail bytes cleanly.
                runCatching { out.flush() }
                runCatching { s.shutdownOutput() }
            }
        }
    }

    private fun getOrStartDownload(config: AppConfig, track: TrackEntity): ActivePhoneDownload {
        synchronized(sessionsLock) {
            val existing = activeDownloads[track.id]
            if (existing != null && !existing.isFailedOrCancelled()) {
                existing.touchActivity()
                return existing
            }

            // Cap concurrent background downloads if user rapidly skips through many tracks.
            if (activeDownloads.size >= MAX_CONCURRENT_DOWNLOADS) {
                val oldestIdle = activeDownloads.values
                    .filter { it.trackId != track.id && it.activeReaderCount() == 0 }
                    .minByOrNull { it.lastActivityMs }
                oldestIdle?.cancelFromEviction()
            }

            val session = ActivePhoneDownload(config, track)
            activeDownloads[track.id] = session
            workerPool.execute { session.runDownload() }
            return session
        }
    }

    private fun serveFromSharedDownload(
        out: OutputStream,
        config: AppConfig,
        track: TrackEntity,
        rangeHeader: String?,
        headOnly: Boolean,
        keepAlive: Boolean
    ): Boolean {
        val startedMs = System.currentTimeMillis()
        val session = getOrStartDownload(config, track)
        session.acquireReader()
        try {
            if (!session.awaitHeaders(HEADER_WAIT_TIMEOUT_MS)) {
                val code = session.errorHttpCode.takeIf { it in 400..599 } ?: 502
                writeSimpleResponse(out, code, session.errorMessage.ifBlank { "Bad Gateway" }, keepAlive = false)
                traceStore?.append(
                    "STREAM \"${shortTitle(track)}\" HEADERS_FAIL code=$code ${System.currentTimeMillis() - startedMs}ms"
                )
                return false
            }

            // If download already committed to disk while we waited, serve directly from final file.
            session.finalCommittedFile()?.let { committed ->
                if (committed.exists() && committed.length() > 0L) {
                    return serveFile(out, track, committed, session.resolvedMimeType, rangeHeader, headOnly, keepAlive)
                }
            }

            val totalLen = session.totalBytes
            if (totalLen <= 0L) {
                if (session.awaitCompleted(COMPLETE_WAIT_TIMEOUT_MS)) {
                    val file = session.currentReadableFile()
                    if (file != null && file.exists() && file.length() > 0L) {
                        return serveFile(out, track, file, session.resolvedMimeType, rangeHeader, headOnly, keepAlive)
                    }
                }
                writeSimpleResponse(out, 502, "Upstream Length Unavailable", keepAlive = false)
                traceStore?.append(
                    "STREAM \"${shortTitle(track)}\" NO_LENGTH ${System.currentTimeMillis() - startedMs}ms"
                )
                return false
            }

            val range = parseByteRange(rangeHeader, totalLen)
            if (range == null) {
                write416(out, totalLen, keepAlive = keepAlive)
                return keepAlive
            }

            if (headOnly) {
                writeRangeHeaders(out, session.resolvedMimeType, range, totalLen, keepAlive = keepAlive)
                out.flush()
                return keepAlive
            }

            val downloadedNow = session.downloadedBytes
            val isSmallTailProbe = (totalLen - range.start) <= TAIL_PROBE_MAX_BYTES &&
                range.start > downloadedNow + TAIL_PROBE_AHEAD_THRESHOLD_BYTES
            val isFarAheadSeek = range.start > downloadedNow + FAR_SEEK_AHEAD_THRESHOLD_BYTES

            if (isSmallTailProbe || isFarAheadSeek) {
                return proxyDirectUpstreamRange(
                    out = out,
                    config = config,
                    track = track,
                    range = range,
                    expectedTotal = totalLen,
                    fallbackMime = session.resolvedMimeType,
                    keepAlive = keepAlive
                )
            }

            // Serve directly from ActivePhoneDownload's growing local file (zero extra proxy traffic!).
            writeRangeHeaders(out, session.resolvedMimeType, range, totalLen, keepAlive = keepAlive)
            out.flush()
            val result = streamFromSessionFile(out, session, range.start, range.contentLength)
            val elapsed = System.currentTimeMillis() - startedMs
            val outcome = when {
                result.bytesSent == range.contentLength -> "OK"
                result.clientClosed -> "CLIENT_CLOSED"
                else -> "TRUNCATED"
            }
            traceStore?.append(
                "STREAM \"${shortTitle(track)}\" range=${range.start}-${range.end}/$totalLen " +
                    "sent=${result.bytesSent}/${range.contentLength} retries=${session.resumeRetries} ${elapsed}ms $outcome"
            )
            return result.bytesSent == range.contentLength && !result.clientClosed
        } finally {
            session.releaseReader()
        }
    }

    private data class StreamTransferResult(
        val bytesSent: Long,
        val clientClosed: Boolean
    )

    private fun streamFromSessionFile(
        out: OutputStream,
        session: ActivePhoneDownload,
        startOffset: Long,
        lengthToSend: Long
    ): StreamTransferResult {
        var pos = startOffset
        var remaining = lengthToSend
        var totalSent = 0L
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var raf: RandomAccessFile? = null
        var openedFile: File? = null
        var sentFirstChunk = false

        try {
            while (remaining > 0L) {
                val available = session.awaitBytesPast(pos, READ_WAIT_TIMEOUT_MS)
                if (available <= pos) {
                    break
                }

                val targetFile = session.currentReadableFile() ?: break
                if (raf == null || openedFile != targetFile) {
                    runCatching { raf?.close() }
                    raf = openRandomAccessSafely(session, targetFile) ?: break
                    openedFile = targetFile
                }

                val fileLen = raf.length()
                val readableEnd = minOf(available, fileLen)
                if (pos >= readableEnd) {
                    if (session.isCompleted() || session.isFailedOrCancelled()) break
                    Thread.sleep(5)
                    continue
                }

                raf.seek(pos)
                val toRead = minOf(buf.size.toLong(), remaining, readableEnd - pos).toInt()
                val n = raf.read(buf, 0, toRead)
                if (n <= 0) {
                    if (session.isCompleted() || session.isFailedOrCancelled()) break
                    Thread.sleep(5)
                    continue
                }

                out.write(buf, 0, n)
                if (!sentFirstChunk) {
                    out.flush()
                    sentFirstChunk = true
                }
                pos += n.toLong()
                remaining -= n.toLong()
                totalSent += n.toLong()
            }
            out.flush()
            return StreamTransferResult(bytesSent = totalSent, clientClosed = false)
        } catch (_: IOException) {
            // Poweramp closed socket (e.g. seek reconnect or track skip); background download continues cleanly.
            return StreamTransferResult(bytesSent = totalSent, clientClosed = true)
        } finally {
            runCatching { raf?.close() }
        }
    }

    private fun openRandomAccessSafely(session: ActivePhoneDownload, firstCandidate: File): RandomAccessFile? {
        return try {
            RandomAccessFile(firstCandidate, "r")
        } catch (_: FileNotFoundException) {
            val updated = session.currentReadableFile() ?: return null
            runCatching { RandomAccessFile(updated, "r") }.getOrNull()
        }
    }

    private fun proxyDirectUpstreamRange(
        out: OutputStream,
        config: AppConfig,
        track: TrackEntity,
        range: ByteRange,
        expectedTotal: Long,
        fallbackMime: String,
        keepAlive: Boolean
    ): Boolean {
        val startedMs = System.currentTimeMillis()
        val rangeSpec = "bytes=${range.start}-${range.end}"
        val request = api.buildAudioRequest(config, track, rangeHeader = rangeSpec)
        val call = api.httpClientFor(config).newCall(request)
        var headersSent = false
        var totalSent = 0L

        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 416) {
                        write416(out, expectedTotal, keepAlive = keepAlive)
                        return keepAlive
                    } else {
                        writeSimpleResponse(out, resp.code, resp.message.ifBlank { "Upstream Error" }, keepAlive = false)
                        return false
                    }
                }
                val body = resp.body ?: run {
                    writeSimpleResponse(out, 502, "Empty Upstream Body", keepAlive = false)
                    return false
                }
                val mime = resp.header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: fallbackMime

                writeRangeHeaders(out, mime, range, expectedTotal, keepAlive = keepAlive)
                out.flush()
                headersSent = true

                val input = body.byteStream()
                if (resp.code == 200 && range.start > 0L) {
                    var toSkip = range.start
                    val skipBuf = ByteArray(16 * 1024)
                    while (toSkip > 0L) {
                        val s = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), toSkip).toInt())
                        if (s <= 0) break
                        toSkip -= s.toLong()
                    }
                }

                val buf = ByteArray(STREAM_BUFFER_BYTES)
                var remaining = range.contentLength
                var flushedFirst = false
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    try {
                        out.write(buf, 0, n)
                        if (!flushedFirst) {
                            out.flush()
                            flushedFirst = true
                        }
                    } catch (_: IOException) {
                        call.cancel()
                        traceStore?.append(
                            "RANGE_PROXY \"${shortTitle(track)}\" range=${range.start}-${range.end}/$expectedTotal " +
                                "sent=$totalSent/${range.contentLength} ${System.currentTimeMillis() - startedMs}ms CLIENT_CLOSED"
                        )
                        return false
                    }
                    remaining -= n.toLong()
                    totalSent += n.toLong()
                }
                runCatching { out.flush() }
                val outcome = if (totalSent == range.contentLength) "OK" else "TRUNCATED"
                traceStore?.append(
                    "RANGE_PROXY \"${shortTitle(track)}\" range=${range.start}-${range.end}/$expectedTotal " +
                        "sent=$totalSent/${range.contentLength} ${System.currentTimeMillis() - startedMs}ms $outcome"
                )
                return totalSent == range.contentLength
            }
        } catch (_: Exception) {
            if (!headersSent) {
                runCatching { writeSimpleResponse(out, 502, "Bad Gateway", keepAlive = false) }
            }
            traceStore?.append(
                "RANGE_PROXY \"${shortTitle(track)}\" range=${range.start}-${range.end}/$expectedTotal " +
                    "sent=$totalSent/${range.contentLength} ${System.currentTimeMillis() - startedMs}ms ERROR"
            )
            return false
        }
    }

    private fun serveFile(
        out: OutputStream,
        track: TrackEntity,
        file: File,
        mimeType: String,
        rangeHeader: String?,
        headOnly: Boolean,
        keepAlive: Boolean
    ): Boolean {
        val startedMs = System.currentTimeMillis()
        val totalLen = file.length()
        val range = parseByteRange(rangeHeader, totalLen)
        if (range == null) {
            write416(out, totalLen, keepAlive = keepAlive)
            return keepAlive
        }

        writeRangeHeaders(out, mimeType, range, totalLen, keepAlive = keepAlive)
        if (headOnly) {
            out.flush()
            return keepAlive
        }

        var totalSent = 0L
        var clientClosed = false
        try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(range.start)
                val buf = ByteArray(64 * 1024)
                var remaining = range.contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = raf.read(buf, 0, toRead)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    remaining -= read.toLong()
                    totalSent += read.toLong()
                }
            }
            out.flush()
        } catch (_: IOException) {
            clientClosed = true
        }

        val elapsed = System.currentTimeMillis() - startedMs
        // Skip logging tiny probe reads that succeeded cleanly unless it was a full/significant transfer or truncated
        val isSignificant = range.contentLength >= 64 * 1024L || totalSent < range.contentLength
        if (isSignificant) {
            val outcome = when {
                totalSent == range.contentLength -> "OK"
                clientClosed -> "CLIENT_CLOSED"
                else -> "TRUNCATED"
            }
            traceStore?.append(
                "CACHED \"${shortTitle(track)}\" range=${range.start}-${range.end}/$totalLen " +
                    "sent=$totalSent/${range.contentLength} ${elapsed}ms $outcome"
            )
        }
        return totalSent == range.contentLength && !clientClosed
    }

    private fun writeRangeHeaders(
        out: OutputStream,
        mimeType: String,
        range: ByteRange,
        totalLen: Long,
        keepAlive: Boolean
    ) {
        val statusLine = if (range.isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val headers = buildString {
            append("$statusLine\r\n")
            append("Content-Type: $mimeType\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ${range.contentLength}\r\n")
            if (range.isPartial) {
                append("Content-Range: bytes ${range.start}-${range.end}/$totalLen\r\n")
            }
            if (keepAlive) {
                append("Connection: keep-alive\r\n")
                append("Keep-Alive: timeout=30, max=$MAX_KEEPALIVE_REQUESTS\r\n\r\n")
            } else {
                append("Connection: close\r\n\r\n")
            }
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
    }

    private fun write416(out: OutputStream, totalLen: Long, keepAlive: Boolean) {
        val conn = if (keepAlive) "keep-alive" else "close"
        val headers = buildString {
            append("HTTP/1.1 416 Range Not Satisfiable\r\n")
            append("Content-Range: bytes */$totalLen\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: $conn\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun writeSimpleResponse(out: OutputStream, code: Int, reason: String, keepAlive: Boolean) {
        val conn = if (keepAlive) "keep-alive" else "close"
        val resp = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: $conn\r\n\r\n"
        out.write(resp.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun resolveExpectedMimeType(config: AppConfig, track: TrackEntity): String {
        if (config.serverMode == ServerMode.POWERFIN_PLUGIN) {
            when (config.preferredCodec.lowercase()) {
                "opus" -> return "audio/mp4"
                "aac" -> return "audio/mp4"
                "mp3" -> return "audio/mpeg"
            }
        }
        return track.mimeType.ifBlank { "audio/mpeg" }
    }

    private fun shortTitle(track: TrackEntity): String =
        track.title.ifBlank { track.id }.take(36)

    /**
     * Single background HTTP download shared across all concurrent/sequential Poweramp HTTP
     * requests for the same track so seeks never abort the 1x cache download, with automatic
     * upstream HTTP Range resume if the proxy/network drops mid-transfer.
     */
    private inner class ActivePhoneDownload(
        private val config: AppConfig,
        private val track: TrackEntity
    ) {
        val trackId: String = track.id

        private val lock = Object()
        private var partFile: File? = null
        private var readableFile: File? = null
        private var committedFinalFile: File? = null
        private var headersReady: Boolean = false
        private var completed: Boolean = false
        private var failed: Boolean = false
        private var cancelled: Boolean = false
        private var activeReaders: Int = 0
        private var deletePartWhenIdle: Boolean = false

        @Volatile
        var totalBytes: Long = -1L
            private set

        @Volatile
        var downloadedBytes: Long = 0L
            private set

        @Volatile
        var resumeRetries: Int = 0
            private set

        @Volatile
        var resolvedMimeType: String = resolveExpectedMimeType(config, track)
            private set

        @Volatile
        var errorHttpCode: Int = 0
            private set

        @Volatile
        var errorMessage: String = ""
            private set

        @Volatile
        var lastActivityMs: Long = System.currentTimeMillis()
            private set

        @Volatile
        private var activeCall: Call? = null

        fun touchActivity() {
            lastActivityMs = System.currentTimeMillis()
        }

        fun acquireReader() {
            synchronized(lock) {
                activeReaders++
                lastActivityMs = System.currentTimeMillis()
            }
        }

        fun releaseReader() {
            var toDelete: File? = null
            synchronized(lock) {
                if (activeReaders > 0) activeReaders--
                lastActivityMs = System.currentTimeMillis()
                if (activeReaders == 0 && deletePartWhenIdle) {
                    toDelete = partFile
                    deletePartWhenIdle = false
                }
            }
            toDelete?.let { runCatching { it.delete() } }
        }

        fun activeReaderCount(): Int = synchronized(lock) { activeReaders }
        fun isCompleted(): Boolean = synchronized(lock) { completed }
        fun isFailedOrCancelled(): Boolean = synchronized(lock) { failed || cancelled }
        fun currentReadableFile(): File? = synchronized(lock) { readableFile }
        fun finalCommittedFile(): File? = synchronized(lock) { committedFinalFile }

        fun cancelFromEviction() {
            synchronized(lock) {
                cancelled = true
                lock.notifyAll()
            }
            activeCall?.cancel()
            activeDownloads.remove(trackId, this)
        }

        fun awaitHeaders(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (!headersReady && !failed && !cancelled) {
                    val waitMs = deadline - System.currentTimeMillis()
                    if (waitMs <= 0L) return false
                    try {
                        lock.wait(waitMs.coerceAtMost(250L))
                    } catch (_: InterruptedException) {
                        return false
                    }
                }
                return headersReady && !failed && !cancelled
            }
        }

        fun awaitCompleted(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (!completed && !failed && !cancelled) {
                    val waitMs = deadline - System.currentTimeMillis()
                    if (waitMs <= 0L) return false
                    try {
                        lock.wait(waitMs.coerceAtMost(250L))
                    } catch (_: InterruptedException) {
                        return false
                    }
                }
                return completed
            }
        }

        fun awaitBytesPast(offset: Long, timeoutMs: Long): Long {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (downloadedBytes <= offset && !completed && !failed && !cancelled) {
                    val waitMs = deadline - System.currentTimeMillis()
                    if (waitMs <= 0L) break
                    try {
                        lock.wait(waitMs.coerceAtMost(150L))
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                return downloadedBytes
            }
        }

        fun runDownload() {
            var localPart: File? = null
            var committed = false
            var upstreamMime = resolveExpectedMimeType(config, track)
            var cachedCodec = "original"
            var contentLen = -1L
            var written = 0L

            try {
                // Phase 1: initial full upstream GET
                val initialRequest = api.buildAudioRequest(config, track, rangeHeader = null)
                val initialCall = api.httpClientFor(config).newCall(initialRequest)
                activeCall = initialCall

                try {
                    initialCall.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            errorHttpCode = resp.code
                            errorMessage = resp.message
                            markFailed()
                            return
                        }
                        val body = resp.body ?: run {
                            errorHttpCode = 502
                            errorMessage = "Empty Upstream Body"
                            markFailed()
                            return
                        }

                        upstreamMime = resp.header("Content-Type")
                            ?.substringBefore(';')
                            ?.trim()
                            ?.takeIf { it.isNotBlank() }
                            ?: resolveExpectedMimeType(config, track)
                        val streamHeader = resp.header("X-Powerfin-Stream")
                        cachedCodec = TrackCacheManager.resolveCachedCodecTag(config, streamHeader)
                        contentLen = body.contentLength()

                        localPart = cacheManager.createStreamingPartFile(config, track, upstreamMime)
                        FileOutputStream(localPart!!).use { fileOut ->
                            synchronized(lock) {
                                resolvedMimeType = upstreamMime
                                totalBytes = contentLen
                                partFile = localPart
                                readableFile = localPart
                                headersReady = true
                                lock.notifyAll()
                            }

                            val buf = ByteArray(STREAM_BUFFER_BYTES)
                            val input = body.byteStream()
                            while (!cancelled) {
                                val n = input.read(buf)
                                if (n == -1) break
                                if (n == 0) continue
                                fileOut.write(buf, 0, n)
                                fileOut.flush()
                                written += n.toLong()
                                synchronized(lock) {
                                    downloadedBytes = written
                                    lock.notifyAll()
                                }
                            }
                        }
                    }
                } catch (ex: IOException) {
                    // If headers never arrived or nothing was written yet, fail immediately;
                    // otherwise fall through to Range-resume retries below.
                    if (!headersReady || localPart == null || contentLen <= 0L) {
                        errorMessage = ex.message ?: "Upstream IO error"
                        markFailed()
                        return
                    }
                }

                // Phase 2: automatic HTTP Range resume if proxy/network dropped short of Content-Length
                if (localPart != null) {
                    written = localPart!!.length()
                    synchronized(lock) {
                        downloadedBytes = written
                        lock.notifyAll()
                    }
                }
                var attempt = 0
                while (!cancelled && localPart != null && contentLen > 0L && written < contentLen && attempt < MAX_UPSTREAM_RESUME_RETRIES) {
                    attempt++
                    resumeRetries = attempt
                    val resumeFrom = written
                    try {
                        Thread.sleep(RESUME_BACKOFF_BASE_MS * attempt)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (cancelled) break

                    val rangeReq = api.buildAudioRequest(
                        config = config,
                        track = track,
                        rangeHeader = "bytes=$resumeFrom-${contentLen - 1}"
                    )
                    val resumeCall = api.httpClientFor(config).newCall(rangeReq)
                    activeCall = resumeCall
                    try {
                        resumeCall.execute().use { resp ->
                            if (!resp.isSuccessful) return@use
                            val body = resp.body ?: return@use
                            val input = body.byteStream()

                            if (resp.code == 200 && resumeFrom > 0L) {
                                var toSkip = resumeFrom
                                val skipBuf = ByteArray(16 * 1024)
                                while (toSkip > 0L && !cancelled) {
                                    val s = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), toSkip).toInt())
                                    if (s <= 0) break
                                    toSkip -= s.toLong()
                                }
                                if (toSkip > 0L) return@use
                            } else if (resp.code != 206) {
                                return@use
                            }

                            FileOutputStream(localPart!!, true).use { fileOut ->
                                val buf = ByteArray(STREAM_BUFFER_BYTES)
                                while (!cancelled && written < contentLen) {
                                    val maxRead = minOf(buf.size.toLong(), contentLen - written).toInt()
                                    val n = input.read(buf, 0, maxRead)
                                    if (n == -1) break
                                    if (n == 0) continue
                                    fileOut.write(buf, 0, n)
                                    fileOut.flush()
                                    written += n.toLong()
                                    synchronized(lock) {
                                        downloadedBytes = written
                                        lock.notifyAll()
                                    }
                                }
                            }
                        }
                    } catch (_: IOException) {
                        // Continue to next retry attempt if remaining.
                    }
                }

                if (cancelled) {
                    markFailed()
                    return
                }

                val finalSize = localPart?.length() ?: 0L
                val completeLenOk = finalSize > 0L && (contentLen < 0L || finalSize == contentLen)
                if (!completeLenOk) {
                    traceStore?.append(
                        "UPSTREAM_INCOMPLETE \"${shortTitle(track)}\" got=$finalSize/$contentLen retries=$resumeRetries"
                    )
                    markFailed()
                    return
                }

                val finalFile = cacheManager.commitStreamedAudioFile(
                    config = config,
                    track = track,
                    partFile = localPart!!,
                    upstreamMimeType = upstreamMime,
                    cachedCodec = cachedCodec
                )
                if (finalFile != null) {
                    committed = true
                    synchronized(lock) {
                        totalBytes = finalFile.length()
                        downloadedBytes = finalFile.length()
                        committedFinalFile = finalFile
                        readableFile = finalFile
                        completed = true
                        lock.notifyAll()
                    }
                } else {
                    synchronized(lock) {
                        totalBytes = finalSize
                        downloadedBytes = finalSize
                        completed = true
                        lock.notifyAll()
                    }
                }
            } catch (_: Exception) {
                markFailed()
            } finally {
                activeCall = null
                activeDownloads.remove(trackId, this)
                if (!committed && localPart != null) {
                    var deleteNow = false
                    synchronized(lock) {
                        if (activeReaders == 0) {
                            deleteNow = true
                        } else {
                            deletePartWhenIdle = true
                        }
                    }
                    if (deleteNow) {
                        runCatching { localPart!!.delete() }
                    }
                }
            }
        }

        private fun markFailed() {
            synchronized(lock) {
                failed = true
                lock.notifyAll()
            }
        }
    }

    internal data class ByteRange(
        val start: Long,
        val end: Long,
        val isPartial: Boolean
    ) {
        val contentLength: Long
            get() = end - start + 1L
    }

    companion object {
        private const val DEFAULT_PREFERRED_PORT = 38471
        private const val SOCKET_SEND_BUFFER_BYTES = 256 * 1024
        private const val STREAM_BUFFER_BYTES = 32 * 1024
        private const val MAX_CONCURRENT_DOWNLOADS = 3
        private const val MAX_KEEPALIVE_REQUESTS = 32
        private const val KEEPALIVE_IDLE_TIMEOUT_MS = 30_000
        private const val MAX_UPSTREAM_RESUME_RETRIES = 3
        private const val RESUME_BACKOFF_BASE_MS = 350L
        private const val HEADER_WAIT_TIMEOUT_MS = 35_000L
        private const val READ_WAIT_TIMEOUT_MS = 30_000L
        private const val COMPLETE_WAIT_TIMEOUT_MS = 45_000L
        private const val TAIL_PROBE_MAX_BYTES = 256L * 1024L
        private const val TAIL_PROBE_AHEAD_THRESHOLD_BYTES = 512L * 1024L
        private const val FAR_SEEK_AHEAD_THRESHOLD_BYTES = 2L * 1024L * 1024L

        internal fun parseByteRange(rangeHeader: String?, totalLen: Long): ByteRange? {
            if (totalLen <= 0L) return null
            var start = 0L
            var end = totalLen - 1L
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

            if (start >= totalLen || start > end) return null
            return ByteRange(start, end, partial)
        }
    }
}
