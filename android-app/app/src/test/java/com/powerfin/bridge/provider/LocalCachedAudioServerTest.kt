package com.powerfin.bridge.provider

import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.TrackEntity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class LocalCachedAudioServerTest {

    private data class RawHttpResponse(
        val statusLine: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private fun sampleTrack(id: String = "trk-1", title: String = "Test Song", durationMs: Long = 180_000L) =
        TrackEntity(
            id = id,
            title = title,
            artist = "Artist",
            albumArtist = "Artist",
            album = "Album",
            albumId = "alb-1",
            genre = "",
            trackNumber = 1,
            discNumber = 1,
            year = 2026,
            durationMs = durationMs,
            bitrate = 128_000,
            sizeBytes = 200_000L,
            container = "m4a",
            mimeType = "audio/mp4",
            fileName = "01. Test Song.m4a",
            isFavorite = false,
            playCount = 0,
            hasCover = false,
            hasLyrics = false,
            lyrics = null,
            modifiedMs = 1_700_000_000_000L
        )

    private fun sendRawHttp(port: Int, rawRequest: String): RawHttpResponse {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5_000
            sock.getOutputStream().write(rawRequest.toByteArray(Charsets.ISO_8859_1))
            sock.getOutputStream().flush()

            val allBytes = ByteArrayOutputStream()
            val input = sock.getInputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                allBytes.write(buf, 0, n)
            }
            val raw = allBytes.toByteArray()
            val sep = findHeaderSeparator(raw)
            assertTrue("Expected CRLFCRLF header separator", sep > 0)

            val headerText = String(raw, 0, sep, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val headers = LinkedHashMap<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }
            val body = raw.copyOfRange(sep + 4, raw.size)
            return RawHttpResponse(lines.first(), headers, body)
        }
    }

    private fun findHeaderSeparator(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    @Test
    fun cachedFileServingUsesConnectionCloseHandlesRangesAndLogsAllEvents() {
        val tmpRoot = Files.createTempDirectory("powerfin-server-test").toFile()
        val payload = ByteArray(200_000) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val audioFile = File(tmpRoot, "trk-1.m4a").apply { writeBytes(payload) }
        val traceFile = File(tmpRoot, "playback_trace.log")
        val traceStore = PlaybackTraceStore(traceFile = traceFile, maxEntries = 120, pidProvider = { 7777 })
        val track = sampleTrack()

        val startedTransfers = AtomicInteger(0)
        val finishedTransfers = AtomicInteger(0)
        val lifecycle = object : PlaybackBridgeLifecycle {
            override fun onTransferStarted(trackTitle: String, trackDurationMs: Long) {
                startedTransfers.incrementAndGet()
            }

            override fun onTransferFinished() {
                finishedTransfers.incrementAndGet()
            }
        }

        val backend = object : LocalCachedAudioServer.Backend {
            override fun getOrCreateLoopbackToken(): String = "0123456789abcdef0123456789abcdef"
            override fun getPreferredLoopbackPort(): Int = 0
            override fun savePreferredLoopbackPort(port: Int) = Unit
            override fun getTrackById(trackId: String): TrackEntity? = if (trackId == track.id) track else null
            override fun getCachedAudioFile(track: TrackEntity): File? = if (track.id == "trk-1") audioFile else null
            override fun touchTrackAccess(trackId: String) = Unit
            override fun loadConfig(): AppConfig = AppConfig()
            override fun isNetworkAvailable(): Boolean = false
            override fun createStreamingPartFile(config: AppConfig, track: TrackEntity, upstreamMimeType: String?): File =
                File(tmpRoot, "${track.id}.part")

            override fun commitStreamedAudioFile(
                config: AppConfig,
                track: TrackEntity,
                partFile: File,
                upstreamMimeType: String?,
                cachedCodec: String
            ): File? = null
        }

        val server = LocalCachedAudioServer(
            backend = backend,
            traceStore = traceStore,
            bridgeLifecycle = lifecycle,
            batteryUnrestrictedProvider = { true }
        )

        try {
            val url = server.buildTrackUrl(track.id)
            val port = url.substringAfter("127.0.0.1:").substringBefore("/").toInt()
            val pathAndQuery = "/" + url.substringAfter("127.0.0.1:$port/")

            // 1. Full GET must use strict Connection: close (no Keep-Alive cliff) and exact payload
            val fullResp = sendRawHttp(
                port,
                "GET $pathAndQuery HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\nUser-Agent: PowerampTest/1.0\r\n\r\n"
            )
            assertEquals("HTTP/1.1 200 OK", fullResp.statusLine)
            assertEquals("close", fullResp.headers["connection"])
            assertNull(fullResp.headers["keep-alive"])
            assertEquals("audio/mp4", fullResp.headers["content-type"])
            assertEquals("bytes", fullResp.headers["accept-ranges"])
            assertEquals(payload.size.toString(), fullResp.headers["content-length"])
            assertArrayEquals(payload, fullResp.body)

            // 2. Small <64KB tail range read (e.g. MP4/EOF probe) must still return exact 206 bytes & log trace
            val tailStart = payload.size - 16_384
            val tailResp = sendRawHttp(
                port,
                "GET $pathAndQuery HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=$tailStart-\r\n\r\n"
            )
            assertEquals("HTTP/1.1 206 Partial Content", tailResp.statusLine)
            assertEquals("close", tailResp.headers["connection"])
            assertEquals("bytes $tailStart-${payload.size - 1}/${payload.size}", tailResp.headers["content-range"])
            assertArrayEquals(payload.copyOfRange(tailStart, payload.size), tailResp.body)

            // 3. HEAD request
            val headResp = sendRawHttp(
                port,
                "HEAD $pathAndQuery HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
            )
            assertEquals("HTTP/1.1 200 OK", headResp.statusLine)
            assertEquals(payload.size.toString(), headResp.headers["content-length"])
            assertEquals(0, headResp.body.size)

            // 4. Out-of-bounds Range -> 416
            val oobResp = sendRawHttp(
                port,
                "GET $pathAndQuery HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=999999-\r\n\r\n"
            )
            assertEquals("HTTP/1.1 416 Range Not Satisfiable", oobResp.statusLine)
            assertEquals("close", oobResp.headers["connection"])

            // 5. Invalid token -> 403
            val badTokResp = sendRawHttp(
                port,
                "GET /track/trk-1?t=wrong HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
            )
            assertEquals("HTTP/1.1 403 Forbidden", badTokResp.statusLine)

            // Wait briefly for server finally{} block to complete
            Thread.sleep(100)
            assertEquals(startedTransfers.get(), finishedTransfers.get())
            assertTrue("Expected transfer lifecycle notifications", startedTransfers.get() >= 3)

            val trace = traceStore.readLines().joinToString("\n")
            assertTrue("Trace should include PROVIDER_STARTED + batteryUnrestricted", trace.contains("PROVIDER_STARTED port=$port batteryUnrestricted=true"))
            assertTrue("Trace should log REQ_CACHED before sending", trace.contains("REQ_CACHED \"Test Song\""))
            assertTrue("Trace should log CACHED completion", trace.contains("CACHED \"Test Song\" range=0-199999/200000 sent=200000/200000"))
            assertTrue("Trace should log small tail EOF range", trace.contains("CACHED \"Test Song\" range=$tailStart-199999/200000 sent=16384/16384"))
            assertTrue("Trace should log HEAD", trace.contains("HEAD \"Test Song\" cached=true len=200000"))
            assertTrue("Trace should log 416 error", trace.contains("HTTP_ERR 416 \"Test Song\""))
            assertTrue("Trace should log 403 error", trace.contains("HTTP_ERR 403"))
        } finally {
            server.shutdown()
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun bridgeLeasePolicyHoldsFullTrackDurationAndStopsPromptlyWhenPaused() {
        // Normal 3-minute track gets track duration + 35s margin
        assertEquals(215_000L, PlaybackBridgeLeasePolicy.computeLeaseDurationMs(180_000L))
        // Unknown duration gets minimum hold
        assertEquals(PlaybackBridgeLeasePolicy.MIN_IDLE_HOLD_MS, PlaybackBridgeLeasePolicy.computeLeaseDurationMs(0L))
        // Very long track is capped at 15 min per lease renewal
        assertEquals(
            PlaybackBridgeLeasePolicy.MAX_SINGLE_LEASE_MS,
            PlaybackBridgeLeasePolicy.computeLeaseDurationMs(60L * 60L * 1000L)
        )

        // Never auto-stop while an active socket/download is running
        assertNull(
            PlaybackBridgeLeasePolicy.computeNextStopDelayMs(
                nowMs = 1_000L,
                leaseUntilMs = 50_000L,
                activeTransfers = 1,
                isPaused = true
            )
        )
        // Paused with no active transfers stops after short grace period
        assertEquals(
            PlaybackBridgeLeasePolicy.PAUSED_STOP_GRACE_MS,
            PlaybackBridgeLeasePolicy.computeNextStopDelayMs(
                nowMs = 1_000L,
                leaseUntilMs = 200_000L,
                activeTransfers = 0,
                isPaused = true
            )
        )
        // Playing with remaining lease holds until leaseUntilMs
        assertEquals(
            120_000L,
            PlaybackBridgeLeasePolicy.computeNextStopDelayMs(
                nowMs = 10_000L,
                leaseUntilMs = 130_000L,
                activeTransfers = 0,
                isPaused = false
            )
        )
    }
}
