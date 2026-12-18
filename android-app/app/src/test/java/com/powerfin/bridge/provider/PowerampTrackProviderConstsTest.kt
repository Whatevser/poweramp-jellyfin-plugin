package com.powerfin.bridge.provider

import com.powerfin.bridge.data.TrackEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
            waveform = null,
            lyrics = null,
            modifiedMs = 1700000000000L,
            isCached = true
        )

        val entryPath = PowerfinCanonicalPaths.playlistEntryPathFor(track)
        assertEquals("track%3Aabc123", entryPath)

        // Folder display names must never contain unescaped path separators
        val artistSeg = PowerfinCanonicalPaths.artistDisplayNameFor(track.albumArtist)
        val albumSeg = PowerfinCanonicalPaths.albumDisplayNameFor(track.album)
        val albumFolderSeg = PowerfinCanonicalPaths.albumFolderDisplayNameFor(track.album, track.albumArtist)
        assertEquals("AC／DC", artistSeg)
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
}
