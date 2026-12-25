package com.powerfin.bridge.data

enum class HttpScheme(val wireValue: String, val displayPrefix: String, val defaultPort: Int) {
    HTTPS("https", "https://", 443),
    HTTP("http", "http://", 80);

    companion object {
        fun fromWire(value: String?): HttpScheme =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: HTTPS
    }
}

enum class ServerMode(val wireValue: String, val label: String) {
    POWERFIN_PLUGIN("plugin", "Enhanced (Powerfin Plugin)"),
    STANDARD_JELLYFIN("standard", "Standard Jellyfin API");

    companion object {
        fun fromWire(value: String?): ServerMode =
            entries.firstOrNull { it.wireValue == value } ?: STANDARD_JELLYFIN
    }
}

enum class CachePolicy(val wireValue: String, val label: String, val description: String) {
    FOREVER(
        wireValue = "forever",
        label = "Forever (Unlimited)",
        description = "Keep every played song permanently on disk up to your full library."
    ),
    MAX_SIZE_MB(
        wireValue = "size_mb",
        label = "Size Limit (MB)",
        description = "Keep offline songs up to a storage cap in MB (max 32,000 MB), evicting least-recently played tracks first."
    ),
    LAST_N_TRACKS(
        wireValue = "last_n_tracks",
        label = "Last Played Tracks",
        description = "Keep only the N most recently played or cached songs, clearing older ones automatically."
    );

    companion object {
        fun fromWire(value: String?): CachePolicy = when (value) {
            "size_gb", "size_mb" -> MAX_SIZE_MB
            else -> entries.firstOrNull { it.wireValue == value } ?: FOREVER
        }
    }
}

enum class PluginHealthState {
    UNKNOWN,
    HEALTHY,
    NOT_INSTALLED,
    ERROR
}

data class JellyfinLibrary(
    val id: String,
    val name: String,
    val collectionType: String = "music"
)

data class JellyfinScanProgress(
    val libraryId: String,
    val libraryName: String,
    val status: String,
    val progressPercent: Float?
) {
    val isActive: Boolean
        get() = status.equals("Active", ignoreCase = true) ||
            status.equals("Queued", ignoreCase = true)
}

data class PluginDiagnostic(
    val state: PluginHealthState = PluginHealthState.UNKNOWN,
    val summary: String = "Not checked yet.",
    val pluginVersion: String = "",
    val capabilities: List<String> = emptyList(),
    val transcodeCacheEnabled: Boolean = false,
    val debugDetails: String = ""
)

data class ParsedServerEndpoint(
    val scheme: HttpScheme,
    val host: String,
    val port: String,
    val basePath: String
)

object ServerUrlHelper {
    const val DEFAULT_JELLYFIN_PORT = "8096"

    fun buildUrl(
        scheme: HttpScheme,
        rawHost: String,
        rawPort: String,
        rawBasePath: String
    ): String {
        val host = rawHost.trim().trim('/')
        if (host.isBlank()) return ""

        val formattedHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val cleanPort = rawPort.trim().filter { it.isDigit() }
        val effectivePort = cleanPort.ifBlank { DEFAULT_JELLYFIN_PORT }
        val portNum = effectivePort.toIntOrNull()
        val portSuffix = when {
            portNum == null || portNum !in 1..65535 -> ""
            portNum == scheme.defaultPort -> ""
            else -> ":$portNum"
        }

        val cleanPath = rawBasePath.trim().trim('/').let { if (it.isEmpty()) "" else "/$it" }
        return "${scheme.wireValue}://$formattedHost$portSuffix$cleanPath"
    }

    /**
     * Parses either a full URL (e.g. https://music.example.com:8443/jellyfin) or a bare host/path
     * into structured fields. Preserves [defaultPort] when no explicit scheme or port is given.
     */
    fun parseInput(
        raw: String,
        fallbackScheme: HttpScheme = HttpScheme.HTTPS,
        fallbackPort: String = DEFAULT_JELLYFIN_PORT
    ): ParsedServerEndpoint {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return ParsedServerEndpoint(fallbackScheme, "", fallbackPort, "")
        }

        val hasExplicitScheme = trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)

        val scheme = when {
            trimmed.startsWith("http://", ignoreCase = true) -> HttpScheme.HTTP
            trimmed.startsWith("https://", ignoreCase = true) -> HttpScheme.HTTPS
            else -> fallbackScheme
        }

        val withoutScheme = trimmed
            .removePrefix("https://").removePrefix("HTTPS://")
            .removePrefix("http://").removePrefix("HTTP://")

        val slashIdx = withoutScheme.indexOf('/')
        val authority = (if (slashIdx >= 0) withoutScheme.substring(0, slashIdx) else withoutScheme).trim()
        val path = (if (slashIdx >= 0) withoutScheme.substring(slashIdx) else "").trim().trimEnd('/')

        var host = authority
        var explicitPort: String? = null

        if (authority.startsWith("[")) {
            val closeIdx = authority.indexOf(']')
            if (closeIdx > 0) {
                host = authority.substring(0, closeIdx + 1)
                val remainder = authority.substring(closeIdx + 1)
                if (remainder.startsWith(":")) {
                    explicitPort = remainder.removePrefix(":").filter { it.isDigit() }
                }
            }
        } else {
            val colonIdx = authority.lastIndexOf(':')
            if (colonIdx > 0 && authority.indexOf(':') == colonIdx) {
                val candidatePort = authority.substring(colonIdx + 1)
                if (candidatePort.isNotEmpty() && candidatePort.all { it.isDigit() }) {
                    host = authority.substring(0, colonIdx)
                    explicitPort = candidatePort
                }
            }
        }

        val resolvedPort = when {
            !explicitPort.isNullOrBlank() -> explicitPort
            hasExplicitScheme -> scheme.defaultPort.toString() // Explicit https://domain -> 443, http://domain -> 80
            else -> fallbackPort
        }

        return ParsedServerEndpoint(
            scheme = scheme,
            host = host.trim(),
            port = resolvedPort,
            basePath = if (path == "/") "" else path
        )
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
    val lyrics: String?,
    val modifiedMs: Long,
    val isCached: Boolean = false,
    val cachedPath: String? = null,
    val cachedSize: Long = 0L,
    val cachedCodec: String = "",
    val lastAccessedMs: Long = 0L
)

data class CatalogSyncDiff(
    val added: Int,
    val updated: Int,
    val deleted: Int,
    val total: Int
) {
    val hasChanges: Boolean
        get() = added > 0 || updated > 0 || deleted > 0

    fun formatSummary(): String {
        if (!hasChanges) {
            return "No changes — library up to date ($total tracks)"
        }
        val parts = ArrayList<String>(3)
        if (added > 0) parts.add("+$added added")
        if (updated > 0) parts.add("$updated updated")
        if (deleted > 0) parts.add("$deleted removed")
        return "${parts.joinToString(", ")} ($total total)"
    }
}

object CachedCodecFormatter {
    /**
     * Formats a concise codec/transcode badge for the Cached Tracks list, e.g.:
     * - "OPUS 192k (from MP3)"
     * - "AAC/M4A 192k (from FLAC)"
     * - "MP3 192k (transcoded)"
     * - "FLAC (Original)"
     */
    fun format(track: TrackEntity): String {
        val origExt = track.container.trim().lowercase()
        val cachedExt = track.cachedPath
            ?.substringAfterLast('/')
            ?.substringAfterLast('.', "")
            ?.trim()
            ?.lowercase()
            .orEmpty()
        val rawTag = track.cachedCodec.trim().lowercase()

        if (rawTag == "original") {
            val fmt = (cachedExt.ifBlank { origExt }).uppercase().ifBlank { "AUDIO" }
            return "$fmt (Original)"
        }

        if (rawTag.isNotBlank()) {
            val codecPart = rawTag.substringBefore(':')
            val bitratePart = rawTag.substringAfter(':', "").takeIf { it.isNotBlank() }
            val codecDisplay = when (codecPart) {
                "opus" -> "OPUS"
                "aac" -> "AAC/M4A"
                "mp3" -> "MP3"
                else -> codecPart.uppercase()
            }
            val bitrateSuffix = if (bitratePart != null) " ${bitratePart}k" else ""
            val sameFormat = origExt == codecPart || (codecPart == "aac" && (origExt == "m4a" || origExt == "aac"))
            return when {
                origExt.isNotBlank() && !sameFormat -> "$codecDisplay$bitrateSuffix (from ${origExt.uppercase()})"
                else -> "$codecDisplay$bitrateSuffix (transcoded)"
            }
        }

        // Legacy rows cached prior to cached_codec tracking: infer from actual cached extension vs original
        if (cachedExt.isNotBlank() && origExt.isNotBlank() && cachedExt != origExt) {
            val cachedDisplay = if (cachedExt == "m4a") "AAC/M4A" else cachedExt.uppercase()
            return "$cachedDisplay (from ${origExt.uppercase()})"
        }
        if (cachedExt.isNotBlank()) {
            if (track.cachedSize > 0L && track.sizeBytes > 0L && track.cachedSize < (track.sizeBytes * 85L) / 100L) {
                return "${cachedExt.uppercase()} (transcoded)"
            }
            return "${cachedExt.uppercase()} (Original)"
        }
        return origExt.uppercase().ifBlank { "AUDIO" }
    }
}

data class LibraryStats(
    val totalTracks: Int,
    val totalAlbums: Int,
    val totalArtists: Int,
    val cachedTracks: Int,
    val cachedBytes: Long
)

data class CoverCacheStats(
    val cachedCovers: Int,
    val totalAlbums: Int,
    val coverBytes: Long
)

data class RedundantCacheStats(
    val redundantAudioFiles: Int = 0,
    val redundantCoverFiles: Int = 0,
    val staleTempFiles: Int = 0,
    val redundantBytes: Long = 0L
) {
    val totalFiles: Int
        get() = redundantAudioFiles + redundantCoverFiles + staleTempFiles
}

data class RedundantCleanupResult(
    val removedAudioFiles: Int = 0,
    val removedCoverFiles: Int = 0,
    val removedTempFiles: Int = 0,
    val freedBytes: Long = 0L
) {
    val totalRemoved: Int
        get() = removedAudioFiles + removedCoverFiles + removedTempFiles
}

data class AlbumSummary(
    val albumId: String,
    val album: String,
    val albumArtist: String,
    val lastModifiedMs: Long
)

enum class CachedTracksSort(val label: String) {
    MOST_RECENT("Most Recent"),
    LARGEST("Largest"),
    TITLE_AZ("Title A–Z")
}

data class CacheEvictionPreview(
    val tracksToDelete: Int,
    val bytesToFree: Long
) {
    val willDeleteAnything: Boolean
        get() = tracksToDelete > 0
}

/**
 * Persistent application configuration.
 *
 * IMPORTANT FOR HUMANS & AI AGENTS:
 * Every stored property declared in this data class MUST be registered in [SettingsSchema.entries].
 * Both SQLite persistence ([PowerfinDatabase]) and JSON export/import ([SettingsBackupCodec]) are
 * driven exclusively by [SettingsSchema.entries], and `SettingsSchemaTest` in CI will fail the build
 * if any property of [AppConfig] is missing from [SettingsSchema.entries].
 */
data class AppConfig(
    // Structured server endpoint (supports reverse proxies with standard ports & base paths)
    val serverScheme: HttpScheme = HttpScheme.HTTPS,
    val serverHost: String = "",
    val serverPort: String = ServerUrlHelper.DEFAULT_JELLYFIN_PORT,
    val serverBasePath: String = "",

    // Jellyfin account & session
    val serverName: String = "Jellyfin",
    val userId: String = "",
    val username: String = "",
    val serverPassword: String = "",
    val accessToken: String = "",
    val deviceId: String = "",

    // Detected server capabilities (runtime)
    val serverMode: ServerMode = ServerMode.STANDARD_JELLYFIN,
    val pluginVersion: String = "",

    // Cache & playback settings
    val cachePolicy: CachePolicy = CachePolicy.FOREVER,
    val maxCacheMb: Int = 4096,
    val maxCachedTracks: Int = 100,
    val preferredCodec: String = "original",
    val preferredBitrateKbps: Int = 192,
    val precacheNextCount: Int = 2,
    val autoCacheAlbumArt: Boolean = true,

    // Forward proxy (supports both HTTP and HTTPS proxy endpoints + HTTP Basic auth)
    val forwardProxyEnabled: Boolean = false,
    val forwardProxyScheme: HttpScheme = HttpScheme.HTTP,
    val forwardProxyHost: String = "",
    val forwardProxyPort: Int = 8080,
    val forwardProxyUsername: String = "",
    val forwardProxyPassword: String = "",

    // Reverse proxy (hidden until enabled; supports base path, Basic auth & custom header)
    val reverseProxyEnabled: Boolean = false,
    val reverseProxyBasicUsername: String = "",
    val reverseProxyBasicPassword: String = "",
    val reverseProxyHeaderName: String = "",
    val reverseProxyHeaderValue: String = "",

    // App management & update checking
    val useProxyForUpdates: Boolean = false,

    // Poweramp display compatibility
    val cleanTrackDisplayNames: Boolean = false,

    // Sync state (runtime)
    val lastSyncCursor: String = "",
    val lastSyncEpochMs: Long = 0L
) {
    val serverUrl: String
        get() = ServerUrlHelper.buildUrl(
            scheme = serverScheme,
            rawHost = serverHost,
            rawPort = serverPort,
            rawBasePath = if (reverseProxyEnabled) serverBasePath else ""
        )

    val isConfigured: Boolean
        get() = serverUrl.isNotBlank() && userId.isNotBlank() && accessToken.isNotBlank()

    companion object {
        const val MAX_CACHE_MB_LIMIT = 32_000
    }
}
