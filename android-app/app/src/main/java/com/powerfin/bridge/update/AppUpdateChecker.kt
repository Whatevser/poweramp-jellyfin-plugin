package com.powerfin.bridge.update

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class AndroidReleaseInfo(
    val tagName: String,
    val title: String,
    val versionName: String,
    val htmlUrl: String,
    val releaseNotes: String,
    val publishedAt: String,
    val apkDownloadUrl: String?,
    val apkAssetName: String?,
    val apkSizeBytes: Long
)

sealed class UpdateCheckResult {
    data class UpToDate(
        val currentVersion: String,
        val latestRelease: AndroidReleaseInfo?
    ) : UpdateCheckResult()

    data class UpdateAvailable(
        val currentVersion: String,
        val release: AndroidReleaseInfo
    ) : UpdateCheckResult()

    data class Error(val message: String) : UpdateCheckResult()
}

/**
 * Queries GitHub Releases for Powerfin Android (`app-v*` / `Powerfin Android*`) builds,
 * strictly ignoring Jellyfin plugin-only (`plugin-v*`) releases and selecting the APK
 * matching the current device ABI (`arm64-v8a` / `armeabi-v7a`).
 */
object AppUpdateChecker {
    const val GITHUB_RELEASES_API_URL =
        "https://api.github.com/repos/${ObtainiumLinkBuilder.REPO_OWNER}/${ObtainiumLinkBuilder.REPO_NAME}/releases?per_page=20"

    private val SEMVER_REGEX = Regex("""(\d+)\.(\d+)\.(\d+)""")

    fun checkForUpdate(
        client: OkHttpClient,
        currentVersion: String,
        supportedAbis: List<String>,
        apiUrl: String = GITHUB_RELEASES_API_URL
    ): UpdateCheckResult {
        val normalizedCurrent = extractSemVer(currentVersion) ?: currentVersion.substringBefore('-').trim()
        val request = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "Powerfin-Android/$normalizedCurrent")
            .get()
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val hint = when (resp.code) {
                        403, 429 -> "GitHub API rate limit reached (HTTP ${resp.code}). Try again later."
                        407 -> "Forward proxy rejected credentials (HTTP 407)."
                        else -> "GitHub update check failed (HTTP ${resp.code})."
                    }
                    return UpdateCheckResult.Error(hint)
                }

                val body = resp.body?.string().orEmpty()
                val latest = parseLatestAndroidRelease(body, supportedAbis)
                    ?: return UpdateCheckResult.UpToDate(normalizedCurrent, null)

                if (compareSemVer(latest.versionName, normalizedCurrent) > 0) {
                    UpdateCheckResult.UpdateAvailable(normalizedCurrent, latest)
                } else {
                    UpdateCheckResult.UpToDate(normalizedCurrent, latest)
                }
            }
        } catch (e: IOException) {
            UpdateCheckResult.Error("Update check failed: ${e.message ?: "network error"}")
        } catch (e: Exception) {
            UpdateCheckResult.Error("Failed to parse update metadata: ${e.message ?: "unexpected error"}")
        }
    }

    /**
     * Parses a GitHub `/releases` JSON array and returns the highest-versioned non-draft,
     * non-prerelease Android APK release. Plugin-only and mixed legacy plugin releases are ignored.
     */
    fun parseLatestAndroidRelease(
        releasesJson: String,
        supportedAbis: List<String>
    ): AndroidReleaseInfo? {
        val array = JSONArray(releasesJson)
        val candidates = ArrayList<AndroidReleaseInfo>()

        for (i in 0 until array.length()) {
            val rel = array.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft", false) || rel.optBoolean("prerelease", false)) {
                continue
            }

            val tagName = rel.optString("tag_name", "").trim()
            val title = rel.optString("name", "").trim()
            if (!isAndroidRelease(tagName, title)) {
                continue
            }

            val assets = rel.optJSONArray("assets") ?: continue
            val apkAsset = selectBestApkAsset(assets, supportedAbis) ?: continue

            val versionName = extractSemVer(tagName) ?: extractSemVer(title) ?: continue
            val htmlUrl = rel.optString("html_url", ObtainiumLinkBuilder.GITHUB_RELEASES_URL)
            val body = rel.optString("body", "").trim()
            val publishedAt = rel.optString("published_at", "").trim()

            candidates.add(
                AndroidReleaseInfo(
                    tagName = tagName,
                    title = title.ifBlank { "Powerfin Android v$versionName" },
                    versionName = versionName,
                    htmlUrl = htmlUrl,
                    releaseNotes = body,
                    publishedAt = publishedAt,
                    apkDownloadUrl = apkAsset.optString("browser_download_url", "").ifBlank { null },
                    apkAssetName = apkAsset.optString("name", "").ifBlank { null },
                    apkSizeBytes = apkAsset.optLong("size", 0L)
                )
            )
        }

        return candidates.maxWithOrNull { a, b -> compareSemVer(a.versionName, b.versionName) }
    }

    internal fun isAndroidRelease(tagName: String, title: String): Boolean {
        if (tagName.startsWith("plugin-", ignoreCase = true) ||
            title.startsWith("Powerfin Jellyfin Plugin", ignoreCase = true)
        ) {
            return false
        }
        return tagName.startsWith("app-v", ignoreCase = true) ||
            title.startsWith("Powerfin Android", ignoreCase = true)
    }

    private fun selectBestApkAsset(assets: JSONArray, supportedAbis: List<String>): JSONObject? {
        val apkAssets = ArrayList<JSONObject>()
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "")
            if (name.endsWith(".apk", ignoreCase = true)) {
                apkAssets.add(asset)
            }
        }
        if (apkAssets.isEmpty()) return null

        for (abi in supportedAbis) {
            val cleanAbi = abi.trim().lowercase()
            if (cleanAbi.isEmpty()) continue
            val match = apkAssets.firstOrNull {
                it.optString("name", "").lowercase().contains(cleanAbi)
            }
            if (match != null) return match
        }
        return apkAssets.first()
    }

    fun extractSemVer(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val match = SEMVER_REGEX.find(raw) ?: return null
        return match.groupValues[0]
    }

    /**
     * Compares two semantic version strings (`major.minor.patch`, ignoring prefixes like `app-v`
     * and suffixes like `-debug`). Returns >0 if [a] > [b], <0 if [a] < [b], or 0 if equal.
     */
    fun compareSemVer(a: String, b: String): Int {
        val partsA = parseSemVerParts(a)
        val partsB = parseSemVerParts(b)
        for (idx in 0..2) {
            val cmp = partsA[idx].compareTo(partsB[idx])
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun parseSemVerParts(raw: String): IntArray {
        val match = SEMVER_REGEX.find(raw)
        if (match != null) {
            return intArrayOf(
                match.groupValues[1].toIntOrNull() ?: 0,
                match.groupValues[2].toIntOrNull() ?: 0,
                match.groupValues[3].toIntOrNull() ?: 0
            )
        }
        val cleaned = raw.trim().removePrefix("app-v").removePrefix("v").substringBefore('-')
        val split = cleaned.split('.')
        return intArrayOf(
            split.getOrNull(0)?.toIntOrNull() ?: 0,
            split.getOrNull(1)?.toIntOrNull() ?: 0,
            split.getOrNull(2)?.toIntOrNull() ?: 0
        )
    }
}
