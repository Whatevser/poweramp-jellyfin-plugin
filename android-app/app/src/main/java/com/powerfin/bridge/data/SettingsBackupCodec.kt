package com.powerfin.bridge.data

import org.json.JSONObject

data class SettingsImportResult(
    val config: AppConfig,
    val importedFieldCount: Int,
    val includedCredentials: Boolean,
    val ignoredUnknownKeys: List<String>
)

/**
 * JSON export/import codec driven strictly by [SettingsSchema.entries].
 * To add new settings to backup/restore, register them in [SettingsSchema.entries] — do NOT
 * hardcode keys in this file.
 */
object SettingsBackupCodec {
    private const val KEY_APP = "app"
    private const val KEY_SCHEMA_VERSION = "schemaVersion"
    private const val KEY_EXPORTED_AT_EPOCH_MS = "exportedAtEpochMs"
    private const val KEY_INCLUDES_CREDENTIALS = "includesCredentials"
    private const val KEY_SETTINGS = "settings"

    fun exportToJson(
        config: AppConfig,
        includeCredentials: Boolean,
        exportedAtEpochMs: Long = System.currentTimeMillis()
    ): String {
        val settingsJson = JSONObject()
        for (spec in SettingsSchema.entries) {
            val shouldExport = when (spec.backupPolicy) {
                BackupPolicy.INCLUDE -> true
                BackupPolicy.INCLUDE_CREDENTIAL -> includeCredentials
                BackupPolicy.EXCLUDE_RUNTIME -> false
            }
            if (shouldExport) {
                settingsJson.put(spec.backupKey, spec.read(config))
            }
        }

        val root = JSONObject().apply {
            put(KEY_APP, "Powerfin")
            put(KEY_SCHEMA_VERSION, SettingsSchema.BACKUP_FORMAT_VERSION)
            put(KEY_EXPORTED_AT_EPOCH_MS, exportedAtEpochMs)
            put(KEY_INCLUDES_CREDENTIALS, includeCredentials)
            put(KEY_SETTINGS, settingsJson)
        }
        return root.toString(2)
    }

    fun importFromJson(rawJson: String, existingConfig: AppConfig): SettingsImportResult {
        val root = try {
            JSONObject(rawJson)
        } catch (ex: Exception) {
            throw IllegalArgumentException("Invalid JSON backup file: ${ex.message}")
        }

        val settingsObj = root.optJSONObject(KEY_SETTINGS)
            ?: throw IllegalArgumentException("Missing 'settings' object in Powerfin backup file.")

        var updated = existingConfig
        var importedCount = 0
        var importedAnyCredential = false
        val knownBackupKeys = HashSet<String>()

        for (spec in SettingsSchema.entries) {
            if (spec.backupPolicy == BackupPolicy.EXCLUDE_RUNTIME) continue
            knownBackupKeys.add(spec.backupKey)

            if (settingsObj.has(spec.backupKey) && !settingsObj.isNull(spec.backupKey)) {
                val rawValue = settingsObj.opt(spec.backupKey)?.toString() ?: ""
                updated = spec.write(updated, rawValue)
                importedCount++
                if (spec.backupPolicy == BackupPolicy.INCLUDE_CREDENTIAL && rawValue.isNotBlank()) {
                    importedAnyCredential = true
                }
            }
        }

        // Legacy fallback: allow older/manual backups specifying a flat "serverUrl" or "cacheUnlimited"
        if (!settingsObj.has("serverHost") && settingsObj.has("serverUrl")) {
            val legacyUrl = settingsObj.optString("serverUrl", "")
            if (legacyUrl.isNotBlank()) {
                val parsed = ServerUrlHelper.parseInput(legacyUrl)
                updated = updated.copy(
                    serverScheme = parsed.scheme,
                    serverHost = parsed.host,
                    serverPort = parsed.port,
                    serverBasePath = parsed.basePath
                )
                importedCount++
            }
            knownBackupKeys.add("serverUrl")
        }
        if (!settingsObj.has("cachePolicy") && settingsObj.has("cacheUnlimited")) {
            val unlimited = settingsObj.optBoolean("cacheUnlimited", true)
            updated = updated.copy(
                cachePolicy = if (unlimited) CachePolicy.FOREVER else CachePolicy.MAX_SIZE_MB
            )
            importedCount++
            knownBackupKeys.add("cacheUnlimited")
        }
        if (!settingsObj.has("maxCacheMb") && settingsObj.has("maxCacheGb")) {
            val legacyGb = settingsObj.optInt("maxCacheGb", 4)
            updated = updated.copy(
                maxCacheMb = (legacyGb * 1024).coerceIn(1, AppConfig.MAX_CACHE_MB_LIMIT)
            )
            importedCount++
            knownBackupKeys.add("maxCacheGb")
        }
        if (!settingsObj.has("reverseProxyEnabled")) {
            val hasReverseFields = updated.serverBasePath.isNotBlank() ||
                updated.reverseProxyBasicUsername.isNotBlank() ||
                updated.reverseProxyHeaderName.isNotBlank()
            if (hasReverseFields) {
                updated = updated.copy(reverseProxyEnabled = true)
            }
        }

        // If the target server changed and the backup didn't include an access token, clear stale session token.
        val endpointChanged = existingConfig.serverUrl.isNotBlank() &&
            updated.serverUrl.isNotBlank() &&
            !existingConfig.serverUrl.equals(updated.serverUrl, ignoreCase = true)
        if (endpointChanged && !settingsObj.has("accessToken")) {
            updated = updated.copy(
                accessToken = "",
                userId = "",
                lastSyncCursor = "",
                lastSyncEpochMs = 0L
            )
        }

        val unknownKeys = ArrayList<String>()
        val iter = settingsObj.keys()
        while (iter.hasNext()) {
            val key = iter.next()
            if (key !in knownBackupKeys) {
                unknownKeys.add(key)
            }
        }

        return SettingsImportResult(
            config = updated,
            importedFieldCount = importedCount,
            includedCredentials = importedAnyCredential || root.optBoolean(KEY_INCLUDES_CREDENTIALS, false),
            ignoredUnknownKeys = unknownKeys
        )
    }
}
