package com.powerfin.bridge.update

import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class AppUpdateAndObtainiumTest {

    @Test
    fun obtainiumDeepLinkMatchesContractAndPreservesSpacesForDartDecodeComponent() {
        val uri = ObtainiumLinkBuilder.buildDeepLinkUri()
        assertTrue("Expected obtainium://app/ prefix", uri.startsWith("obtainium://app/"))

        val encodedPath = uri.removePrefix("obtainium://app/")
        assertFalse("RFC 3986 path encoding must not use '+' for spaces", encodedPath.contains('+'))
        assertTrue("Space in regex must be %20-encoded", encodedPath.contains("%20"))

        // Simulate Dart's Uri.decodeComponent (decodes %XX bytes only; leaves '+' untouched)
        val decodedJson = decodePercentEncodedUtf8(encodedPath)
        val appJson = JSONObject(decodedJson)

        assertEquals("com.powerfin.bridge", appJson.getString("id"))
        assertEquals("https://github.com/Whatevser/poweramp-jellyfin-plugin", appJson.getString("url"))
        assertEquals("Whatevser", appJson.getString("author"))
        assertEquals("Powerfin", appJson.getString("name"))
        assertEquals("GitHub", appJson.getString("overrideSource"))
        assertEquals(-1, appJson.getInt("preferredApkIndex"))

        // Critical: Obtainium's App.fromJson calls jsonDecode(json['additionalSettings'])
        val rawAdditional = appJson.get("additionalSettings")
        assertTrue("additionalSettings must be a JSON-encoded String", rawAdditional is String)

        val settings = JSONObject(rawAdditional as String)
        assertFalse(settings.getBoolean("includePrereleases"))
        assertTrue(settings.getBoolean("fallbackToOlderReleases"))
        assertEquals("^Powerfin Android", settings.getString("filterReleaseTitlesByRegEx"))
        assertFalse(settings.getBoolean("invertReleaseTitlesFilter"))
        assertTrue(settings.getBoolean("autoApkFilterByArch"))
        assertEquals("""powerfin-android-.*\.apk$""", settings.getString("apkFilterRegEx"))
        assertEquals("""[0-9]+\.[0-9]+\.[0-9]+""", settings.getString("versionExtractionRegEx"))
        assertEquals("\$0", settings.getString("matchGroupToUse"))

        // Verify the regexes actually match Android releases and reject plugin releases
        val titleRegex = Regex(settings.getString("filterReleaseTitlesByRegEx"))
        assertTrue(titleRegex.containsMatchIn("Powerfin Android v1.2.0"))
        assertFalse(titleRegex.containsMatchIn("Powerfin Jellyfin Plugin v1.2.0.0"))
        assertFalse(titleRegex.containsMatchIn("Powerfin (v1.1.6) — Plugin v1.1.6.0"))

        val versionRegex = Regex(settings.getString("versionExtractionRegEx"))
        assertEquals("1.2.0", versionRegex.find("app-v1.2.0")?.value)
        assertEquals("1.2.142", versionRegex.find("app-v1.2.142")?.value)

        val apkRegex = Regex(settings.getString("apkFilterRegEx"))
        assertTrue(apkRegex.containsMatchIn("powerfin-android-arm64-v8a.apk"))
        assertTrue(apkRegex.containsMatchIn("powerfin-android-armeabi-v7a.apk"))
        assertFalse(apkRegex.containsMatchIn("Jellyfin.Plugin.Powerfin_1.2.0.0.zip"))
    }

    @Test
    fun parseLatestAndroidReleaseIgnoresPluginDraftPrereleaseAndLegacyMixedReleases() {
        val releasesJson = """
            [
              {
                "tag_name": "plugin-v1.9.0.0",
                "name": "Powerfin Jellyfin Plugin v1.9.0.0",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/Whatevser/poweramp-jellyfin-plugin/releases/tag/plugin-v1.9.0.0",
                "body": "Server plugin only",
                "published_at": "2026-12-21T00:00:00Z",
                "assets": [
                  {
                    "name": "Jellyfin.Plugin.Powerfin_1.9.0.0.zip",
                    "size": 120000,
                    "browser_download_url": "https://example.invalid/plugin.zip"
                  }
                ]
              },
              {
                "tag_name": "app-v9.0.0",
                "name": "Powerfin Android v9.0.0",
                "draft": false,
                "prerelease": true,
                "html_url": "https://example.invalid/pre",
                "assets": [
                  {
                    "name": "powerfin-android-arm64-v8a.apk",
                    "size": 2500000,
                    "browser_download_url": "https://example.invalid/pre.apk"
                  }
                ]
              },
              {
                "tag_name": "v1.1.6",
                "name": "Powerfin (v1.1.6) — Plugin v1.1.6.0",
                "draft": false,
                "prerelease": false,
                "html_url": "https://example.invalid/v1.1.6",
                "assets": [
                  {
                    "name": "powerfin-android-arm64-v8a.apk",
                    "size": 2400000,
                    "browser_download_url": "https://example.invalid/v1.1.5-carried.apk"
                  }
                ]
              },
              {
                "tag_name": "app-v1.2.1",
                "name": "Powerfin Android v1.2.1",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/Whatevser/poweramp-jellyfin-plugin/releases/tag/app-v1.2.1",
                "body": "- Added App Management\n- Fixed Obtainium filtering",
                "published_at": "2026-12-20T22:00:00Z",
                "assets": [
                  {
                    "name": "powerfin-android-armeabi-v7a.apk",
                    "size": 2300000,
                    "browser_download_url": "https://example.invalid/armv7.apk"
                  },
                  {
                    "name": "powerfin-android-arm64-v8a.apk",
                    "size": 2450000,
                    "browser_download_url": "https://example.invalid/arm64.apk"
                  }
                ]
              },
              {
                "tag_name": "app-v1.2.0",
                "name": "Powerfin Android v1.2.0",
                "draft": false,
                "prerelease": false,
                "html_url": "https://example.invalid/v1.2.0",
                "assets": [
                  {
                    "name": "powerfin-android-arm64-v8a.apk",
                    "size": 2400000,
                    "browser_download_url": "https://example.invalid/v1.2.0-arm64.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        val arm64 = AppUpdateChecker.parseLatestAndroidRelease(releasesJson, listOf("arm64-v8a", "armeabi-v7a"))
        assertNotNull(arm64)
        assertEquals("app-v1.2.1", arm64!!.tagName)
        assertEquals("1.2.1", arm64.versionName)
        assertEquals("powerfin-android-arm64-v8a.apk", arm64.apkAssetName)
        assertEquals("https://example.invalid/arm64.apk", arm64.apkDownloadUrl)
        assertEquals(2450000L, arm64.apkSizeBytes)

        val armv7 = AppUpdateChecker.parseLatestAndroidRelease(releasesJson, listOf("armeabi-v7a"))
        assertNotNull(armv7)
        assertEquals("powerfin-android-armeabi-v7a.apk", armv7!!.apkAssetName)
        assertEquals("https://example.invalid/armv7.apk", armv7.apkDownloadUrl)
    }

    @Test
    fun parseLatestAndroidReleaseReturnsNullWhenOnlyPluginReleasesExist() {
        val pluginOnlyJson = """
            [
              {
                "tag_name": "plugin-v1.2.0.0",
                "name": "Powerfin Jellyfin Plugin v1.2.0.0",
                "draft": false,
                "prerelease": false,
                "assets": [
                  { "name": "Jellyfin.Plugin.Powerfin_1.2.0.0.zip", "size": 100000, "browser_download_url": "https://example.invalid/p.zip" }
                ]
              }
            ]
        """.trimIndent()

        assertNull(AppUpdateChecker.parseLatestAndroidRelease(pluginOnlyJson, listOf("arm64-v8a")))
    }

    @Test
    fun compareSemVerHandlesPrefixesSuffixesAndMultiDigitSegments() {
        assertTrue(AppUpdateChecker.compareSemVer("1.2.0", "1.1.5") > 0)
        assertTrue(AppUpdateChecker.compareSemVer("1.10.0", "1.2.9") > 0)
        assertTrue(AppUpdateChecker.compareSemVer("app-v1.2.1", "1.2.0") > 0)
        assertEquals(0, AppUpdateChecker.compareSemVer("1.2.0", "1.2.0-debug"))
        assertEquals(0, AppUpdateChecker.compareSemVer("app-v1.2.0", "1.2.0"))
        assertTrue(AppUpdateChecker.compareSemVer("1.1.5", "1.2.0") < 0)
    }

    @Test
    fun checkForUpdateOverHttpDetectsUpdateAndUpToDate() {
        val payload = """
            [
              {
                "tag_name": "app-v1.2.5",
                "name": "Powerfin Android v1.2.5",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/Whatevser/poweramp-jellyfin-plugin/releases/tag/app-v1.2.5",
                "body": "Bug fixes",
                "published_at": "2026-12-20T23:00:00Z",
                "assets": [
                  {
                    "name": "powerfin-android-arm64-v8a.apk",
                    "size": 2500000,
                    "browser_download_url": "https://example.invalid/powerfin-android-arm64-v8a.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            val served = thread(start = true) {
                repeat(2) {
                    server.accept().use { sock ->
                        val reader = sock.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val bytes = payload.toByteArray(Charsets.UTF_8)
                        val headers = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        sock.getOutputStream().write(headers.toByteArray(Charsets.US_ASCII))
                        sock.getOutputStream().write(bytes)
                        sock.getOutputStream().flush()
                    }
                }
            }

            val url = "http://127.0.0.1:${server.localPort}/releases"
            val client = OkHttpClient()

            val avail = AppUpdateChecker.checkForUpdate(client, "1.2.0", listOf("arm64-v8a"), apiUrl = url)
            assertTrue("Expected UpdateAvailable, got $avail", avail is UpdateCheckResult.UpdateAvailable)
            assertEquals("1.2.5", (avail as UpdateCheckResult.UpdateAvailable).release.versionName)

            val current = AppUpdateChecker.checkForUpdate(client, "1.2.5", listOf("arm64-v8a"), apiUrl = url)
            assertTrue("Expected UpToDate, got $current", current is UpdateCheckResult.UpToDate)

            served.join(3000)
        }
    }

    private fun decodePercentEncodedUtf8(encoded: String): String {
        val out = ByteArrayOutputStream(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val ch = encoded[i]
            if (ch == '%' && i + 2 < encoded.length) {
                val hex = encoded.substring(i + 1, i + 3)
                out.write(hex.toInt(16))
                i += 3
            } else {
                out.write(ch.code)
                i += 1
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
