package com.powerfin.bridge.data

/**
 * SINGLE SOURCE OF TRUTH for ALL persistent [AppConfig] settings:
 *  - SQLite persistence ([PowerfinDatabase.loadConfig] / [PowerfinDatabase.saveConfig])
 *  - JSON export & import ([SettingsBackupCodec.exportToJson] / [SettingsBackupCodec.importFromJson])
 *
 * IMPORTANT FOR HUMANS & AI AGENTS:
 * Whenever you add, rename, or remove a property on [AppConfig], you MUST update [entries] here.
 * Because [backupPolicy] is a required parameter with no default, every new setting forces an
 * explicit decision about whether it should be exported/imported.
 *
 * Automated safety net:
 *  `SettingsSchemaTest` (executed on every CI build) inspects every declared field of [AppConfig]
 *  and FAILS THE BUILD if any field is missing from [entries] or fails export/import round-trip.
 */
enum class StorageSecurity {
    PLAIN,
    ENCRYPTED
}

enum class BackupPolicy {
    /** Always included in settings export and import. */
    INCLUDE,

    /** Included in export only when the user enables "Include passwords & tokens". */
    INCLUDE_CREDENTIAL,

    /** Device/session-local runtime state; stored in SQLite but intentionally excluded from backups. */
    EXCLUDE_RUNTIME
}

data class SettingSpec(
    /** Exact Kotlin property name on [AppConfig] (verified by SettingsSchemaTest). */
    val propertyName: String,
    /** Key in SQLite `settings` table. */
    val dbKey: String,
    /** Key in JSON backup under the `settings` object. */
    val backupKey: String,
    val defaultValue: String,
    val security: StorageSecurity = StorageSecurity.PLAIN,
    val backupPolicy: BackupPolicy,
    val read: (AppConfig) -> String,
    val write: (AppConfig, String) -> AppConfig
)

object SettingsSchema {
    const val BACKUP_FORMAT_VERSION = 1

    val entries: List<SettingSpec> = listOf(
        // --- Server Endpoint ---
        SettingSpec(
            propertyName = "serverScheme",
            dbKey = "server_scheme",
            backupKey = "serverScheme",
            defaultValue = HttpScheme.HTTPS.wireValue,
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.serverScheme.wireValue },
            write = { cfg, v -> cfg.copy(serverScheme = HttpScheme.fromWire(v)) }
        ),
        SettingSpec(
            propertyName = "serverHost",
            dbKey = "server_host",
            backupKey = "serverHost",
            defaultValue = "",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.serverHost.trim() },
            write = { cfg, v -> cfg.copy(serverHost = v.trim()) }
        ),
        SettingSpec(
            propertyName = "serverPort",
            dbKey = "server_port",
            backupKey = "serverPort",
            defaultValue = ServerUrlHelper.DEFAULT_JELLYFIN_PORT,
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.serverPort.trim() },
            write = { cfg, v -> cfg.copy(serverPort = v.trim().filter { ch -> ch.isDigit() }) }
        ),
        SettingSpec(
            propertyName = "serverBasePath",
            dbKey = "server_base_path",
            backupKey = "serverBasePath",
            defaultValue = "",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.serverBasePath.trim() },
            write = { cfg, v -> cfg.copy(serverBasePath = v.trim()) }
        ),

        // --- Jellyfin Account & Session ---
        SettingSpec(
            propertyName = "serverName",
            dbKey = "server_name",
            backupKey = "serverName",
            defaultValue = "Jellyfin",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.serverName },
            write = { cfg, v -> cfg.copy(serverName = v.ifBlank { "Jellyfin" }) }
        ),
        SettingSpec(
            propertyName = "userId",
            dbKey = "user_id",
            backupKey = "userId",
            defaultValue = "",
            backupPolicy = BackupPolicy.INCLUDE_CREDENTIAL,
            read = { it.userId },
            write = { cfg, v -> cfg.copy(userId = v.trim()) }
        ),
        SettingSpec(
            propertyName = "username",
            dbKey = "username",
            backupKey = "username",
            defaultValue = "",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.username },
            write = { cfg, v -> cfg.copy(username = v.trim()) }
        ),
        SettingSpec(
            propertyName = "serverPassword",
            dbKey = "server_password",
            backupKey = "serverPassword",
            defaultValue = "",
            security = StorageSecurity.ENCRYPTED,
            backupPolicy = BackupPolicy.INCLUDE_CREDENTIAL,
            read = { it.serverPassword },
            write = { cfg, v -> cfg.copy(serverPassword = v) }
        ),
        SettingSpec(
            propertyName = "accessToken",
            dbKey = "access_token",
            backupKey = "accessToken",
            defaultValue = "",
            security = StorageSecurity.ENCRYPTED,
            backupPolicy = BackupPolicy.INCLUDE_CREDENTIAL,
            read = { it.accessToken },
            write = { cfg, v -> cfg.copy(accessToken = v) }
        ),
        SettingSpec(
            propertyName = "deviceId",
            dbKey = "device_id",
            backupKey = "deviceId",
            defaultValue = "",
            backupPolicy = BackupPolicy.EXCLUDE_RUNTIME,
            read = { it.deviceId },
            write = { cfg, v -> cfg.copy(deviceId = v) }
        ),

        // --- Server / Plugin Runtime State ---
        SettingSpec(
            propertyName = "serverMode",
            dbKey = "server_mode",
            backupKey = "serverMode",
            defaultValue = ServerMode.STANDARD_JELLYFIN.wireValue,
            backupPolicy = BackupPolicy.EXCLUDE_RUNTIME,
            read = { it.serverMode.wireValue },
            write = { cfg, v -> cfg.copy(serverMode = ServerMode.fromWire(v)) }
        ),
        SettingSpec(
            propertyName = "pluginVersion",
            dbKey = "plugin_version",
            backupKey = "pluginVersion",
            defaultValue = "",
            backupPolicy = BackupPolicy.EXCLUDE_RUNTIME,
            read = { it.pluginVersion },
            write = { cfg, v -> cfg.copy(pluginVersion = v) }
        ),

        // --- Caching & Playback ---
        SettingSpec(
            propertyName = "cachePolicy",
            dbKey = "cache_policy",
            backupKey = "cachePolicy",
            defaultValue = CachePolicy.FOREVER.wireValue,
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.cachePolicy.wireValue },
            write = { cfg, v -> cfg.copy(cachePolicy = CachePolicy.fromWire(v)) }
        ),
        SettingSpec(
            propertyName = "maxCacheMb",
            dbKey = "max_cache_mb",
            backupKey = "maxCacheMb",
            defaultValue = "4096",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.maxCacheMb.toString() },
            write = { cfg, v ->
                cfg.copy(maxCacheMb = (v.toIntOrNull() ?: 4096).coerceIn(1, AppConfig.MAX_CACHE_MB_LIMIT))
            }
        ),
        SettingSpec(
            propertyName = "maxCachedTracks",
            dbKey = "max_cached_tracks",
            backupKey = "maxCachedTracks",
            defaultValue = "100",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.maxCachedTracks.toString() },
            write = { cfg, v -> cfg.copy(maxCachedTracks = (v.toIntOrNull() ?: 100).coerceIn(1, 100_000)) }
        ),
        SettingSpec(
            propertyName = "preferredCodec",
            dbKey = "preferred_codec",
            backupKey = "preferredCodec",
            defaultValue = "original",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.preferredCodec },
            write = { cfg, v -> cfg.copy(preferredCodec = v.ifBlank { "original" }) }
        ),
        SettingSpec(
            propertyName = "preferredBitrateKbps",
            dbKey = "preferred_bitrate_kbps",
            backupKey = "preferredBitrateKbps",
            defaultValue = "192",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.preferredBitrateKbps.toString() },
            write = { cfg, v -> cfg.copy(preferredBitrateKbps = (v.toIntOrNull() ?: 192).coerceIn(64, 320)) }
        ),
        SettingSpec(
            propertyName = "precacheNextCount",
            dbKey = "precache_next_count",
            backupKey = "precacheNextCount",
            defaultValue = "2",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.precacheNextCount.toString() },
            write = { cfg, v -> cfg.copy(precacheNextCount = (v.toIntOrNull() ?: 2).coerceIn(0, 5)) }
        ),
        SettingSpec(
            propertyName = "autoCacheAlbumArt",
            dbKey = "auto_cache_album_art",
            backupKey = "autoCacheAlbumArt",
            defaultValue = "true",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.autoCacheAlbumArt.toString() },
            write = { cfg, v -> cfg.copy(autoCacheAlbumArt = !v.equals("false", ignoreCase = true)) }
        ),

        // --- Forward Proxy (HTTP or HTTPS proxy with optional HTTP Basic credentials) ---
        SettingSpec(
            propertyName = "forwardProxyEnabled",
            dbKey = "forward_proxy_enabled",
            backupKey = "forwardProxyEnabled",
            defaultValue = "false",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.forwardProxyEnabled.toString() },
            write = { cfg, v -> cfg.copy(forwardProxyEnabled = v.equals("true", ignoreCase = true)) }
        ),
        SettingSpec(
            propertyName = "forwardProxyScheme",
            dbKey = "forward_proxy_scheme",
            backupKey = "forwardProxyScheme",
            defaultValue = HttpScheme.HTTP.wireValue,
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.forwardProxyScheme.wireValue },
            write = { cfg, v -> cfg.copy(forwardProxyScheme = HttpScheme.fromWire(v)) }
        ),
        SettingSpec(
            propertyName = "forwardProxyHost",
            dbKey = "forward_proxy_host",
            backupKey = "forwardProxyHost",
            defaultValue = "",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.forwardProxyHost.trim() },
            write = { cfg, v -> cfg.copy(forwardProxyHost = v.trim()) }
        ),
        SettingSpec(
            propertyName = "forwardProxyPort",
            dbKey = "forward_proxy_port",
            backupKey = "forwardProxyPort",
            defaultValue = "8080",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.forwardProxyPort.toString() },
            write = { cfg, v -> cfg.copy(forwardProxyPort = (v.toIntOrNull() ?: 8080).coerceIn(1, 65535)) }
        ),
        SettingSpec(
            propertyName = "forwardProxyUsername",
            dbKey = "forward_proxy_username",
            backupKey = "forwardProxyUsername",
            defaultValue = "",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.forwardProxyUsername },
            write = { cfg, v -> cfg.copy(forwardProxyUsername = v) }
        ),
        SettingSpec(
            propertyName = "forwardProxyPassword",
            dbKey = "forward_proxy_password",
            backupKey = "forwardProxyPassword",
            defaultValue = "",
            security = StorageSecurity.ENCRYPTED,
            backupPolicy = BackupPolicy.INCLUDE_CREDENTIAL,
            read = { it.forwardProxyPassword },
            write = { cfg, v -> cfg.copy(forwardProxyPassword = v) }
        ),

        // --- Reverse Proxy Flag, Base Path & Optional Auth / Custom Header ---
        SettingSpec(
            propertyName = "reverseProxyEnabled",
            dbKey = "reverse_proxy_enabled",
            backupKey = "reverseProxyEnabled",
            defaultValue = "false",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.reverseProxyEnabled.toString() },
            write = { cfg, v -> cfg.copy(reverseProxyEnabled = v.equals("true", ignoreCase = true)) }
        ),
        SettingSpec(
            propertyName = "reverseProxyBasicUsername",
            dbKey = "reverse_proxy_basic_username",
            backupKey = "reverseProxyBasicUsername",
            defaultValue = "",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.reverseProxyBasicUsername },
            write = { cfg, v -> cfg.copy(reverseProxyBasicUsername = v) }
        ),
        SettingSpec(
            propertyName = "reverseProxyBasicPassword",
            dbKey = "reverse_proxy_basic_password",
            backupKey = "reverseProxyBasicPassword",
            defaultValue = "",
            security = StorageSecurity.ENCRYPTED,
            backupPolicy = BackupPolicy.INCLUDE_CREDENTIAL,
            read = { it.reverseProxyBasicPassword },
            write = { cfg, v -> cfg.copy(reverseProxyBasicPassword = v) }
        ),
        SettingSpec(
            propertyName = "reverseProxyHeaderName",
            dbKey = "reverse_proxy_header_name",
            backupKey = "reverseProxyHeaderName",
            defaultValue = "",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.reverseProxyHeaderName.trim() },
            write = { cfg, v -> cfg.copy(reverseProxyHeaderName = v.trim()) }
        ),
        SettingSpec(
            propertyName = "reverseProxyHeaderValue",
            dbKey = "reverse_proxy_header_value",
            backupKey = "reverseProxyHeaderValue",
            defaultValue = "",
            security = StorageSecurity.ENCRYPTED,
            backupPolicy = BackupPolicy.INCLUDE_CREDENTIAL,
            read = { it.reverseProxyHeaderValue },
            write = { cfg, v -> cfg.copy(reverseProxyHeaderValue = v) }
        ),

        // --- App Management & Updates ---
        SettingSpec(
            propertyName = "useProxyForUpdates",
            dbKey = "use_proxy_for_updates",
            backupKey = "useProxyForUpdates",
            defaultValue = "false",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.useProxyForUpdates.toString() },
            write = { cfg, v -> cfg.copy(useProxyForUpdates = v.equals("true", ignoreCase = true)) }
        ),

        // --- Poweramp Display Compatibility ---
        SettingSpec(
            propertyName = "cleanTrackDisplayNames",
            dbKey = "clean_track_display_names",
            backupKey = "cleanTrackDisplayNames",
            defaultValue = "false",
            backupPolicy = BackupPolicy.INCLUDE,
            read = { it.cleanTrackDisplayNames.toString() },
            write = { cfg, v -> cfg.copy(cleanTrackDisplayNames = v.equals("true", ignoreCase = true)) }
        ),

        // --- Sync Runtime Metadata ---
        SettingSpec(
            propertyName = "lastSyncCursor",
            dbKey = "last_sync_cursor",
            backupKey = "lastSyncCursor",
            defaultValue = "",
            backupPolicy = BackupPolicy.EXCLUDE_RUNTIME,
            read = { it.lastSyncCursor },
            write = { cfg, v -> cfg.copy(lastSyncCursor = v) }
        ),
        SettingSpec(
            propertyName = "lastSyncEpochMs",
            dbKey = "last_sync_epoch_ms",
            backupKey = "lastSyncEpochMs",
            defaultValue = "0",
            backupPolicy = BackupPolicy.EXCLUDE_RUNTIME,
            read = { it.lastSyncEpochMs.toString() },
            write = { cfg, v -> cfg.copy(lastSyncEpochMs = v.toLongOrNull() ?: 0L) }
        )
    )
}
