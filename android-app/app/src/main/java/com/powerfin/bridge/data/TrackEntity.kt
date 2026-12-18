package com.powerfin.bridge.data

enum class ServerMode(val wireValue: String, val label: String) {
    POWERFIN_PLUGIN("plugin", "Enhanced (Powerfin Plugin)"),
    STANDARD_JELLYFIN("standard", "Standard Jellyfin API");

    companion object {
        fun fromWire(value: String?): ServerMode =
            entries.firstOrNull { it.wireValue == value } ?: STANDARD_JELLYFIN
    }
}

enum class PlaybackStrategy(val wireValue: String, val label: String) {
    PROGRESSIVE_BURST_CACHE("burst", "Progressive Burst-Cache (1x data)"),
    DIRECT_STREAM_PLUS_CACHE("direct", "Direct Stream + Background Cache (anti-kill)");

    companion object {
        fun fromWire(value: String?): PlaybackStrategy =
            entries.firstOrNull { it.wireValue == value } ?: PROGRESSIVE_BURST_CACHE
    }
}

data class TrackEntity(
    val id: String,
    val title: String,
    val artist: String,
    val albumArtist: String,
    val album: String,
    val albumId: String,
    val genre: String,
    val trackNumber: Int,
    val discNumber: Int,
    val year: Int,
    val durationMs: Long,
    val bitrate: Int,
    val sizeBytes: Long,
    val container: String,
    val mimeType: String,
    val fileName: String,
    val isFavorite: Boolean,
    val playCount: Int,
    val hasCover: Boolean,
    val hasLyrics: Boolean,
    val waveform: ByteArray?,
    val lyrics: String?,
    val modifiedMs: Long,
    val isCached: Boolean = false,
    val cachedPath: String? = null,
    val cachedSize: Long = 0L,
    val lastAccessedMs: Long = 0L
)

data class LibraryStats(
    val totalTracks: Int,
    val totalAlbums: Int,
    val totalArtists: Int,
    val cachedTracks: Int,
    val cachedBytes: Long
)

data class AppConfig(
    val serverUrl: String = "",
    val serverName: String = "Jellyfin",
    val userId: String = "",
    val username: String = "",
    val accessToken: String = "",
    val deviceId: String = "",
    val serverMode: ServerMode = ServerMode.STANDARD_JELLYFIN,
    val pluginVersion: String = "",
    val cacheUnlimited: Boolean = true,
    val maxCacheGb: Int = 32,
    val playbackStrategy: PlaybackStrategy = PlaybackStrategy.PROGRESSIVE_BURST_CACHE,
    val preferredCodec: String = "original",
    val preferredBitrateKbps: Int = 192,
    val precacheNextCount: Int = 2,
    val lastSyncCursor: String = "",
    val lastSyncEpochMs: Long = 0L
) {
    val isConfigured: Boolean
        get() = serverUrl.isNotBlank() && userId.isNotBlank() && accessToken.isNotBlank()
}
