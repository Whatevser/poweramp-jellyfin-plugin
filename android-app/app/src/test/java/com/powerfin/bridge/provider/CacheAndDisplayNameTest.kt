package com.powerfin.bridge.provider

import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.TrackEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CacheAndDisplayNameTest {

    private fun sampleTrack(
        id: String,
        title: String,
        fileName: String,
        albumId: String = "alb1",
        trackNumber: Int = 1,
        container: String = "mp3"
    ) = TrackEntity(
        id = id,
        title = title,
        artist = "Artist",
        albumArtist = "Artist",
        album = "Album",
        albumId = albumId,
        genre = "",
        trackNumber = trackNumber,
        discNumber = 1,
        year = 2024,
        durationMs = 180_000L,
        bitrate = 320_000,
        sizeBytes = 5_000_000L,
        container = container,
        mimeType = "audio/mpeg",
        fileName = fileName,
        isFavorite = false,
        playCount = 0,
        hasCover = true,
        hasLyrics = false,
        lyrics = null,
        modifiedMs = 1_700_000_000_000L
    )

    @Test
    fun cleanDisplayNamesStripTrackNumbersExtensionsAndAvoidAlbumCollisions() {
        val t1 = sampleTrack(id = "t1", title = "Intro", fileName = "01. Intro.mp3", trackNumber = 1)
        val t2 = sampleTrack(id = "t2", title = "Моя Милая Пустота", fileName = "02. Моя Милая Пустота.flac", trackNumber = 2, container = "flac")
        val t3 = sampleTrack(id = "t3", title = "intro", fileName = "03. Intro (Reprise).mp3", trackNumber = 3)
        val t4 = sampleTrack(id = "t4", title = "", fileName = "04. Fallback Song.opus", trackNumber = 4, container = "opus")

        // Legacy mode preserves raw filenames
        val rawMap = PowerfinCanonicalPaths.computeAlbumDisplayNames(listOf(t1, t2, t3, t4), cleanNames = false)
        assertEquals("01. Intro.mp3", rawMap["t1"])
        assertEquals("02. Моя Милая Пустота.flac", rawMap["t2"])

        // Clean mode removes leading numbers & extensions, disambiguating duplicate titles per album
        val cleanMap = PowerfinCanonicalPaths.computeAlbumDisplayNames(listOf(t1, t2, t3, t4), cleanNames = true)
        assertEquals("Intro", cleanMap["t1"])
        assertEquals("Моя Милая Пустота", cleanMap["t2"])
        assertEquals("intro (2)", cleanMap["t3"])
        assertEquals("Fallback Song", cleanMap["t4"])

        // Playlists still resolve via immutable track:<id> document IDs
        assertEquals("track%3At2", PowerfinCanonicalPaths.playlistEntryPathFor(t2))
    }

    @Test
    fun redundantFileScannerDetectsOrphansDuplicatesAndStaleTempsWhileKeepingActiveFiles() {
        val tmpRoot = Files.createTempDirectory("powerfin-orphan-test").toFile()
        val audioDir = File(tmpRoot, "audio_cache").apply { mkdirs() }
        val coverDir = File(tmpRoot, "cover_cache").apply { mkdirs() }

        try {
            val nowMs = 1_800_000_000_000L

            // Valid active audio
            val activeAudio = File(audioDir, "track1.m4a").apply { writeBytes(ByteArray(1000)) }
            // Superseded duplicate extension for same track
            val dupAudio = File(audioDir, "track1.mp3").apply { writeBytes(ByteArray(2000)) }
            // Orphan audio for track deleted on Jellyfin
            val deletedAudio = File(audioDir, "deleted99.m4a").apply { writeBytes(ByteArray(3000)) }
            // Fresh in-progress .part file (must NOT be flagged!)
            val freshPart = File(audioDir, "track2.m4a.12345.part").apply {
                writeBytes(ByteArray(500))
                setLastModified(nowMs - 30_000L)
            }
            // Stale abandoned .part file (>10 min old -> MUST be flagged)
            val stalePart = File(audioDir, "track3.m4a.99999.part").apply {
                writeBytes(ByteArray(400))
                setLastModified(nowMs - 20L * 60L * 1000L)
            }

            // Active album cover + orphan album cover + orphan track cover + duplicate track cover + corrupt 0-byte cover
            val activeCover = File(coverDir, "alb1.jpg").apply { writeBytes(ByteArray(250)) }
            val orphanAlbumCover = File(coverDir, "alb_deleted.jpg").apply { writeBytes(ByteArray(350)) }
            val orphanTrackCover = File(coverDir, "track_deleted99.jpg").apply { writeBytes(ByteArray(150)) }
            val duplicateTrackCover = File(coverDir, "track_track1.jpg").apply { writeBytes(ByteArray(220)) }
            val emptyCorruptCover = File(coverDir, "alb2.jpg").apply { writeBytes(ByteArray(0)) }

            val scan = TrackCacheManager.findRedundantFiles(
                audioDir = audioDir,
                coverDir = coverDir,
                validTrackIds = setOf("track1", "track2"),
                validAlbumIds = setOf("alb1", "alb2"),
                activeCachedPaths = setOf(activeAudio.absolutePath),
                trackToAlbumMap = mapOf("track1" to "alb1", "track2" to "alb2"),
                nowMs = nowMs
            )

            val audioNames = scan.audioFiles.map { it.name }.toSet()
            assertEquals(setOf(dupAudio.name, deletedAudio.name), audioNames)
            assertFalse(audioNames.contains(activeAudio.name))

            val coverNames = scan.coverFiles.map { it.name }.toSet()
            assertEquals(
                setOf(orphanAlbumCover.name, orphanTrackCover.name, duplicateTrackCover.name, emptyCorruptCover.name),
                coverNames
            )
            assertFalse(coverNames.contains(activeCover.name))

            val tempNames = scan.tempFiles.map { it.name }.toSet()
            assertEquals(setOf(stalePart.name), tempNames)
            assertFalse(tempNames.contains(freshPart.name))

            assertEquals(2000L + 3000L + 400L + 350L + 150L + 220L, scan.totalBytes)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun playbackTraceStoreAppendsReadsAndClearsCleanly() {
        val tmpRoot = Files.createTempDirectory("powerfin-trace-test").toFile()
        val traceFile = File(tmpRoot, "playback_trace.log")
        try {
            val store = PlaybackTraceStore(traceFile = traceFile, maxEntries = 5, pidProvider = { 4242 })
            repeat(8) { i ->
                store.append("STREAM \"Track $i\" sent=100/100 OK")
            }
            val lines = store.readLines()
            assertEquals(5, lines.size)
            assertTrue(lines.first().contains("[pid=4242]"))
            assertTrue(lines.last().contains("Track 7"))

            store.clear()
            assertTrue(store.readLines().isEmpty())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }
}
