package com.powerfin.bridge.network

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinPluginJsonParsingTest {

    @Test
    fun parsesJellyfin12PascalCaseSyncPayload() {
        val raw = """
            {
              "ServerCursorUtc": "2026-12-18T07:44:51.6187406Z",
              "FullSync": true,
              "TotalIndexed": 1,
              "Tracks": [
                {
                  "Id": "2c918e8dfd6477b0fd640c499a746dd6",
                  "Title": "Test Track",
                  "Artist": "Test Artist",
                  "AlbumArtist": "Album Artist",
                  "Album": "Test Album",
                  "AlbumId": "9a4f0c320382433d475afa3b7e06d296",
                  "Genre": "Electronic",
                  "TrackNumber": 3,
                  "DiscNumber": 1,
                  "Year": 2024,
                  "DurationMs": 215000,
                  "Bitrate": 320000,
                  "SizeBytes": 6312500,
                  "Container": "mp3",
                  "MimeType": "audio/mpeg",
                  "FileName": "03 - Test Track.mp3",
                  "IsFavorite": true,
                  "PlayCount": 7,
                  "HasCover": true,
                  "HasLyrics": false,
                  "ModifiedEpochMs": 1766016000000
                }
              ],
              "DeletedIds": ["deadbeef"]
            }
        """.trimIndent()

        val parsed = JellyfinApiClient.parsePluginSyncPayload(JSONObject(raw), defaultFullSync = false)
        assertTrue(parsed.isFull)
        assertEquals("2026-12-18T07:44:51.6187406Z", parsed.newCursor)
        assertEquals(1, parsed.tracks.size)
        assertEquals(listOf("deadbeef"), parsed.deletedIds)

        val track = parsed.tracks.first()
        assertEquals("2c918e8dfd6477b0fd640c499a746dd6", track.id)
        assertEquals("Test Track", track.title)
        assertEquals("Test Artist", track.artist)
        assertEquals("Album Artist", track.albumArtist)
        assertEquals("9a4f0c320382433d475afa3b7e06d296", track.albumId)
        assertEquals(3, track.trackNumber)
        assertEquals(6312500L, track.sizeBytes)
        assertTrue(track.isFavorite)
        assertTrue(track.hasCover)
        assertFalse(track.hasLyrics)
    }

    @Test
    fun parsesCamelCaseSyncPayloadToo() {
        val raw = """
            {
              "serverCursorUtc": "2026-12-18T08:00:00Z",
              "fullSync": false,
              "tracks": [
                {
                  "id": "abc123",
                  "title": "Camel Track",
                  "artist": "Camel Artist",
                  "albumArtist": "Camel Artist",
                  "album": "Camel Album",
                  "albumId": "alb1",
                  "sizeBytes": 123456
                }
              ],
              "deletedIds": []
            }
        """.trimIndent()

        val parsed = JellyfinApiClient.parsePluginSyncPayload(JSONObject(raw), defaultFullSync = true)
        assertFalse(parsed.isFull)
        assertEquals("2026-12-18T08:00:00Z", parsed.newCursor)
        assertEquals(1, parsed.tracks.size)
        assertEquals("Camel Track", parsed.tracks.first().title)
        assertEquals(123456L, parsed.tracks.first().sizeBytes)
    }
}
