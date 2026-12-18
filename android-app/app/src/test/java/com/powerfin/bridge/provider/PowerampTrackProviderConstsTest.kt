package com.powerfin.bridge.provider

import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.CachedCodecFormatter
import com.powerfin.bridge.data.CatalogSyncDiff
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.data.TrackEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies that Poweramp Track Provider constants strictly match the official
 * maxmpz/powerampapi TrackProviderConsts.java contract, and that canonical folder/playlist
 * paths resolve cleanly without duplicating or mutating track rows.
 */
class PowerampTrackProviderConstsTest {

    @Test
    fun constantsMatchOfficialPowerampApi() {
        assertEquals("__flags", PowerampTrackProviderConsts.COLUMN_FLAGS)
        assertEquals(0x0001, PowerampTrackProviderConsts.FLAG_NO_SUBDIRS)
        assertEquals(0x0002, PowerampTrackProviderConsts.FLAG_HAS_SUBDIRS)
        assertEquals(0x0004, PowerampTrackProviderConsts.FLAG_HAS_LYRICS)
        assertEquals("url", PowerampTrackProviderConsts.COLUMN_URL)
        assertEquals("__dynamic_url", PowerampTrackProviderConsts.DYNAMIC_URL)
        assertEquals("track_wave", PowerampTrackProviderConsts.COLUMN_TRACK_WAVE)
        assertEquals("lyrics", PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS)
        assertEquals("lyrics_synced", PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS_SYNCED)
        assertEquals("track_alt", PowerampTrackProviderConsts.COLUMN_TRACK_ALT)
        assertEquals("album_artist", PowerampTrackProviderConsts.COLUMN_ALBUM_ARTIST)
        assertEquals("genre", PowerampTrackProviderConsts.COLUMN_GENRE)
        assertEquals("headers", PowerampTrackProviderConsts.COLUMN_HEADERS)
        assertEquals("com.maxmpz.audioplayer:get_url", PowerampTrackProviderConsts.CALL_GET_URL)
        assertEquals("com.maxmpz.audioplayer:rescan", PowerampTrackProviderConsts.CALL_RESCAN)
        assertEquals("com.maxmpz.audioplayer:get_dir_metadata", PowerampTrackProviderConsts.CALL_GET_DIR_METADATA)
        assertEquals("ancestors", PowerampTrackProviderConsts.EXTRA_ANCESTORS)
    }

    @Test
    fun canonicalPlaylistPathsMatchSanitizedFolderHierarchy() {
        val track = TrackEntity(
            id = "abc123",
            title = "Back in Black",
            artist = "AC/DC",
            albumArtist = "AC/DC",
            album = "Back/In\\Black",
            albumId = "alb1",
            genre = "Rock",
            trackNumber = 6,
            discNumber = 1,
            year = 1980,
            durationMs = 255_000L,
            bitrate = 320_000,
            sizeBytes = 10_000_000L,
            container = "mp3",
            mimeType = "audio/mpeg",
            fileName = "06 - Back in Black.mp3",
            isFavorite = true,
            playCount = 3,
            hasCover = true,
            hasLyrics = false,
            lyrics = null,
            modifiedMs = 1700000000000L,
            isCached = true
        )

        val entryPath = PowerfinCanonicalPaths.playlistEntryPathFor(track)
        assertEquals("track%3Aabc123", entryPath)

        // Folder display names must never contain unescaped path separators
        val albumSeg = PowerfinCanonicalPaths.albumDisplayNameFor(track.album)
        val albumFolderSeg = PowerfinCanonicalPaths.albumFolderDisplayNameFor(track.album, track.albumArtist)
        assertEquals("Back／In_Black", albumSeg)
        assertEquals("Back／In_Black — AC／DC", albumFolderSeg)
        assertFalse(albumFolderSeg.contains('/'))
        assertFalse(albumFolderSeg.contains('\\'))

        val m3u8 = PowerfinCanonicalPaths.buildM3u8PlaylistContent(listOf(track))
        assertTrue(m3u8.startsWith("#EXTM3U"))
        assertTrue(m3u8.contains("#EXTINF:255,AC/DC - Back in Black"))
        assertTrue(m3u8.lines().contains("track%3Aabc123"))
        // Track title inside playlist must remain completely unmutated (no [Cached] badge)
        assertFalse(m3u8.contains("[Cached]"))
    }

    @Test
    fun localProxyParsesByteRangesAndResolvesCachedFileMimeTypes() {
        val full = LocalCachedAudioServer.parseByteRange(null, 1000L)!!
        assertEquals(0L, full.start)
        assertEquals(999L, full.end)
        assertFalse(full.isPartial)
        assertEquals(1000L, full.contentLength)

        val openFromZero = LocalCachedAudioServer.parseByteRange("bytes=0-", 1000L)!!
        assertEquals(0L, openFromZero.start)
        assertEquals(999L, openFromZero.end)
        assertTrue(openFromZero.isPartial)

        val midSeek = LocalCachedAudioServer.parseByteRange("bytes=500-", 1000L)!!
        assertEquals(500L, midSeek.start)
        assertEquals(999L, midSeek.end)
        assertEquals(500L, midSeek.contentLength)

        val bounded = LocalCachedAudioServer.parseByteRange("bytes=100-199", 1000L)!!
        assertEquals(100L, bounded.start)
        assertEquals(199L, bounded.end)
        assertEquals(100L, bounded.contentLength)

        val suffix = LocalCachedAudioServer.parseByteRange("bytes=-250", 1000L)!!
        assertEquals(750L, suffix.start)
        assertEquals(999L, suffix.end)
        assertEquals(250L, suffix.contentLength)

        assertEquals(null, LocalCachedAudioServer.parseByteRange("bytes=1000-", 1000L))
        assertEquals(null, LocalCachedAudioServer.parseByteRange("bytes=600-500", 1000L))

        // Cached transcoded files must report their actual container MIME type, not original track MIME
        assertEquals("audio/ogg", TrackCacheManager.resolveMimeTypeForFile(File("abc.opus"), "audio/mpeg"))
        assertEquals("audio/mp4", TrackCacheManager.resolveMimeTypeForFile(File("abc.m4a"), "audio/flac"))
        assertEquals("audio/mpeg", TrackCacheManager.resolveMimeTypeForFile(File("abc.mp3"), "audio/flac"))
        assertEquals("audio/flac", TrackCacheManager.resolveMimeTypeForFile(File("abc.flac"), "audio/mpeg"))
    }

    @Test
    fun cachedCodecFormatterAndSyncDiffSummariesAreAccurate() {
        val base = TrackEntity(
            id = "t1",
            title = "Track",
            artist = "Artist",
            albumArtist = "Artist",
            album = "Album",
            albumId = "a1",
            genre = "Rock",
            trackNumber = 1,
            discNumber = 1,
            year = 2024,
            durationMs = 200_000L,
            bitrate = 320_000,
            sizeBytes = 8_000_000L,
            container = "mp3",
            mimeType = "audio/mpeg",
            fileName = "01. Track.mp3",
            isFavorite = false,
            playCount = 0,
            hasCover = true,
            hasLyrics = false,
            lyrics = null,
            modifiedMs = 1700000000000L,
            isCached = true
        )

        assertEquals(
            "OPUS 192k (from MP3)",
            CachedCodecFormatter.format(base.copy(cachedPath = "/cache/t1.opus", cachedCodec = "opus:192"))
        )
        assertEquals(
            "MP3 192k (transcoded)",
            CachedCodecFormatter.format(base.copy(cachedPath = "/cache/t1.mp3", cachedCodec = "mp3:192"))
        )
        assertEquals(
            "AAC/M4A 192k (from FLAC)",
            CachedCodecFormatter.format(base.copy(container = "flac", cachedPath = "/cache/t1.m4a", cachedCodec = "aac:192"))
        )
        assertEquals(
            "FLAC (Original)",
            CachedCodecFormatter.format(base.copy(container = "flac", cachedPath = "/cache/t1.flac", cachedCodec = "original"))
        )
        assertEquals(
            "OPUS (from MP3)",
            CachedCodecFormatter.format(base.copy(cachedPath = "/cache/t1.opus", cachedCodec = ""))
        )

        val pluginOpusCfg = AppConfig(serverMode = ServerMode.POWERFIN_PLUGIN, preferredCodec = "opus", preferredBitrateKbps = 192)
        assertEquals("opus:192", TrackCacheManager.resolveCachedCodecTag(pluginOpusCfg, "live"))
        assertEquals("original", TrackCacheManager.resolveCachedCodecTag(pluginOpusCfg, "original"))
        assertEquals("original", TrackCacheManager.resolveCachedCodecTag(pluginOpusCfg.copy(serverMode = ServerMode.STANDARD_JELLYFIN), null))

        assertEquals(
            "No changes — library up to date (1785 tracks)",
            CatalogSyncDiff(added = 0, updated = 0, deleted = 0, total = 1785).formatSummary()
        )
        assertEquals(
            "+3 added, 2 updated, 1 removed (1787 total)",
            CatalogSyncDiff(added = 3, updated = 2, deleted = 1, total = 1787).formatSummary()
        )
    }
}
