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
 *    byte ranges, and accurate MIME type derived from the cached file (100% offline!).
 * 2. Uncached on phone -> launches ONE shared background download ([ActivePhoneDownload]) via
 *    Powerfin's [JellyfinApiClient.httpClientFor] (supporting HTTP/HTTPS Forward Proxies with
 *    Basic Auth, Reverse Proxies with Basic Auth + custom headers, TLS SNI, and connection pooling).
 *    - When Poweramp's Ogg/Opus/MP4 demuxer closes socket #1 early to probe the tail and fires
 *      rapid sequential Range requests, the background download is NOT canceled:
 *      * Reads within/near already-downloaded bytes are served locally at ~0.1 ms (zero proxy RTTs).
 *      * Small tail probes (last <=256 KB) or far-ahead seeks in large lossless files use a fast
 *        upstream Range request so open & seek stay instant while the 1x cache download completes.
 *    - Always returns exact Content-Length + Accept-Ranges: bytes + HTTP 206 so Poweramp's seekbar
 *      works reliably from second 0 without skipping tracks.
 */
class LocalCachedAudioServer(
    private val db: PowerfinDatabase,
    private val cacheManager: TrackCacheManager,
    private val api: JellyfinApiClient = JellyfinApiClient()
) {
    private val authToken: String = ByteArray(16).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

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
        val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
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

                // 1. Offline-first fast path: serve from local cache with exact MIME & HTTP 206 ranges.
                val cachedFile = cacheManager.getCachedAudioFile(track)
                if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0L) {
                    db.touchTrackAccess(track.id)
                    val mimeType = TrackCacheManager.resolveMimeTypeForFile(cachedFile, track.mimeType)
                    serveFile(out, cachedFile, mimeType, rangeHeader, method == "HEAD")
                    return
                }

                // 2. Online shared single-pass download + seekable byte-range serving path.
                val config = db.loadConfig()
                if (!config.isConfigured || !cacheManager.isNetworkAvailable()) {
                    writeSimpleResponse(out, 503, "Service Unavailable")
                    return
                }

                s.soTimeout = 0
                serveFromSharedDownload(out, config, track, rangeHeader, headOnly = method == "HEAD")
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
        headOnly: Boolean
    ) {
        val session = getOrStartDownload(config, track)
        session.acquireReader()
        try {
            if (!session.awaitHeaders(HEADER_WAIT_TIMEOUT_MS)) {
                val code = session.errorHttpCode.takeIf { it in 400..599 } ?: 502
                writeSimpleResponse(out, code, session.errorMessage.ifBlank { "Bad Gateway" })
                return
            }

            // If download already committed to disk while we waited, serve directly from final file.
            session.finalCommittedFile()?.let { committed ->
                if (committed.exists() && committed.length() > 0L) {
                    serveFile(out, committed, session.resolvedMimeType, rangeHeader, headOnly)
                    return
                }
            }

            val totalLen = session.totalBytes
            if (totalLen <= 0L) {
                // Unknown upstream Content-Length fallback (e.g. non-standard proxy): wait for completion
                // so Poweramp still receives exact Content-Length + Accept-Ranges: bytes.
                if (session.awaitCompleted(COMPLETE_WAIT_TIMEOUT_MS)) {
                    val file = session.currentReadableFile()
                    if (file != null && file.exists() && file.length() > 0L) {
                        serveFile(out, file, session.resolvedMimeType, rangeHeader, headOnly)
                        return
                    }
                }
                writeSimpleResponse(out, 502, "Upstream Length Unavailable")
                return
            }

            val range = parseByteRange(rangeHeader, totalLen)
            if (range == null) {
                write416(out, totalLen)
                return
            }

            if (headOnly) {
                writeRangeHeaders(out, session.resolvedMimeType, range, totalLen)
                out.flush()
                return
            }

            val downloadedNow = session.downloadedBytes
            val isSmallTailProbe = (totalLen - range.start) <= TAIL_PROBE_MAX_BYTES &&
                range.start > downloadedNow + TAIL_PROBE_AHEAD_THRESHOLD_BYTES
            val isFarAheadSeek = range.start > downloadedNow + FAR_SEEK_AHEAD_THRESHOLD_BYTES

            if (isSmallTailProbe || isFarAheadSeek) {
                // Fast-path: relay just this single Range slice upstream so Ogg tail probes (~64 KB)
                // and far-ahead seeks in huge FLACs return in ~100 ms while ActivePhoneDownload finishes
                // the single 1x cache download uninterrupted in the background.
                proxyDirectUpstreamRange(out, config, track, range, totalLen, session.resolvedMimeType)
                return
            }

            // Serve directly from ActivePhoneDownload's growing local file (zero extra proxy traffic!).
            writeRangeHeaders(out, session.resolvedMimeType, range, totalLen)
            out.flush()
            streamFromSessionFile(out, session, range.start, range.contentLength)
        } finally {
            session.releaseReader()
        }
    }

    private fun streamFromSessionFile(
        out: OutputStream,
        session: ActivePhoneDownload,
        startOffset: Long,
        lengthToSend: Long
    ) {
        var pos = startOffset
        var remaining = lengthToSend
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
            }
            out.flush()
        } catch (_: IOException) {
            // Poweramp closed socket (e.g. seek reconnect or track skip); background download continues cleanly.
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
        fallbackMime: String
    ) {
        val rangeSpec = "bytes=${range.start}-${range.end}"
        val request = api.buildAudioRequest(config, track, rangeHeader = rangeSpec)
        val call = api.httpClientFor(config).newCall(request)
        var headersSent = false

        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 416) {
                        write416(out, expectedTotal)
                    } else {
                        writeSimpleResponse(out, resp.code, resp.message.ifBlank { "Upstream Error" })
                    }
                    return
                }
                val body = resp.body ?: run {
                    writeSimpleResponse(out, 502, "Empty Upstream Body")
                    return
                }
                val mime = resp.header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: fallbackMime

                val upstreamLen = body.contentLength()
                val effectiveRange = if (resp.code == 206 && upstreamLen > 0L && upstreamLen == range.contentLength) {
                    range
                } else if (resp.code == 200 && upstreamLen == expectedTotal) {
                    // Server ignored Range and sent full file from 0; skip to requested range.start
                    range
                } else {
                    range
                }

                writeRangeHeaders(out, mime, effectiveRange, expectedTotal)
                out.flush()
                headersSent = true

                val input = body.byteStream()
                if (resp.code == 200 && effectiveRange.start > 0L) {
                    var toSkip = effectiveRange.start
                    val skipBuf = ByteArray(16 * 1024)
                    while (toSkip > 0L) {
                        val s = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), toSkip).toInt())
                        if (s <= 0) break
                        toSkip -= s.toLong()
                    }
                }

                val buf = ByteArray(STREAM_BUFFER_BYTES)
                var remaining = effectiveRange.contentLength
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
                        return
                    }
                    remaining -= n.toLong()
                }
                runCatching { out.flush() }
            }
        } catch (_: Exception) {
            if (!headersSent) {
                runCatching { writeSimpleResponse(out, 502, "Bad Gateway") }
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
        val range = parseByteRange(rangeHeader, totalLen)
        if (range == null) {
            write416(out, totalLen)
            return
        }

        writeRangeHeaders(out, mimeType, range, totalLen)
        if (headOnly) {
            out.flush()
            return
        }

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
            }
        }
        out.flush()
    }

    private fun writeRangeHeaders(out: OutputStream, mimeType: String, range: ByteRange, totalLen: Long) {
        val statusLine = if (range.isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val headers = buildString {
            append("$statusLine\r\n")
            append("Content-Type: $mimeType\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ${range.contentLength}\r\n")
            if (range.isPartial) {
                append("Content-Range: bytes ${range.start}-${range.end}/$totalLen\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
    }

    private fun write416(out: OutputStream, totalLen: Long) {
        val headers = buildString {
            append("HTTP/1.1 416 Range Not Satisfiable\r\n")
            append("Content-Range: bytes */$totalLen\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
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

    /**
     * Single background HTTP download shared across all concurrent/sequential Poweramp HTTP
     * requests for the same track so Ogg/MP4 seeks never abort the 1x cache download.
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
            val request = api.buildAudioRequest(config, track, rangeHeader = null)
            val call = api.httpClientFor(config).newCall(request)
            activeCall = call

            var localPart: File? = null
            var committed = false

            try {
                call.execute().use { resp ->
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

                    val upstreamMime = resp.header("Content-Type")
                        ?.substringBefore(';')
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: resolveExpectedMimeType(config, track)
                    val streamHeader = resp.header("X-Powerfin-Stream")
                    val cachedCodec = TrackCacheManager.resolveCachedCodecTag(config, streamHeader)
                    val contentLen = body.contentLength()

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
                        var written = 0L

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

                    if (cancelled) {
                        markFailed()
                        return
                    }

                    val finalSize = localPart?.length() ?: 0L
                    val completeLenOk = finalSize > 0L && (contentLen < 0L || finalSize == contentLen)
                    if (!completeLenOk) {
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
        private const val STREAM_BUFFER_BYTES = 32 * 1024
        private const val MAX_CONCURRENT_DOWNLOADS = 3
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
            return ByteRange(start = start, end = end, isPartial = partial)
        }
    }
}
