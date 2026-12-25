package com.powerfin.bridge.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

class SettingsSchemaTest {

    /**
     * AUTOMATED GUARD FOR HUMANS & AI AGENTS:
     * Every stored property on [AppConfig] MUST be registered in [SettingsSchema.entries].
     * If this test fails, add the new property to SettingsSchema.kt with an explicit BackupPolicy!
     */
    @Test
    fun everyAppConfigFieldIsRegisteredInSettingsSchema() {
        val configFields = AppConfig::class.java.declaredFields
            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic || it.name.startsWith("$") }
            .map { it.name }
            .toSet()

        val schemaProperties = SettingsSchema.entries.map { it.propertyName }.toSet()

        val missingFromSchema = configFields - schemaProperties
        val staleInSchema = schemaProperties - configFields

        assertTrue(
            "AppConfig fields missing from SettingsSchema.entries: $missingFromSchema. " +
                "Register them in SettingsSchema.kt so SQLite persistence and JSON export/import stay in sync!",
            missingFromSchema.isEmpty()
        )
        assertTrue(
            "Stale entries in SettingsSchema.entries that no longer exist on AppConfig: $staleInSchema",
            staleInSchema.isEmpty()
        )
    }

    @Test
    fun schemaKeysAreUnique() {
        val propertyNames = SettingsSchema.entries.map { it.propertyName }
        val dbKeys = SettingsSchema.entries.map { it.dbKey }
        val backupKeys = SettingsSchema.entries.map { it.backupKey }

        assertEquals("Duplicate propertyName in SettingsSchema", propertyNames.size, propertyNames.toSet().size)
        assertEquals("Duplicate dbKey in SettingsSchema", dbKeys.size, dbKeys.toSet().size)
        assertEquals("Duplicate backupKey in SettingsSchema", backupKeys.size, backupKeys.toSet().size)
    }

    @Test
    fun exportAndImportRoundTripsAllSettingsIncludingCredentials() {
        val sample = AppConfig(
            serverScheme = HttpScheme.HTTP,
            serverHost = "music.internal.lan",
            serverPort = "8920",
            serverBasePath = "/jellyfin",
            serverName = "Green-G4",
            userId = "user-123",
            username = "Roman",
            serverPassword = "secret-jf-password",
            accessToken = "tok-abc-999",
            deviceId = "powerfin-device-original",
            serverMode = ServerMode.POWERFIN_PLUGIN,
            pluginVersion = "1.0.4.0",
            cachePolicy = CachePolicy.LAST_N_TRACKS,
            maxCacheMb = 16_000,
            maxCachedTracks = 250,
            preferredCodec = "opus",
            preferredBitrateKbps = 256,
            precacheNextCount = 4,
            autoCacheAlbumArt = false,
            forwardProxyEnabled = true,
            forwardProxyScheme = HttpScheme.HTTPS,
            forwardProxyHost = "proxy.example.com",
            forwardProxyPort = 8443,
            forwardProxyUsername = "proxyuser",
            forwardProxyPassword = "proxypass-secret",
            reverseProxyEnabled = true,
            reverseProxyBasicUsername = "rpuser",
            reverseProxyBasicPassword = "rppass-secret",
            reverseProxyHeaderName = "CF-Access-Client-Id",
            reverseProxyHeaderValue = "cf-secret-token",
            useProxyForUpdates = true,
            cleanTrackDisplayNames = true,
            lastSyncCursor = "2026-12-18T00:00:00Z",
            lastSyncEpochMs = 1766016000000L
        )

        val json = SettingsBackupCodec.exportToJson(sample, includeCredentials = true)

        // Runtime-only fields must NOT be exported
        assertFalse("deviceId should not be exported", json.contains("powerfin-device-original"))
        assertFalse("lastSyncCursor should not be exported", json.contains("2026-12-18T00:00:00Z"))

        val target = AppConfig(deviceId = "powerfin-device-new")
        val imported = SettingsBackupCodec.importFromJson(json, target)

        assertTrue(imported.includedCredentials)
        assertEquals("powerfin-device-new", imported.config.deviceId)

        // Verify EVERY exportable setting matches identically
        for (spec in SettingsSchema.entries) {
            if (spec.backupPolicy != BackupPolicy.EXCLUDE_RUNTIME) {
                assertEquals(
                    "Round-trip mismatch for ${spec.propertyName}",
                    spec.read(sample),
                    spec.read(imported.config)
                )
            }
        }
    }

    @Test
    fun exportWithoutCredentialsExcludesAllSecrets() {
        val sample = AppConfig(
            serverScheme = HttpScheme.HTTPS,
            serverHost = "music.example.com",
            serverPort = "443",
            serverBasePath = "/jf",
            userId = "secret-user-id",
            username = "Roman",
            serverPassword = "super-secret-password",
            accessToken = "super-secret-token",
            cachePolicy = CachePolicy.MAX_SIZE_MB,
            maxCacheMb = 12_000,
            forwardProxyEnabled = true,
            forwardProxyScheme = HttpScheme.HTTPS,
            forwardProxyHost = "proxy.example.com",
            forwardProxyPort = 8443,
            forwardProxyUsername = "proxyuser",
            forwardProxyPassword = "super-secret-proxy-pass",
            reverseProxyEnabled = true,
            reverseProxyBasicUsername = "rpuser",
            reverseProxyBasicPassword = "super-secret-rp-pass",
            reverseProxyHeaderName = "X-Auth",
            reverseProxyHeaderValue = "super-secret-header-val"
        )

        val json = SettingsBackupCodec.exportToJson(sample, includeCredentials = false)

        assertFalse(json.contains("super-secret-password"))
        assertFalse(json.contains("super-secret-token"))
        assertFalse(json.contains("super-secret-proxy-pass"))
        assertFalse(json.contains("super-secret-rp-pass"))
        assertFalse(json.contains("super-secret-header-val"))
        assertFalse(json.contains("secret-user-id"))

        val imported = SettingsBackupCodec.importFromJson(json, AppConfig())
        assertFalse(imported.includedCredentials)
        assertEquals("music.example.com", imported.config.serverHost)
        assertEquals("443", imported.config.serverPort)
        assertEquals("/jf", imported.config.serverBasePath)
        assertTrue(imported.config.reverseProxyEnabled)
        assertEquals(CachePolicy.MAX_SIZE_MB, imported.config.cachePolicy)
        assertEquals(12_000, imported.config.maxCacheMb)
        assertEquals(HttpScheme.HTTPS, imported.config.forwardProxyScheme)
        assertEquals("", imported.config.serverPassword)
        assertEquals("", imported.config.accessToken)
    }

    @Test
    fun serverUrlHelperBuildsAndParsesPortsAndReverseProxyPaths() {
        // Blank port defaults to 8096 unless otherwise specified
        assertEquals(
            "http://192.168.1.50:8096",
            ServerUrlHelper.buildUrl(HttpScheme.HTTP, "192.168.1.50", "", "")
        )
        assertEquals(
            "http://192.168.1.50:8096",
            ServerUrlHelper.buildUrl(HttpScheme.HTTP, "192.168.1.50", "8096", "")
        )
        assertEquals(
            "https://music.example.com/jellyfin",
            ServerUrlHelper.buildUrl(HttpScheme.HTTPS, "music.example.com", "443", "jellyfin")
        )
        assertEquals(
            "http://music.example.com/jellyfin",
            ServerUrlHelper.buildUrl(HttpScheme.HTTP, "music.example.com", "80", "/jellyfin/")
        )

        val parsedReverseProxy = ServerUrlHelper.parseInput("https://music.example.com/jellyfin")
        assertEquals(HttpScheme.HTTPS, parsedReverseProxy.scheme)
        assertEquals("music.example.com", parsedReverseProxy.host)
        assertEquals("443", parsedReverseProxy.port)
        assertEquals("/jellyfin", parsedReverseProxy.basePath)

        val parsedLocal = ServerUrlHelper.parseInput("http://localhost:8096")
        assertEquals(HttpScheme.HTTP, parsedLocal.scheme)
        assertEquals("localhost", parsedLocal.host)
        assertEquals("8096", parsedLocal.port)
        assertEquals("", parsedLocal.basePath)

        val parsedBareHost = ServerUrlHelper.parseInput("192.168.1.50")
        assertEquals("192.168.1.50", parsedBareHost.host)
        assertEquals("8096", parsedBareHost.port)

        // Reverse proxy basePath is only applied to AppConfig.serverUrl when reverseProxyEnabled is true
        val disabledRp = AppConfig(
            serverScheme = HttpScheme.HTTPS,
            serverHost = "music.example.com",
            serverPort = "443",
            serverBasePath = "/jellyfin",
            reverseProxyEnabled = false
        )
        assertEquals("https://music.example.com", disabledRp.serverUrl)
        assertEquals("https://music.example.com/jellyfin", disabledRp.copy(reverseProxyEnabled = true).serverUrl)
    }

    @Test
    fun legacyBackupWithRemovedKeysImportsCleanly() {
        val legacyJson = """
            {
              "app": "Powerfin",
              "schemaVersion": 1,
              "includesCredentials": false,
              "settings": {
                "serverHost": "music.example.com",
                "markCachedInPoweramp": "true",
                "playbackStrategy": "burst",
                "precacheNextCount": "0"
              }
            }
        """.trimIndent()

        val result = SettingsBackupCodec.importFromJson(legacyJson, AppConfig())
        assertEquals("music.example.com", result.config.serverHost)
        assertEquals(0, result.config.precacheNextCount)
        assertTrue(result.ignoredUnknownKeys.contains("markCachedInPoweramp"))
        assertTrue(result.ignoredUnknownKeys.contains("playbackStrategy"))
    }
}
