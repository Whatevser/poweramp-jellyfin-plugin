package com.powerfin.bridge.network

import android.os.Build
import android.util.Base64
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.data.TrackEntity
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class AuthResult(
    val userId: String,
    val accessToken: String,
    val serverName: String,
    val serverMode: ServerMode,
    val pluginVersion: String
)

data class SyncOutcome(
    val tracksSynced: Int,
    val deletedCount: Int,
    val newCursor: String,
    val usedPlugin: Boolean
)

/**
 * Dual-mode Jellyfin 10.11 / 12.x API client.
 * Automatically detects the Powerfin Jellyfin plugin via GET /Powerfin/ping and uses
 * sub-second delta sync + waveforms + guaranteed byte-range audio when present;
 * falls back seamlessly to pure standard Jellyfin 10.11/12.x REST APIs when absent.
 */
class JellyfinApiClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun buildAuthHeader(deviceId: String, accessToken: String? = null): String {
        val safeDevice = Build.MODEL.replace("\"", "").ifBlank { "Android" }
        val base = """MediaBrowser Client="Powerfin", Device="$safeDevice", DeviceId="$deviceId", Version="1.0.0""""
        return if (!accessToken.isNullOrBlank()) """$base, Token="$accessToken"""" else base
    }

    @Throws(IOException::class)
    fun authenticate(rawServerUrl: String, username: String, password: String, deviceId: String): AuthResult {
        val baseUrl = normalizeUrl(rawServerUrl)
        val bodyJson = JSONObject()
            .put("Username", username)
            .put("Pw", password)
            .toString()

        val request = Request.Builder()
            .url("$baseUrl/Users/AuthenticateByName")
            .header("Authorization", buildAuthHeader(deviceId))
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Jellyfin login failed (HTTP ${resp.code})")
            }
            val payload = JSONObject(resp.body?.string().orEmpty())
            val token = payload.getString("AccessToken")
            val userId = payload.getJSONObject("User").getString("Id")

            val serverName = fetchServerName(baseUrl, deviceId, token)
            val (mode, pluginVer) = detectPlugin(baseUrl, deviceId, token)
            return AuthResult(userId, token, serverName, mode, pluginVer)
        }
    }

    fun detectPlugin(baseUrl: String, deviceId: String, token: String): Pair<ServerMode, String> {
        val req = Request.Builder()
            .url("${normalizeUrl(baseUrl)}/Powerfin/ping")
            .header("Authorization", buildAuthHeader(deviceId, token))
            .get()
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val json = JSONObject(resp.body?.string().orEmpty())
                    if (json.optString("plugin").equals("Powerfin", ignoreCase = true)) {
                        return ServerMode.POWERFIN_PLUGIN to json.optString("version", "1.0.0")
                    }
                }
                ServerMode.STANDARD_JELLYFIN to ""
            }
        } catch (_: Exception) {
            ServerMode.STANDARD_JELLYFIN to ""
        }
    }

    private fun fetchServerName(baseUrl: String, deviceId: String, token: String): String {
        val req = Request.Builder()
            .url("$baseUrl/System/Info/Public")
            .header("Authorization", buildAuthHeader(deviceId, token))
            .get()
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    JSONObject(resp.body?.string().orEmpty()).optString("ServerName", "Jellyfin")
                } else {
                    "Jellyfin"
                }
            }
        } catch (_: Exception) {
            "Jellyfin"
        }
    }

    /**
     * Performs either sub-second Powerfin Plugin delta sync or paginated Standard Jellyfin 12.x sync.
     */
    @Throws(IOException::class)
    fun syncLibrary(
        config: AppConfig,
        forceFull: Boolean,
        onBatchReady: (tracks: List<TrackEntity>, replaceAll: Boolean, deletedIds: List<String>) -> Unit
    ): SyncOutcome {
        val baseUrl = normalizeUrl(config.serverUrl)
        val (detectedMode, _) = detectPlugin(baseUrl, config.deviceId, config.accessToken)

        return if (detectedMode == ServerMode.POWERFIN_PLUGIN) {
            syncViaPowerfinPlugin(config, baseUrl, forceFull, onBatchReady)
        } else {
            syncViaStandardJellyfin(config, baseUrl, onBatchReady)
        }
    }

    private fun syncViaPowerfinPlugin(
        config: AppConfig,
        baseUrl: String,
        forceFull: Boolean,
        onBatchReady: (List<TrackEntity>, Boolean, List<String>) -> Unit
    ): SyncOutcome {
        val cursorParam = if (!forceFull && config.lastSyncCursor.isNotBlank()) {
            "?since=${URLEncoder.encode(config.lastSyncCursor, "UTF-8")}"
        } else {
            ""
        }

        val req = Request.Builder()
            .url("$baseUrl/Powerfin/sync$cursorParam")
            .header("Authorization", buildAuthHeader(config.deviceId, config.accessToken))
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                // Gracefully fall back to standard API if plugin route errors out
                return syncViaStandardJellyfin(config, baseUrl, onBatchReady)
            }

            val json = JSONObject(resp.body?.string().orEmpty())
            val isFull = json.optBoolean("fullSync", forceFull)
            val newCursor = json.optString("serverCursorUtc", "")
            val tracksArr = json.optJSONArray("tracks") ?: JSONArray()
            val deletedArr = json.optJSONArray("deletedIds") ?: JSONArray()

            val tracks = ArrayList<TrackEntity>(tracksArr.length())
            for (i in 0 until tracksArr.length()) {
                val obj = tracksArr.getJSONObject(i)
                val waveB64 = obj.optString("waveformBase64", "")
                val waveBytes = if (waveB64.isNotBlank()) {
                    runCatching { Base64.decode(waveB64, Base64.DEFAULT) }.getOrNull()
                } else null

                tracks.add(
                    TrackEntity(
                        id = obj.getString("id"),
                        title = obj.optString("title", "Unknown Track"),
                        artist = obj.optString("artist", "Unknown Artist"),
                        albumArtist = obj.optString("albumArtist", "Unknown Artist"),
                        album = obj.optString("album", "Unknown Album"),
                        albumId = obj.optString("albumId", obj.getString("id")),
                        genre = obj.optString("genre", ""),
                        trackNumber = obj.optInt("trackNumber", 0),
                        discNumber = obj.optInt("discNumber", 1),
                        year = obj.optInt("year", 0),
                        durationMs = obj.optLong("durationMs", 0L),
                        bitrate = obj.optInt("bitrate", 0),
                        sizeBytes = obj.optLong("sizeBytes", 0L),
                        container = obj.optString("container", "mp3"),
                        mimeType = obj.optString("mimeType", "audio/mpeg"),
                        fileName = obj.optString("fileName", "${obj.getString("id")}.mp3"),
                        isFavorite = obj.optBoolean("isFavorite", false),
                        playCount = obj.optInt("playCount", 0),
                        hasCover = obj.optBoolean("hasCover", false),
                        hasLyrics = obj.optBoolean("hasLyrics", false),
                        waveform = waveBytes,
                        lyrics = null,
                        modifiedMs = obj.optLong("modifiedEpochMs", System.currentTimeMillis())
                    )
                )
            }

            val deleted = ArrayList<String>(deletedArr.length())
            for (i in 0 until deletedArr.length()) {
                deleted.add(deletedArr.getString(i))
            }

            onBatchReady(tracks, isFull, deleted)
            return SyncOutcome(tracks.size, deleted.size, newCursor, usedPlugin = true)
        }
    }

    private fun syncViaStandardJellyfin(
        config: AppConfig,
        baseUrl: String,
        onBatchReady: (List<TrackEntity>, Boolean, List<String>) -> Unit
    ): SyncOutcome {
        val allTracks = ArrayList<TrackEntity>()
        var startIndex = 0
        val pageSize = 500

        while (true) {
            val url = "$baseUrl/Users/${config.userId}/Items" +
                "?IncludeItemTypes=Audio" +
                "&Recursive=true" +
                "&Fields=MediaSources,Genres,DateCreated,Path,ParentId" +
                "&EnableTotalRecordCount=false" +
                "&Limit=$pageSize" +
                "&StartIndex=$startIndex"

            val req = Request.Builder()
                .url(url)
                .header("Authorization", buildAuthHeader(config.deviceId, config.accessToken))
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Jellyfin Items sync failed (HTTP ${resp.code})")
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                val items = root.optJSONArray("Items") ?: JSONArray()
                if (items.length() == 0) {
                    onBatchReady(allTracks, true, emptyList())
                    return SyncOutcome(allTracks.size, 0, "", usedPlugin = false)
                }

                for (i in 0 until items.length()) {
                    allTracks.add(parseStandardItem(items.getJSONObject(i)))
                }

                if (items.length() < pageSize) {
                    onBatchReady(allTracks, true, emptyList())
                    return SyncOutcome(allTracks.size, 0, "", usedPlugin = false)
                }
                startIndex += items.length()
            }
        }
    }

    private fun parseStandardItem(obj: JSONObject): TrackEntity {
        val id = obj.getString("Id")
        val mediaSources = obj.optJSONArray("MediaSources")
        val firstSource = if (mediaSources != null && mediaSources.length() > 0) mediaSources.getJSONObject(0) else null
        val path = obj.optString("Path", firstSource?.optString("Path", "") ?: "")
        val rawFileName = path.substringAfterLast('/').substringAfterLast('\\')
        val ext = rawFileName.substringAfterLast('.', "").lowercase()
            .ifBlank { firstSource?.optString("Container", "mp3")?.lowercase() ?: "mp3" }

        val artistsArr = obj.optJSONArray("Artists")
        val primaryArtist = if (artistsArr != null && artistsArr.length() > 0) {
            artistsArr.optString(0, "Unknown Artist")
        } else {
            obj.optString("AlbumArtist", "Unknown Artist")
        }
        val albumArtist = obj.optString("AlbumArtist", primaryArtist).ifBlank { primaryArtist }
        val genresArr = obj.optJSONArray("Genres")
        val genre = if (genresArr != null && genresArr.length() > 0) genresArr.optString(0, "") else ""
        val userData = obj.optJSONObject("UserData")
        val imageTags = obj.optJSONObject("ImageTags")
        val albumId = obj.optString("AlbumId", obj.optString("ParentId", id)).ifBlank { id }

        return TrackEntity(
            id = id,
            title = obj.optString("Name", rawFileName.substringBeforeLast('.').ifBlank { "Unknown Track" }),
            artist = primaryArtist,
            albumArtist = albumArtist,
            album = obj.optString("Album", "Unknown Album").ifBlank { "Unknown Album" },
            albumId = albumId,
            genre = genre,
            trackNumber = obj.optInt("IndexNumber", 0),
            discNumber = obj.optInt("ParentIndexNumber", 1),
            year = obj.optInt("ProductionYear", 0),
            durationMs = obj.optLong("RunTimeTicks", 0L) / 10_000L,
            bitrate = firstSource?.optInt("Bitrate", 0) ?: 0,
            sizeBytes = firstSource?.optLong("Size", 0L) ?: 0L,
            container = ext,
            mimeType = resolveMime(ext),
            fileName = rawFileName.ifBlank { "$id.$ext" },
            isFavorite = userData?.optBoolean("IsFavorite", false) ?: false,
            playCount = userData?.optInt("PlayCount", 0) ?: 0,
            hasCover = (imageTags != null && imageTags.has("Primary")) || obj.optString("AlbumPrimaryImageTag").isNotBlank(),
            hasLyrics = obj.optBoolean("HasLyrics", false),
            waveform = null,
            lyrics = null,
            modifiedMs = System.currentTimeMillis()
        )
    }

    /**
     * Builds the authenticated audio download/stream URL for both Plugin and Standard modes.
     */
    fun buildAudioUrl(config: AppConfig, track: TrackEntity, includeTokenQuery: Boolean = false): String {
        val baseUrl = normalizeUrl(config.serverUrl)
        val wantTranscode = config.preferredCodec != "original"
        val url = if (config.serverMode == ServerMode.POWERFIN_PLUGIN) {
            if (wantTranscode) {
                "$baseUrl/Powerfin/audio/${track.id}?codec=${config.preferredCodec}&bitrate=${config.preferredBitrateKbps}"
            } else {
                "$baseUrl/Powerfin/audio/${track.id}?codec=original"
            }
        } else {
            if (wantTranscode) {
                val bps = config.preferredBitrateKbps * 1000
                "$baseUrl/Audio/${track.id}/universal" +
                    "?UserId=${config.userId}" +
                    "&DeviceId=${config.deviceId}" +
                    "&MaxStreamingBitrate=$bps" +
                    "&Container=${config.preferredCodec}" +
                    "&AudioCodec=${config.preferredCodec}" +
                    "&TranscodingContainer=${config.preferredCodec}" +
                    "&TranscodingProtocol=http"
            } else {
                // /Items/{id}/Download avoids Jellyfin 10.11 /Audio/{id}/stream MIME & range regressions.
                "$baseUrl/Items/${track.id}/Download"
            }
        }

        return if (includeTokenQuery) {
            val sep = if (url.contains('?')) '&' else '?'
            "$url${sep}api_key=${URLEncoder.encode(config.accessToken, "UTF-8")}"
        } else {
            url
        }
    }

    fun buildAudioRequest(config: AppConfig, track: TrackEntity, rangeHeader: String? = null): Request {
        val builder = Request.Builder()
            .url(buildAudioUrl(config, track, includeTokenQuery = false))
            .header("Authorization", buildAuthHeader(config.deviceId, config.accessToken))
            .get()
        if (!rangeHeader.isNullOrBlank()) {
            builder.header("Range", rangeHeader)
        }
        return builder.build()
    }

    fun downloadCover(config: AppConfig, albumId: String, destFile: File): Boolean {
        val baseUrl = normalizeUrl(config.serverUrl)
        val req = Request.Builder()
            .url("$baseUrl/Items/$albumId/Images/Primary?maxWidth=600&quality=85")
            .header("Authorization", buildAuthHeader(config.deviceId, config.accessToken))
            .get()
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val bytes = resp.body?.bytes() ?: return false
                if (bytes.isEmpty()) return false
                val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(destFile)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun fetchLyrics(config: AppConfig, trackId: String): String? {
        val baseUrl = normalizeUrl(config.serverUrl)
        val url = if (config.serverMode == ServerMode.POWERFIN_PLUGIN) {
            "$baseUrl/Powerfin/lyrics/$trackId"
        } else {
            "$baseUrl/Audio/$trackId/Lyrics"
        }

        val req = Request.Builder()
            .url(url)
            .header("Authorization", buildAuthHeader(config.deviceId, config.accessToken))
            .get()
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                if (config.serverMode == ServerMode.POWERFIN_PLUGIN) {
                    json.optString("content").takeIf { it.isNotBlank() }
                } else {
                    convertJellyfinLyricsJsonToLrc(json)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun scrobblePlayed(config: AppConfig, trackId: String, isFavorite: Boolean? = null) {
        val baseUrl = normalizeUrl(config.serverUrl)
        val auth = buildAuthHeader(config.deviceId, config.accessToken)
        runCatching {
            if (config.serverMode == ServerMode.POWERFIN_PLUGIN) {
                val payload = JSONObject()
                    .put("itemId", trackId)
                    .put("markPlayed", true)
                    .put("playedAtEpochMs", System.currentTimeMillis())
                if (isFavorite != null) payload.put("isFavorite", isFavorite)

                val req = Request.Builder()
                    .url("$baseUrl/Powerfin/scrobble")
                    .header("Authorization", auth)
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()
                httpClient.newCall(req).execute().close()
            } else {
                val req = Request.Builder()
                    .url("$baseUrl/Users/${config.userId}/PlayedItems/$trackId")
                    .header("Authorization", auth)
                    .post("".toRequestBody(jsonMediaType))
                    .build()
                httpClient.newCall(req).execute().close()
            }
        }
    }

    private fun convertJellyfinLyricsJsonToLrc(json: JSONObject): String? {
        val lyricsArr = json.optJSONArray("Lyrics") ?: return null
        if (lyricsArr.length() == 0) return null
        val sb = StringBuilder()
        for (i in 0 until lyricsArr.length()) {
            val line = lyricsArr.getJSONObject(i)
            val text = line.optString("Text", "")
            val startTicks = line.optLong("Start", -1L)
            if (startTicks >= 0L) {
                val totalMs = startTicks / 10_000L
                val minutes = totalMs / 60_000L
                val seconds = (totalMs % 60_000L) / 1000L
                val centis = (totalMs % 1000L) / 10L
                sb.append(String.format("[%02d:%02d.%02d]%s\n", minutes, seconds, centis, text))
            } else {
                sb.append(text).append('\n')
            }
        }
        return sb.toString().trim().takeIf { it.isNotBlank() }
    }

    companion object {
        fun normalizeUrl(url: String): String {
            val trimmed = url.trim().trimEnd('/')
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "https://$trimmed"
            }
        }

        fun resolveMime(ext: String): String = when (ext.lowercase()) {
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            "m4a", "aac", "mp4", "alac" -> "audio/mp4"
            "opus", "ogg", "oga" -> "audio/ogg"
            "wav" -> "audio/wav"
            "wv" -> "audio/x-wavpack"
            "ape" -> "audio/x-ape"
            else -> "audio/mpeg"
        }
    }
}
