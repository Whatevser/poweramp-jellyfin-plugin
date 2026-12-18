package com.powerfin.bridge.network

import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.HttpScheme
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.data.TrackEntity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun parsesMusicLibrariesFromUserViewsExcludingNonMusic() {
        val raw = """
            {
              "Items": [
                {"Id": "db4c1708cbb5dd1676284a40f2950aba", "Name": "Films", "CollectionType": "movies"},
                {"Id": "7e64e319657a9516ec78490da03edccb", "Name": "Music", "CollectionType": "music"},
                {"Id": "767bffe4f11c93ef34b805451a696a4e", "Name": "TV Shows", "CollectionType": "tvshows"},
                {"Id": "11112222333344445555666677778888", "Name": "FLAC Archive", "CollectionType": "music"}
              ]
            }
        """.trimIndent()

        val libs = JellyfinApiClient.parseMusicLibrariesPayload(JSONObject(raw))
        assertEquals(2, libs.size)
        assertEquals("7e64e319657a9516ec78490da03edccb", libs[0].id)
        assertEquals("Music", libs[0].name)
        assertEquals("FLAC Archive", libs[1].name)
    }

    @Test
    fun parsesVirtualFoldersRefreshProgressAndBuildsScanUrl() {
        val raw = """
            [
              {
                "ItemId": "db4c1708cbb5dd1676284a40f2950aba",
                "Name": "Films",
                "CollectionType": "movies",
                "RefreshStatus": "Idle",
                "RefreshProgress": null
              },
              {
                "ItemId": "7e64e319-657a-9516-ec78-490da03edccb",
                "Name": "Music",
                "CollectionType": "music",
                "RefreshStatus": "Active",
                "RefreshProgress": 66.4
              }
            ]
        """.trimIndent()

        val progress = JellyfinApiClient.parseVirtualFoldersRefreshProgress(
            JSONArray(raw),
            targetLibraryIds = setOf("7e64e319657a9516ec78490da03edccb")
        )
        assertEquals(1, progress.size)
        assertTrue(progress[0].isActive)
        assertEquals("Music", progress[0].libraryName)
        assertEquals(66.4f, progress[0].progressPercent!!, 0.01f)

        val idleProgress = JellyfinApiClient.parseVirtualFoldersRefreshProgress(
            JSONArray("""[{"ItemId":"7e64e319657a9516ec78490da03edccb","Name":"Music","CollectionType":"music","RefreshStatus":"Idle","RefreshProgress":null}]"""),
            targetLibraryIds = setOf("7e64e319657a9516ec78490da03edccb")
        )
        assertEquals(1, idleProgress.size)
        assertFalse(idleProgress[0].isActive)
        assertNull(idleProgress[0].progressPercent)

        val refreshUrl = JellyfinApiClient.buildItemRefreshUrl(
            "http://localhost:8096/",
            "7e64e319657a9516ec78490da03edccb"
        )
        assertEquals(
            "http://localhost:8096/Items/7e64e319657a9516ec78490da03edccb/Refresh?Recursive=true&ImageRefreshMode=Default&MetadataRefreshMode=Default&ReplaceAllImages=false&ReplaceAllMetadata=false",
            refreshUrl
        )
    }

    @Test
    fun transcodingAudioUrlIsStrictlyGatedBehindPluginMode() {
        val api = JellyfinApiClient()
        val track = TrackEntity(
            id = "track123",
            title = "Song",
            artist = "Artist",
            albumArtist = "Artist",
            album = "Album",
            albumId = "alb1",
            genre = "Rock",
            trackNumber = 1,
            discNumber = 1,
            year = 2024,
            durationMs = 200_000L,
            bitrate = 320_000,
            sizeBytes = 5_000_000L,
            container = "flac",
            mimeType = "audio/flac",
            fileName = "01. Song.flac",
            isFavorite = false,
            playCount = 0,
            hasCover = true,
            hasLyrics = false,
            lyrics = null,
            modifiedMs = 1700000000000L
        )

        val standardCfg = AppConfig(
            serverScheme = HttpScheme.HTTP,
            serverHost = "localhost",
            serverPort = "8096",
            serverMode = ServerMode.STANDARD_JELLYFIN,
            preferredCodec = "opus",
            preferredBitrateKbps = 192
        )
        assertEquals(
            "http://localhost:8096/Items/track123/Download",
            api.buildAudioUrl(standardCfg, track)
        )

        val pluginCfg = standardCfg.copy(serverMode = ServerMode.POWERFIN_PLUGIN)
        assertEquals(
            "http://localhost:8096/Powerfin/audio/track123?codec=opus&bitrate=192",
            api.buildAudioUrl(pluginCfg, track)
        )
        assertEquals(
            "http://localhost:8096/Powerfin/audio/track123?codec=original",
            api.buildAudioUrl(pluginCfg.copy(preferredCodec = "original"), track)
        )

        // Audio requests must disable gzip so reverse proxies never buffer or strip Content-Length
        val req = api.buildAudioRequest(pluginCfg, track, rangeHeader = "bytes=0-")
        assertEquals("identity", req.header("Accept-Encoding"))
        assertEquals("bytes=0-", req.header("Range"))
    }

    @Test
    fun convertsSyncedAndUnsyncedJellyfinLyricsToLrcAndPlainText() {
        val syncedRaw = """
            {
              "Lyrics": [
                {"Text": "Line One", "Start": 200000, "Cues": []},
                {"Text": "Line Two", "Start": 15500000, "Cues": []},
                {"Text": "Line Three", "Start": 634600000, "Cues": []}
              ]
            }
        """.trimIndent()
        val synced = JellyfinApiClient.convertJellyfinLyricsJsonToLrc(JSONObject(syncedRaw))
        assertEquals(
            "[00:00.02]Line One\n[00:01.55]Line Two\n[01:03.46]Line Three",
            synced
        )

        val plainRaw = """
            {
              "Lyrics": [
                {"Text": "[Verse 1]"},
                {"Text": ""},
                {"Text": "Plain embedded line"}
              ]
            }
        """.trimIndent()
        val plain = JellyfinApiClient.convertJellyfinLyricsJsonToLrc(JSONObject(plainRaw))
        assertEquals("[Verse 1]\n\nPlain embedded line", plain)

        assertNull(JellyfinApiClient.convertJellyfinLyricsJsonToLrc(JSONObject("""{"Lyrics":[]}""")))
    }
}
