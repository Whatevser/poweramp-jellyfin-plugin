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
import java.util.concurrent.atomic.AtomicInteger

interface PlaybackBridgeLifecycle {
    fun onTransferStarted(trackTitle: String, trackDurationMs: Long)
    fun onTransferFinished()
}

/**
 * Localhost-only (127.0.0.1) HTTP 1.1 byte-range streaming & single-pass caching bridge for
 * Poweramp Dynamic URLs:
 *
 * 1. Cached locally on phone -> serves straight from disk with exact Content-Length, HTTP 206
 *    byte ranges, strict `Connection: close`, and accurate MIME type (100% offline).
 * 2. Uncached on phone -> launches ONE shared background download ([ActivePhoneDownload]) via
 *    Powerfin's [JellyfinApiClient.httpClientFor] (supporting HTTP/HTTPS Forward Proxies with
 *    Basic Auth, Reverse Proxies with Basic Auth + custom headers, TLS SNI, and connection pooling).
 *    - Automatically resumes truncated upstream downloads via `Range: bytes=<written>-` up to
 *      [MAX_UPSTREAM_RESUME_RETRIES] times so proxy/network hiccups near track end never clip
 *      the last 5-10 seconds of audio.
 *    - Uses strict `Connection: close` (1 clean TCP socket per request) and leaves kernel loopback
 *      TCP autotuning unlocked so buffers drain cleanly without keep-alive timeout/cap cliffs.
 *    - Notifies [PlaybackBridgeLifecycle] so `:provider` stays elevated out of Android 14+ Cached
 *      Apps Freezer while audio is actively served.
 *    - Records full request/transfer/error diagnostics in [PlaybackTraceStore].
 */
class LocalCachedAudioServer internal constructor(
    private val backend: Backend,
    private val api: JellyfinApiClient = JellyfinApiClient(),
    private val traceStore: PlaybackTraceStore? = null,
    private val bridgeLifecycle: PlaybackBridgeLifecycle? = null,
    private val batteryUnrestrictedProvider: () -> Boolean? = { null }
) {
    constructor(
        db: PowerfinDatabase,
        cacheManager: TrackCacheManager,
        api: JellyfinApiClient = JellyfinApiClient(),
        traceStore: PlaybackTraceStore? = null,
        bridgeLifecycle: PlaybackBridgeLifecycle? = null,
        batteryUnrestrictedProvider: () -> Boolean? = { null }
    ) : this(
        backend = AndroidBackend(db, cacheManager),
        api = api,
        traceStore = traceStore,
        bridgeLifecycle = bridgeLifecycle,
        batteryUnrestrictedProvider = batteryUnrestrictedProvider
    )

    internal interface Backend {
        fun getOrCreateLoopbackToken(): String
        fun getPreferredLoopbackPort(): Int
        fun savePreferredLoopbackPort(port: Int)
        fun getTrackById(trackId: String): TrackEntity?
        fun getCachedAudioFile(track: TrackEntity): File?
        fun touchTrackAccess(trackId: String)
        fun loadConfig(): AppConfig
        fun isNetworkAvailable(): Boolean
        fun createStreamingPartFile(config: AppConfig, track: TrackEntity, upstreamMimeType: String?): File
        fun commitStreamedAudioFile(
            config: AppConfig,
            track: TrackEntity,
            partFile: File,
            upstreamMimeType: String?,
            cachedCodec: String
        ): File?
    }

    private class AndroidBackend(
        private val db: PowerfinDatabase,
        private val cacheManager: TrackCacheManager
    ) : Backend {
        override fun getOrCreateLoopbackToken(): String = db.getOrCreateLoopbackToken()
        override fun getPreferredLoopbackPort(): Int = db.getPreferredLoopbackPort()
        override fun savePreferredLoopbackPort(port: Int) = db.savePreferredLoopbackPort(port)
        override fun getTrackById(trackId: String): TrackEntity? = db.getTrackById(trackId)
        override fun getCachedAudioFile(track: TrackEntity): File? = cacheManager.getCachedAudioFile(track)
        override fun touchTrackAccess(trackId: String) = db.touchTrackAccess(trackId)
        override fun loadConfig(): AppConfig = db.loadConfig()
        override fun isNetworkAvailable(): Boolean = cacheManager.isNetworkAvailable()
        override fun createStreamingPartFile(config: AppConfig, track: TrackEntity, upstreamMimeType: String?): File =
            cacheManager.createStreamingPartFile(config, track, upstreamMimeType)

        override fun commitStreamedAudioFile(
            config: AppConfig,
            track: TrackEntity,
            partFile: File,
            upstreamMimeType: String?,
            cachedCodec: String
        ): File? = cacheManager.commitStreamedAudioFile(config, track, partFile, upstreamMimeType, cachedCodec)
    }

    private val authToken: String = runCatching { backend.getOrCreateLoopbackToken() }.getOrElse {
        ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }

    private val workerPool = Executors.newCachedThreadPool()
    private val sessionsLock = Any()
    private val activeDownloads = ConcurrentHashMap<String, ActivePhoneDownload>()
    private val smallReadCounters = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile
    private var lastTraceTrackId: String? = null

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
        val savedPort = runCatching { backend.getPreferredLoopbackPort() }.getOrDefault(0)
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
        runCatching { backend.savePreferredLoopbackPort(port) }
        val batteryInfo = batteryUnrestrictedProvider()?.let { " batteryUnrestricted=$it" }.orEmpty()
        traceStore?.append("PROVIDER_STARTED port=$port$batteryInfo")
        workerPool.execute { acceptLoop(socket) }
        return port
    }

    @Synchronized
    fun shutdown() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = -1
        activeDownloads.values.forEach { it.cancelFromEviction() }
        activeDownloads.clear()
        workerPool.shutdownNow()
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
            var transferHeld = false
            try {
                // Keep TCP_NODELAY for low-latency headers, but do NOT clamp SO_SNDBUF so Linux
                // loopback TCP autotuning can absorb megabytes cleanly without artificial stalls.
                s.tcpNoDelay = true
                s.soTimeout = HEADER_READ_TIMEOUT_MS
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                val out = s.getOutputStream()

                val requestLine = try {
                    reader.readLine()
                } catch (ex: IOException) {
                    traceStore?.append("HTTP_READ_ERR ${ex.javaClass.simpleName}: ${ex.message ?: "eof"}")
                    return
                } ?: return

                if (requestLine.isBlank()) return

                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeSimpleResponse(out, 400, "Bad Request")
                    traceStore?.append("HTTP_ERR 400 line=\"${requestLine.take(40)}\"")
                    return
                }
                val method = parts[0].uppercase()
                val rawTarget = parts[1]
                if (method != "GET" && method != "HEAD") {
                    writeSimpleResponse(out, 405, "Method Not Allowed")
                    traceStore?.append("HTTP_ERR 405 method=$method")
                    return
                }

                var rangeHeader: String? = null
                var connectionHeader: String? = null
                var userAgent: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    when {
                        line.startsWith("Range:", ignoreCase = true) ->
                            rangeHeader = line.substringAfter(':').trim()
                        line.startsWith("Connection:", ignoreCase = true) ->
                            connectionHeader = line.substringAfter(':').trim()
                        line.startsWith("User-Agent:", ignoreCase = true) ->
                            userAgent = line.substringAfter(':').trim()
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
                    traceStore?.append("HTTP_ERR 403 path=\"${pathPart.take(48)}\" tokenMatch=${token == authToken}")
                    return
                }

                val trackId = URLDecoder.decode(pathPart.removePrefix("/track/"), "UTF-8")
                val track = backend.getTrackById(trackId)
                if (track == null) {
                    writeSimpleResponse(out, 404, "Not Found")
                    traceStore?.append("HTTP_ERR 404 id=\"${trackId.take(36)}\"")
                    return
                }

                bridgeLifecycle?.onTransferStarted(shortTitle(track), track.durationMs)
                transferHeld = true

                // 1. Offline-first fast path: serve from local cache with exact MIME & HTTP 206 ranges.
                val cachedFile = backend.getCachedAudioFile(track)
                if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0L) {
                    backend.touchTrackAccess(track.id)
                    val mimeType = TrackCacheManager.resolveMimeTypeForFile(cachedFile, track.mimeType)
                    s.soTimeout = 0
                    serveFile(
                        out = out,
                        track = track,
                        file = cachedFile,
                        mimeType = mimeType,
                        rangeHeader = rangeHeader,
                        headOnly = method == "HEAD",
                        userAgent = userAgent,
                        connectionHeader = connectionHeader
                    )
                } else {
                    // 2. Online shared single-pass download + seekable byte-range serving path.
                    val config = backend.loadConfig()
                    if (!config.isConfigured || !backend.isNetworkAvailable()) {
                        writeSimpleResponse(out, 503, "Service Unavailable")
                        traceStore?.append("OFFLINE \"${shortTitle(track)}\" 503")
                        return
                    }

                    s.soTimeout = 0
                    serveFromSharedDownload(
                        out = out,
                        config = config,
                        track = track,
                        rangeHeader = rangeHeader,
                        headOnly = method == "HEAD",
                        userAgent = userAgent,
                        connectionHeader = connectionHeader
                    )
                }

                // Graceful TCP FIN flush so loopback clients always drain buffered tail bytes cleanly.
                runCatching { out.flush() }
                runCatching { s.shutdownOutput() }
            } catch (th: Throwable) {
                traceStore?.append("SOCKET_ERR ${th.javaClass.simpleName}: ${th.message ?: "unexpected"}")
            } finally {
                if (transferHeld) {
                    bridgeLifecycle?.onTransferFinished()
                }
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
        userAgent: String?,
        connectionHeader: String?
    ) {
        val startedMs = System.currentTimeMillis()
        val isNewTrack = lastTraceTrackId != track.id
        if (isNewTrack) {
            lastTraceTrackId = track.id
        }
        if (!headOnly) {
            val meta = formatClientMeta(userAgent, connectionHeader, includeUa = isNewTrack)
            traceStore?.append(
                "REQ_STREAM \"${shortTitle(track)}\" range=${rangeHeader ?: "full"}$meta"
            )
        }

        val session = getOrStartDownload(config, track)
        session.acquireReader()
        try {
            if (!session.awaitHeaders(HEADER_WAIT_TIMEOUT_MS)) {
                val code = session.errorHttpCode.takeIf { it in 400..599 } ?: 502
                writeSimpleResponse(out, code, session.errorMessage.ifBlank { "Bad Gateway" })
                traceStore?.append(
                    "STREAM \"${shortTitle(track)}\" HEADERS_FAIL code=$code err=\"${session.errorMessage.take(60)}\" " +
                        "${System.currentTimeMillis() - startedMs}ms"
                )
                return
            }

            // If download already committed to disk while we waited, serve directly from final file.
            session.finalCommittedFile()?.let { committed ->
                if (committed.exists() && committed.length() > 0L) {
                    serveFile(
                        out = out,
                        track = track,
                        file = committed,
                        mimeType = session.resolvedMimeType,
                        rangeHeader = rangeHeader,
                        headOnly = headOnly,
                        userAgent = userAgent,
                        connectionHeader = connectionHeader
                    )
                    return
                }
            }

            val totalLen = session.totalBytes
            if (totalLen <= 0L) {
                if (session.awaitCompleted(COMPLETE_WAIT_TIMEOUT_MS)) {
                    val file = session.currentReadableFile()
                    if (file != null && file.exists() && file.length() > 0L) {
                        serveFile(
                            out = out,
                            track = track,
                            file = file,
                            mimeType = session.resolvedMimeType,
                            rangeHeader = rangeHeader,
                            headOnly = headOnly,
                            userAgent = userAgent,
                            connectionHeader = connectionHeader
                        )
                        return
                    }
                }
                writeSimpleResponse(out, 502, "Upstream Length Unavailable")
                traceStore?.append(
                    "STREAM \"${shortTitle(track)}\" NO_LENGTH ${System.currentTimeMillis() - startedMs}ms"
                )
                return
            }

            val range = parseByteRange(rangeHeader, totalLen)
            if (range == null) {
                write416(out, totalLen)
                traceStore?.append("HTTP_ERR 416 \"${shortTitle(track)}\" range=${rangeHeader ?: "null"} len=$totalLen")
                return
            }

            if (headOnly) {
                writeRangeHeaders(out, session.resolvedMimeType, range, totalLen)
                out.flush()
                traceStore?.append("HEAD \"${shortTitle(track)}\" cached=false len=$totalLen")
                return
            }

            val downloadedNow = session.downloadedBytes
            val isSmallTailProbe = (totalLen - range.start) <= TAIL_PROBE_MAX_BYTES &&
                range.start > downloadedNow + TAIL_PROBE_AHEAD_THRESHOLD_BYTES
            val isFarAheadSeek = range.start > downloadedNow + FAR_SEEK_AHEAD_THRESHOLD_BYTES

            if (isSmallTailProbe || isFarAheadSeek) {
                proxyDirectUpstreamRange(
                    out = out,
                    config = config,
                    track = track,
                    range = range,
                    expectedTotal = totalLen,
                    fallbackMime = session.resolvedMimeType
                )
                return
            }

            // Serve directly from ActivePhoneDownload's growing local file (zero extra proxy traffic!).
            writeRangeHeaders(out, session.resolvedMimeType, range, totalLen)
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
        try {
            return RandomAccessFile(firstCandidate, "r")
        } catch (_: FileNotFoundException) {
            // Handle the brief window when commitStreamedAudioFile renames .part -> finalFile.
            repeat(4) { attempt ->
                val updated = session.currentReadableFile()
                if (updated != null && updated.exists()) {
                    runCatching { RandomAccessFile(updated, "r") }.getOrNull()?.let { return it }
                }
                val committed = backend.getCachedAudioFile(session.track)
                if (committed != null && committed.exists()) {
                    runCatching { RandomAccessFile(committed, "r") }.getOrNull()?.let { return it }
                }
                if (attempt < 3) {
                    runCatching { Thread.sleep(20L) }
                }
            }
            return null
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
                        write416(out, expectedTotal)
                    } else {
                        writeSimpleResponse(out, resp.code, resp.message.ifBlank { "Upstream Error" })
                    }
                    traceStore?.append(
                        "RANGE_PROXY \"${shortTitle(track)}\" range=${range.start}-${range.end}/$expectedTotal " +
                            "HTTP_${resp.code} ${System.currentTimeMillis() - startedMs}ms"
                    )
                    return
                }
                val body = resp.body ?: run {
                    writeSimpleResponse(out, 502, "Empty Upstream Body")
                    traceStore?.append(
                        "RANGE_PROXY \"${shortTitle(track)}\" range=${range.start}-${range.end}/$expectedTotal EMPTY_BODY"
                    )
                    return
                }
                val mime = resp.header("Content-Type")
                    ?.substringBefore(';')
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: fallbackMime

                writeRangeHeaders(out, mime, range, expectedTotal)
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
                        return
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
            }
        } catch (ex: Exception) {
            if (!headersSent) {
                runCatching { writeSimpleResponse(out, 502, "Bad Gateway") }
            }
            traceStore?.append(
                "RANGE_PROXY \"${shortTitle(track)}\" range=${range.start}-${range.end}/$expectedTotal " +
                    "sent=$totalSent/${range.contentLength} ${System.currentTimeMillis() - startedMs}ms " +
                    "ERROR(${ex.javaClass.simpleName})"
            )
        }
    }

    private fun serveFile(
        out: OutputStream,
        track: TrackEntity,
        file: File,
        mimeType: String,
        rangeHeader: String?,
        headOnly: Boolean,
        userAgent: String?,
        connectionHeader: String?
    ) {
        val startedMs = System.currentTimeMillis()
        val totalLen = file.length()
        val range = parseByteRange(rangeHeader, totalLen)
        if (range == null) {
            write416(out, totalLen)
            traceStore?.append("HTTP_ERR 416 \"${shortTitle(track)}\" range=${rangeHeader ?: "null"} len=$totalLen")
            return
        }

        writeRangeHeaders(out, mimeType, range, totalLen)
        if (headOnly) {
            out.flush()
            traceStore?.append("HEAD \"${shortTitle(track)}\" cached=true len=$totalLen")
            return
        }

        val isNewTrack = lastTraceTrackId != track.id
        if (isNewTrack) {
            lastTraceTrackId = track.id
            smallReadCounters.clear()
        }
        val isFirstOrTailOrLarge = range.start == 0L ||
            range.end == totalLen - 1L ||
            range.contentLength >= 64 * 1024L ||
            isNewTrack

        // Log REQ_CACHED *before* writing so even a sudden process freeze/kill leaves a trace.
        if (isFirstOrTailOrLarge) {
            val meta = formatClientMeta(userAgent, connectionHeader, includeUa = isNewTrack)
            traceStore?.append(
                "REQ_CACHED \"${shortTitle(track)}\" range=${range.start}-${range.end}/$totalLen " +
                    "len=${range.contentLength}$meta"
            )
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
        val outcome = when {
            totalSent == range.contentLength -> "OK"
            clientClosed -> "CLIENT_CLOSED"
            else -> "TRUNCATED"
        }

        val smallCount = if (!isFirstOrTailOrLarge && outcome == "OK") {
            smallReadCounters.computeIfAbsent(track.id) { AtomicInteger(0) }.incrementAndGet()
        } else {
            0
        }

        if (isFirstOrTailOrLarge || outcome != "OK" || smallCount % 16 == 0) {
            val suffix = if (smallCount > 0 && smallCount % 16 == 0) " (small#$smallCount)" else ""
            traceStore?.append(
                "CACHED \"${shortTitle(track)}\" range=${range.start}-${range.end}/$totalLen " +
                    "sent=$totalSent/${range.contentLength} ${elapsed}ms $outcome$suffix"
            )
        }
    }

    private fun formatClientMeta(userAgent: String?, connectionHeader: String?, includeUa: Boolean): String = buildString {
        if (!connectionHeader.isNullOrBlank()) {
            append(" conn=").append(connectionHeader.take(20))
        }
        if (includeUa && !userAgent.isNullOrBlank()) {
            append(" ua=\"").append(userAgent.take(28)).append('"')
        }
    }

    private fun writeRangeHeaders(
        out: OutputStream,
        mimeType: String,
        range: ByteRange,
        totalLen: Long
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
        val track: TrackEntity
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

            bridgeLifecycle?.onTransferStarted(shortTitle(track), track.durationMs)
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

                        localPart = backend.createStreamingPartFile(config, track, upstreamMime)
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
                        traceStore?.append(
                            "UPSTREAM_ERR \"${shortTitle(track)}\" ${ex.javaClass.simpleName}: ${ex.message ?: "io"}"
                        )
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
                    traceStore?.append(
                        "UPSTREAM_RESUME \"${shortTitle(track)}\" attempt=$attempt from=$resumeFrom/$contentLen"
                    )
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

                val finalFile = backend.commitStreamedAudioFile(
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
            } catch (ex: Exception) {
                errorMessage = ex.message ?: ex.javaClass.simpleName
                traceStore?.append(
                    "UPSTREAM_ERR \"${shortTitle(track)}\" ${ex.javaClass.simpleName}: ${ex.message ?: "unexpected"}"
                )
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
                bridgeLifecycle?.onTransferFinished()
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
        private const val HEADER_READ_TIMEOUT_MS = 30_000
        private const val STREAM_BUFFER_BYTES = 32 * 1024
        private const val MAX_CONCURRENT_DOWNLOADS = 3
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
