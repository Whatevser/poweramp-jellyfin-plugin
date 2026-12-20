package com.powerfin.bridge.update

import org.json.JSONObject

/**
 * Builds verified Obtainium deep links (`obtainium://app/<percent-encoded JSON>`)
 * that open Obtainium's Import App confirmation dialog pre-configured to track
 * ONLY Powerfin Android (`app-v*` / `Powerfin Android v*`) releases and auto-select
 * the device's matching ARM ABI APK.
 *
 * Schema matches `ImranR98/Obtainium`:
 * - `lib/pages/home.dart` (`initDeepLinks` -> `interpretLink` -> `action == 'app'`)
 * - `lib/models/app.dart` (`App.fromJson` — `additionalSettings` MUST be a JSON-encoded string)
 * - `lib/app_sources/github.dart` + `lib/providers/source_provider.dart`
 */
object ObtainiumLinkBuilder {
    const val REPO_OWNER = "Whatevser"
    const val REPO_NAME = "poweramp-jellyfin-plugin"
    const val GITHUB_REPO_URL = "https://github.com/$REPO_OWNER/$REPO_NAME"
    const val GITHUB_RELEASES_URL = "$GITHUB_REPO_URL/releases"
    const val OBTAINIUM_RELEASES_URL = "https://github.com/ImranR98/Obtainium/releases/latest"

    const val RELEASE_PACKAGE_ID = "com.powerfin.bridge"
    const val APP_NAME = "Powerfin"

    const val ANDROID_RELEASE_TITLE_REGEX = "^Powerfin Android"
    const val APK_FILTER_REGEX = """powerfin-android-.*\.apk$"""
    const val VERSION_EXTRACTION_REGEX = """[0-9]+\.[0-9]+\.[0-9]+"""
    const val MATCH_GROUP_TO_USE = "\$0"

    fun buildAdditionalSettingsJson(): JSONObject = JSONObject().apply {
        put("includePrereleases", false)
        put("fallbackToOlderReleases", true)
        put("filterReleaseTitlesByRegEx", ANDROID_RELEASE_TITLE_REGEX)
        put("invertReleaseTitlesFilter", false)
        put("autoApkFilterByArch", true)
        put("apkFilterRegEx", APK_FILTER_REGEX)
        put("invertAPKFilter", false)
        put("versionExtractionRegEx", VERSION_EXTRACTION_REGEX)
        put("matchGroupToUse", MATCH_GROUP_TO_USE)
    }

    fun buildAppImportJson(appId: String = RELEASE_PACKAGE_ID): JSONObject = JSONObject().apply {
        put("id", appId)
        put("url", GITHUB_REPO_URL)
        put("author", REPO_OWNER)
        put("name", APP_NAME)
        put("overrideSource", "GitHub")
        put("preferredApkIndex", -1)
        // Obtainium's App.fromJson calls jsonDecode(json['additionalSettings']) — MUST be a JSON string.
        put("additionalSettings", buildAdditionalSettingsJson().toString())
    }

    /**
     * Builds the RFC 3986 percent-encoded `obtainium://app/<json>` deep link.
     * Note: spaces MUST be encoded as `%20` (not `+`), because Dart's `Uri.decodeComponent`
     * leaves `+` literal, which would break the `^Powerfin Android` title filter regex.
     */
    fun buildDeepLinkUri(appId: String = RELEASE_PACKAGE_ID): String {
        val encodedPayload = percentEncodeRfc3986(buildAppImportJson(appId).toString())
        return "obtainium://app/$encodedPayload"
    }

    internal fun percentEncodeRfc3986(input: String): String {
        val bytes = input.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val isUnreserved = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            if (isUnreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_CHARS[c ushr 4])
                sb.append(HEX_CHARS[c and 0x0F])
            }
        }
        return sb.toString()
    }

    private const val HEX_CHARS = "0123456789ABCDEF"
}
