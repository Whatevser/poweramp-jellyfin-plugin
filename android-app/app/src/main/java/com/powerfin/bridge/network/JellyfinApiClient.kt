package com.powerfin.bridge.network

import android.os.Build
import android.util.Base64
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.HttpScheme
import com.powerfin.bridge.data.JellyfinLibrary
import com.powerfin.bridge.data.JellyfinScanProgress
import com.powerfin.bridge.data.PluginDiagnostic
import com.powerfin.bridge.data.PluginHealthState
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.data.TrackEntity
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class AuthResult(
    val userId: String,
    val accessToken: String,
    val serverName: String,
    val serverMode: ServerMode,
    val pluginVersion: String,
    val pluginDiagnostic: PluginDiagnostic
)

data class SyncOutcome(
    val tracksSynced: Int,
    val deletedCount: Int,
    val newCursor: String,
    val usedPlugin: Boolean,
    val pluginDiagnostic: PluginDiagnostic? = null
)

/**
 * Dual-mode Jellyfin 10.11 / 12.x API client with:
 * - Forward proxy support (both HTTP and HTTPS proxy endpoints + HTTP Basic auth credentials)
 * - Reverse proxy support (standard ports, subpaths, optional Basic auth & custom headers)
 * - Detailed Powerfin plugin health diagnostics
 */
class JellyfinApiClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var cachedProxySignature: String = ""

    @Volatile
    private var cachedProxyClient: OkHttpClient = baseClient

    /**
     * Returns a pooled [OkHttpClient] configured for [config]'s forward proxy settings
     * (direct, HTTP forward proxy, or HTTPS forward proxy with optional HTTP Basic credentials).
     */
    fun httpClientFor(config: AppConfig): OkHttpClient {
        if (!config.forwardProxyEnabled || config.forwardProxyHost.isBlank()) {
            return baseClient
        }

        val proxyHost = config.forwardProxyHost.trim()
        val proxyPort = config.forwardProxyPort.coerceIn(1, 65535)
        val sig = listOf(
            config.forwardProxyScheme.wireValue,
            proxyHost,
            proxyPort.toString(),
            config.forwardProxyUsername,
            config.forwardProxyPassword
        ).joinToString("|")

        if (sig == cachedProxySignature) {
            return cachedProxyClient
        }

        return synchronized(this) {
            if (sig == cachedProxySignature) {
                return@synchronized cachedProxyClient
            }

            val builder = baseClient.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(proxyHost, proxyPort)))

            if (config.forwardProxyScheme == HttpScheme.HTTPS) {
                builder.socketFactory(ProxyTlsSocketFactory(proxyHost))
            }

            if (config.forwardProxyUsername.isNotBlank() || config.forwardProxyPassword.isNotBlank()) {
                val proxyCred = Credentials.basic(config.forwardProxyUsername, config.forwardProxyPassword)
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) {
                        null
                    } else {
                        response.request.newBuilder()
                            .header("Proxy-Authorization", proxyCred)
                            .build()
                    }
                }
            }

            builder.build().also {
                cachedProxySignature = sig
                cachedProxyClient = it
            }
        }
    }

    fun buildJellyfinAuthValue(deviceId: String, accessToken: String? = null): String {
        val safeDevice = Build.MODEL.replace("\"", "").ifBlank { "Android" }
        val base = """MediaBrowser Client="Powerfin", Device="$safeDevice", DeviceId="$deviceId", Version="1.0.0""""
        return if (!accessToken.isNullOrBlank()) """$base, Token="$accessToken"""" else base
    }

    private fun Request.Builder.applyProxyAndAuthHeaders(
        config: AppConfig,
        accessTokenOverride: String? = config.accessToken
    ): Request.Builder {
        val jellyfinAuth = buildJellyfinAuthValue(config.deviceId, accessTokenOverride)
        val hasReverseBasic = config.reverseProxyEnabled &&
            (config.reverseProxyBasicUsername.isNotBlank() || config.reverseProxyBasicPassword.isNotBlank())

        if (hasReverseBasic) {
            // Send reverse-proxy Basic Auth in Authorization and Jellyfin auth in X-Emby-Authorization
            // so both reverse proxy and Jellyfin authenticate cleanly without header collision.
            header("Authorization", Credentials.basic(config.reverseProxyBasicUsername, config.reverseProxyBasicPassword))
            header("X-Emby-Authorization", jellyfinAuth)
        } else {
            header("Authorization", jellyfinAuth)
        }

        if (config.reverseProxyEnabled &&
            config.reverseProxyHeaderName.isNotBlank() &&
            config.reverseProxyHeaderValue.isNotBlank()
        ) {
            runCatching {
                header(config.reverseProxyHeaderName.trim(), config.reverseProxyHeaderValue)
            }
        }
        return this
    }

    @Throws(IOException::class)
    fun authenticate(config: AppConfig, username: String, password: String): AuthResult {
        val baseUrl = normalizeUrl(config.serverUrl)
        if (baseUrl.isBlank()) {
            throw IOException("Server host is empty")
        }

        val bodyJson = JSONObject()
            .put("Username", username)
            .put("Pw", password)
            .toString()

        val request = Request.Builder()
            .url("$baseUrl/Users/AuthenticateByName")
            .applyProxyAndAuthHeaders(config, accessTokenOverride = null)
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        val client = httpClientFor(config)
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                val snippet = resp.body?.string().orEmpty().take(180).trim()
                val hint = when (resp.code) {
                    401 -> "Check username/password (or reverse proxy auth)."
                    407 -> "Forward proxy rejected credentials (HTTP 407)."
                    else -> snippet.ifBlank { "Check URL, port, and proxy settings." }
                }
                throw IOException("Jellyfin login failed (HTTP ${resp.code}): $hint")
            }

            val payload = JSONObject(resp.body?.string().orEmpty())
            val token = payload.getString("AccessToken")
            val userId = payload.getJSONObject("User").getString("Id")

            val authedConfig = config.copy(userId = userId, accessToken = token)
            val serverName = fetchServerName(authedConfig)
            val diagnostic = checkPluginHealth(authedConfig)
            val mode = if (diagnostic.state == PluginHealthState.HEALTHY) {
                ServerMode.POWERFIN_PLUGIN
            } else {
                ServerMode.STANDARD_JELLYFIN
            }
            return AuthResult(
                userId = userId,
                accessToken = token,
                serverName = serverName,
                serverMode = mode,
                pluginVersion = diagnostic.pluginVersion,
                pluginDiagnostic = diagnostic
            )
        }
    }

    /**
     * Probes the Powerfin Jellyfin plugin and returns detailed health & debugging info:
     * - Distinguishes healthy, genuinely not installed, installed-but-broken/pending-restart,
     *   auth/reverse-proxy misconfiguration, and server 5xx errors.
     */
    fun checkPluginHealth(config: AppConfig): PluginDiagnostic {
        val baseUrl = normalizeUrl(config.serverUrl)
        if (baseUrl.isBlank() || config.accessToken.isBlank()) {
            return PluginDiagnostic(
                state = PluginHealthState.UNKNOWN,
                summary = "Sign in to check Powerfin plugin status."
            )
        }

        val client = httpClientFor(config)
        val pingUrl = "$baseUrl/Powerfin/ping"
        val startedMs = System.currentTimeMillis()
        val req = Request.Builder()
            .url(pingUrl)
            .applyProxyAndAuthHeaders(config)
            .get()
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                val elapsedMs = System.currentTimeMillis() - startedMs
                val contentType = resp.header("Content-Type").orEmpty()
                val body = resp.body?.string().orEmpty()
                val snippet = body.replace('\n', ' ').trim().take(240)

                if (resp.isSuccessful) {
                    val json = runCatching { JSONObject(body) }.getOrNull()
                    val pluginName = json?.optStringAny("plugin", "Plugin").orEmpty()
                    if (json == null || !pluginName.equals("Powerfin", ignoreCase = true)) {
                        return PluginDiagnostic(
                            state = PluginHealthState.ERROR,
                            summary = "Plugin endpoint returned unexpected payload (HTTP ${resp.code}).",
                            debugDetails = buildString {
                                appendLine("Endpoint: GET $pingUrl")
                                appendLine("HTTP: ${resp.code} (${elapsedMs}ms), Content-Type: ${contentType.ifBlank { "none" }}")
                                appendLine("Body: ${snippet.ifBlank { "<empty>" }}")
                                append("Hint: A reverse proxy may be intercepting /Powerfin/ping or returning an HTML login/error page.")
                            }
                        )
                    }

                    val version = json.optStringAny("version", "Version", defaultValue = "1.0.0")
                    val capsArr = json.optJSONArrayAny("capabilities", "Capabilities")
                    val caps = buildList {
                        if (capsArr != null) {
                            for (i in 0 until capsArr.length()) {
                                add(capsArr.optString(i))
                            }
                        }
                    }

                    // Also verify /Powerfin/sync responds cleanly so runtime plugin failures are caught immediately.
                    val syncCheck = probePluginSyncEndpoint(client, config, baseUrl)
                    if (syncCheck != null) {
                        return PluginDiagnostic(
                            state = PluginHealthState.ERROR,
                            summary = "Plugin v$version responded to /ping, but /Powerfin/sync failed.",
                            pluginVersion = version,
                            capabilities = caps,
                            debugDetails = syncCheck
                        )
                    }

                    val capsLabel = if (caps.isNotEmpty()) caps.joinToString(", ") else "enabled"
                    return PluginDiagnostic(
                        state = PluginHealthState.HEALTHY,
                        summary = "Powerfin Plugin v$version active ($capsLabel) · ${elapsedMs}ms",
                        pluginVersion = version,
                        capabilities = caps,
                        debugDetails = "GET $pingUrl -> 200 OK (${elapsedMs}ms)"
                    )
                }

                // Non-2xx response from /Powerfin/ping — check /Plugins list to see if plugin is installed but broken/pending restart.
                val serverPlugin = inspectServerPluginsList(client, config, baseUrl)
                if (resp.code == 404) {
                    if (serverPlugin != null) {
                        val statusHint = when (serverPlugin.status.lowercase()) {
                            "restart" -> "Restart your Jellyfin server to activate the installed Powerfin plugin."
                            "malfunctioned", "notsupported" -> "Plugin failed to load in Jellyfin (ABI/version mismatch). Check Jellyfin server logs."
                            "disabled" -> "Plugin is disabled in Jellyfin Dashboard -> Plugins."
                            else -> "Plugin is listed as '${serverPlugin.status}' on the server, yet /Powerfin/ping returned 404. Check reverse proxy path rules or Jellyfin logs."
                        }
                        return PluginDiagnostic(
                            state = PluginHealthState.ERROR,
                            summary = "Plugin detected on server (v${serverPlugin.version}, status: ${serverPlugin.status}) but /Powerfin/ping returned HTTP 404.",
                            pluginVersion = serverPlugin.version,
                            debugDetails = buildString {
                                appendLine("Endpoint: GET $pingUrl -> HTTP 404 (${elapsedMs}ms)")
                                appendLine("Server /Plugins entry: ${serverPlugin.name} v${serverPlugin.version} [Status=${serverPlugin.status}, Id=${serverPlugin.id}]")
                                if (snippet.isNotBlank()) appendLine("Response: $snippet")
                                append("Hint: $statusHint")
                            }
                        )
                    }

                    return PluginDiagnostic(
                        state = PluginHealthState.NOT_INSTALLED,
                        summary = "Powerfin plugin not installed — using Standard Jellyfin API mode.",
                        debugDetails = "GET $pingUrl -> HTTP 404 (${elapsedMs}ms). Not listed in /Plugins."
                    )
                }

                val hint = when (resp.code) {
                    401, 403 -> "Authentication rejected on /Powerfin/ping. If behind a reverse proxy, ensure Authorization / X-Emby-Authorization headers are forwarded."
                    407 -> "Forward proxy authentication failed (HTTP 407). Verify forward proxy username/password."
                    in 500..599 -> "Jellyfin threw a server error inside the Powerfin plugin. Inspect Jellyfin server logs for stack traces."
                    else -> "Unexpected HTTP ${resp.code} from plugin endpoint."
                }
                PluginDiagnostic(
                    state = PluginHealthState.ERROR,
                    summary = "Plugin health check failed (HTTP ${resp.code}).",
                    pluginVersion = serverPlugin?.version.orEmpty(),
                    debugDetails = buildString {
                        appendLine("Endpoint: GET $pingUrl -> HTTP ${resp.code} (${elapsedMs}ms)")
                        if (serverPlugin != null) {
                            appendLine("Server /Plugins entry: ${serverPlugin.name} v${serverPlugin.version} [Status=${serverPlugin.status}]")
                        }
                        appendLine("Content-Type: ${contentType.ifBlank { "none" }}")
                        if (snippet.isNotBlank()) appendLine("Body: $snippet")
                        append("Hint: $hint")
                    }
                )
            }
        } catch (ex: Exception) {
            PluginDiagnostic(
                state = PluginHealthState.ERROR,
                summary = "Plugin check failed: ${ex.javaClass.simpleName}: ${ex.message ?: "network error"}",
                debugDetails = buildString {
                    appendLine("Endpoint: GET $pingUrl")
                    appendLine("Proxy: ${if (config.forwardProxyEnabled) "${config.forwardProxyScheme.wireValue}://${config.forwardProxyHost}:${config.forwardProxyPort}" else "Direct"}")
                    appendLine("Exception: ${ex.javaClass.name}: ${ex.message}")
                    append("Hint: Check server URL, port, TLS certificate, and forward/reverse proxy settings.")
                }
            )
        }
    }

    private data class ServerPluginEntry(
        val id: String,
        val name: String,
        val version: String,
        val status: String
    )

    private fun inspectServerPluginsList(
        client: OkHttpClient,
        config: AppConfig,
        baseUrl: String
    ): ServerPluginEntry? {
        val req = Request.Builder()
            .url("$baseUrl/Plugins")
            .applyProxyAndAuthHeaders(config)
            .get()
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONArray(resp.body?.string().orEmpty())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val id = obj.optString("Id", "")
                    val name = obj.optString("Name", "")
                    if (id.replace("-", "").equals(POWERFIN_PLUGIN_GUID_COMPACT, ignoreCase = true) ||
                        name.contains("Powerfin", ignoreCase = true)
                    ) {
                        return ServerPluginEntry(
                            id = id,
                            name = name,
                            version = obj.optString("Version", "unknown"),
                            status = obj.optString("Status", "Unknown")
                        )
                    }
                }
                null
            }
        }.getOrNull()
    }

    /**
     * Probes GET /Powerfin/sync with a future cursor so the payload is tiny (0 tracks) while still
     * verifying the Jellyfin plugin's auth, user lookup, and library query execute without throwing.
     */
    private fun probePluginSyncEndpoint(
        client: OkHttpClient,
        config: AppConfig,
        baseUrl: String
    ): String? {
        val syncUrl = "$baseUrl/Powerfin/sync?since=2099-01-01T00:00:00Z"
        val req = Request.Builder()
            .url(syncUrl)
            .applyProxyAndAuthHeaders(config)
            .get()
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    val json = runCatching { JSONObject(body) }.getOrNull()
                    if (json != null && json.hasAny("serverCursorUtc", "ServerCursorUtc")) {
                        null
                    } else {
                        "Endpoint: GET $syncUrl\nHTTP ${resp.code} returned invalid JSON: ${body.take(200)}"
                    }
                } else {
                    val body = resp.body?.string().orEmpty().take(240).trim()
                    buildString {
                        appendLine("Endpoint: GET $syncUrl -> HTTP ${resp.code}")
                        if (body.isNotBlank()) appendLine("Body: $body")
                        append("Hint: /Powerfin/ping works, but /Powerfin/sync failed. Check Jellyfin server logs for plugin exceptions.")
                    }
                }
            }
        } catch (ex: Exception) {
            "Endpoint: GET $syncUrl\nException: ${ex.javaClass.simpleName}: ${ex.message}"
        }
    }

    private fun fetchServerName(config: AppConfig): String {
        val baseUrl = normalizeUrl(config.serverUrl)
        val req = Request.Builder()
            .url("$baseUrl/System/Info/Public")
            .applyProxyAndAuthHeaders(config)
            .get()
            .build()

        return try {
            httpClientFor(config).newCall(req).execute().use { resp ->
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
     * Fetches the authenticated user's Jellyfin music libraries (`CollectionType == "music"`).
     */
    @Throws(IOException::class)
    fun fetchMusicLibraries(config: AppConfig): List<JellyfinLibrary> {
        val baseUrl = normalizeUrl(config.serverUrl)
        if (baseUrl.isBlank() || config.userId.isBlank() || config.accessToken.isBlank()) {
            return emptyList()
        }

        val req = Request.Builder()
            .url("$baseUrl/Users/${config.userId}/Views")
            .applyProxyAndAuthHeaders(config)
            .get()
            .build()

        httpClientFor(config).newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Failed to load Jellyfin libraries (HTTP ${resp.code})")
            }
            return parseMusicLibrariesPayload(JSONObject(resp.body?.string().orEmpty()))
        }
    }

    /**
     * Tells Jellyfin to scan the server's music library (or libraries) for new and updated files,
     * falling back to a full library refresh if no music-typed view is returned.
     */
    @Throws(IOException::class)
    fun triggerLibraryRescan(config: AppConfig): List<JellyfinLibrary> {
        val baseUrl = normalizeUrl(config.serverUrl)
        if (baseUrl.isBlank() || config.accessToken.isBlank()) {
            throw IOException("Server is not configured.")
        }

        val targets = runCatching { fetchMusicLibraries(config) }.getOrDefault(emptyList())
        val client = httpClientFor(config)
        val emptyBody = "".toRequestBody(null)

        if (targets.isEmpty()) {
            val req = Request.Builder()
                .url("$baseUrl/Library/Refresh")
                .applyProxyAndAuthHeaders(config)
                .post(emptyBody)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw buildRescanError(resp.code, "Jellyfin library", config.username, resp.body?.string().orEmpty())
                }
            }
            return emptyList()
        }

        for (library in targets) {
            val req = Request.Builder()
                .url(buildItemRefreshUrl(baseUrl, library.id))
                .applyProxyAndAuthHeaders(config)
                .post(emptyBody)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw buildRescanError(resp.code, library.name, config.username, resp.body?.string().orEmpty())
                }
            }
        }
        return targets
    }

    /**
     * Polls Jellyfin's `/Library/VirtualFolders` for live per-library scan progress.
     * Returns `null` if unavailable (e.g., HTTP 403 for non-admin accounts) so callers degrade gracefully.
     */
    fun fetchLibraryRefreshProgress(
        config: AppConfig,
        targetLibraryIds: Set<String>
    ): List<JellyfinScanProgress>? {
        val baseUrl = normalizeUrl(config.serverUrl)
        if (baseUrl.isBlank() || config.accessToken.isBlank()) return null

        val req = Request.Builder()
            .url("$baseUrl/Library/VirtualFolders")
            .applyProxyAndAuthHeaders(config)
            .get()
            .build()

        return runCatching {
            httpClientFor(config).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseVirtualFoldersRefreshProgress(
                    JSONArray(resp.body?.string().orEmpty()),
                    targetLibraryIds
                )
            }
        }.getOrNull()
    }

    private fun buildRescanError(code: Int, libraryLabel: String, username: String, rawBody: String): IOException {
        val snippet = rawBody.replace('\n', ' ').trim().take(160)
        val detail = when (code) {
            401, 403 -> "account '${username.ifBlank { "current user" }}' needs administrator or library-management permission on Jellyfin."
            407 -> "forward proxy rejected credentials (HTTP 407)."
            else -> snippet.ifBlank { "check Jellyfin server logs." }
        }
        return IOException("Jellyfin rescan of '$libraryLabel' failed (HTTP $code): $detail")
    }

    /**
     * Performs either Powerfin Plugin delta sync or paginated Standard Jellyfin 10.11/12.x sync.
     */
    @Throws(IOException::class)
    fun syncLibrary(
        config: AppConfig,
        forceFull: Boolean,
        onBatchReady: (tracks: List<TrackEntity>, replaceAll: Boolean, deletedIds: List<String>) -> Unit
    ): SyncOutcome {
        val baseUrl = normalizeUrl(config.serverUrl)
        val diagnostic = checkPluginHealth(config)

        return if (diagnostic.state == PluginHealthState.HEALTHY) {
            syncViaPowerfinPlugin(config, baseUrl, forceFull, diagnostic, onBatchReady)
        } else {
            syncViaStandardJellyfin(config, baseUrl, diagnostic, onBatchReady)
        }
    }

    private fun syncViaPowerfinPlugin(
        config: AppConfig,
        baseUrl: String,
        forceFull: Boolean,
        diagnostic: PluginDiagnostic,
        onBatchReady: (List<TrackEntity>, Boolean, List<String>) -> Unit
    ): SyncOutcome {
        val cursorParam = if (!forceFull && config.lastSyncCursor.isNotBlank()) {
            "?since=${URLEncoder.encode(config.lastSyncCursor, "UTF-8")}"
        } else {
            ""
        }

        val req = Request.Builder()
            .url("$baseUrl/Powerfin/sync$cursorParam")
            .applyProxyAndAuthHeaders(config)
            .get()
            .build()

        httpClientFor(config).newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val fallbackDiag = PluginDiagnostic(
                    state = PluginHealthState.ERROR,
                    summary = "Plugin /Powerfin/sync returned HTTP ${resp.code}; fell back to Standard API.",
                    pluginVersion = diagnostic.pluginVersion,
                    debugDetails = "GET $baseUrl/Powerfin/sync$cursorParam -> HTTP ${resp.code}: ${resp.body?.string().orEmpty().take(200)}"
                )
                return syncViaStandardJellyfin(config, baseUrl, fallbackDiag, onBatchReady)
            }

            val json = JSONObject(resp.body?.string().orEmpty())
            val parsed = parsePluginSyncPayload(json, forceFull)
            onBatchReady(parsed.tracks, parsed.isFull, parsed.deletedIds)
            return SyncOutcome(parsed.tracks.size, parsed.deletedIds.size, parsed.newCursor, usedPlugin = true, pluginDiagnostic = diagnostic)
        }
    }

    private fun syncViaStandardJellyfin(
        config: AppConfig,
        baseUrl: String,
        diagnostic: PluginDiagnostic,
        onBatchReady: (List<TrackEntity>, Boolean, List<String>) -> Unit
    ): SyncOutcome {
        val allTracks = ArrayList<TrackEntity>()
        var startIndex = 0
        val pageSize = 500
        val client = httpClientFor(config)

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
                .applyProxyAndAuthHeaders(config)
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Jellyfin Items sync failed (HTTP ${resp.code})")
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                val items = root.optJSONArray("Items") ?: JSONArray()
                if (items.length() == 0) {
                    onBatchReady(allTracks, true, emptyList())
                    return SyncOutcome(allTracks.size, 0, "", usedPlugin = false, pluginDiagnostic = diagnostic)
                }

                for (i in 0 until items.length()) {
                    allTracks.add(parseStandardItem(items.getJSONObject(i)))
                }

                if (items.length() < pageSize) {
                    onBatchReady(allTracks, true, emptyList())
                    return SyncOutcome(allTracks.size, 0, "", usedPlugin = false, pluginDiagnostic = diagnostic)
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
            modifiedMs = parseIsoTimestampMs(obj.optString("DateCreated", ""))
        )
    }

    private fun parseIsoTimestampMs(raw: String): Long {
        if (raw.isBlank()) return 1700000000000L
        return runCatching { Instant.parse(raw).toEpochMilli() }.getOrElse { 1700000000000L }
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
            .applyProxyAndAuthHeaders(config)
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
            .applyProxyAndAuthHeaders(config)
            .get()
            .build()

        return try {
            httpClientFor(config).newCall(req).execute().use { resp ->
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
        val client = httpClientFor(config)

        if (config.serverMode == ServerMode.POWERFIN_PLUGIN) {
            val pluginReq = Request.Builder()
                .url("$baseUrl/Powerfin/lyrics/$trackId")
                .applyProxyAndAuthHeaders(config)
                .get()
                .build()
            val sidecar = runCatching {
                client.newCall(pluginReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    JSONObject(resp.body?.string().orEmpty())
                        .optStringAny("content", "Content")
                        .takeIf { it.isNotBlank() }
                }
            }.getOrNull()
            if (sidecar != null) return sidecar
        }

        // Standard Jellyfin lyrics endpoint (supports embedded lyrics + Jellyfin lyric providers)
        val stdReq = Request.Builder()
            .url("$baseUrl/Audio/$trackId/Lyrics")
            .applyProxyAndAuthHeaders(config)
            .get()
            .build()

        return try {
            client.newCall(stdReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val json = JSONObject(resp.body?.string().orEmpty())
                convertJellyfinLyricsJsonToLrc(json)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun scrobblePlayed(config: AppConfig, trackId: String, isFavorite: Boolean? = null) {
        val baseUrl = normalizeUrl(config.serverUrl)
        val client = httpClientFor(config)
        runCatching {
            if (config.serverMode == ServerMode.POWERFIN_PLUGIN) {
                val payload = JSONObject()
                    .put("itemId", trackId)
                    .put("markPlayed", true)
                    .put("playedAtEpochMs", System.currentTimeMillis())
                if (isFavorite != null) payload.put("isFavorite", isFavorite)

                val req = Request.Builder()
                    .url("$baseUrl/Powerfin/scrobble")
                    .applyProxyAndAuthHeaders(config)
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()
                client.newCall(req).execute().close()
            } else {
                val req = Request.Builder()
                    .url("$baseUrl/Users/${config.userId}/PlayedItems/$trackId")
                    .applyProxyAndAuthHeaders(config)
                    .post("".toRequestBody(jsonMediaType))
                    .build()
                client.newCall(req).execute().close()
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
        private const val POWERFIN_PLUGIN_GUID_COMPACT = "d8f62a4b9c314e72b1a85e2c9f01a742"

        internal data class ParsedPluginSync(
            val isFull: Boolean,
            val newCursor: String,
            val tracks: List<TrackEntity>,
            val deletedIds: List<String>
        )

        internal fun parsePluginSyncPayload(json: JSONObject, defaultFullSync: Boolean): ParsedPluginSync {
            val isFull = json.optBooleanAny("fullSync", "FullSync", defaultValue = defaultFullSync)
            val newCursor = json.optStringAny("serverCursorUtc", "ServerCursorUtc")
            val tracksArr = json.optJSONArrayAny("tracks", "Tracks") ?: JSONArray()
            val deletedArr = json.optJSONArrayAny("deletedIds", "DeletedIds") ?: JSONArray()

            val tracks = ArrayList<TrackEntity>(tracksArr.length())
            for (i in 0 until tracksArr.length()) {
                val obj = tracksArr.getJSONObject(i)
                val trackId = obj.optStringAny("id", "Id")
                if (trackId.isBlank()) continue
                val waveB64 = obj.optStringAny("waveformBase64", "WaveformBase64")
                val waveBytes = if (waveB64.isNotBlank()) {
                    runCatching { Base64.decode(waveB64, Base64.DEFAULT) }.getOrNull()
                } else null

                tracks.add(
                    TrackEntity(
                        id = trackId,
                        title = obj.optStringAny("title", "Title", defaultValue = "Unknown Track"),
                        artist = obj.optStringAny("artist", "Artist", defaultValue = "Unknown Artist"),
                        albumArtist = obj.optStringAny("albumArtist", "AlbumArtist", defaultValue = "Unknown Artist"),
                        album = obj.optStringAny("album", "Album", defaultValue = "Unknown Album"),
                        albumId = obj.optStringAny("albumId", "AlbumId", defaultValue = trackId),
                        genre = obj.optStringAny("genre", "Genre"),
                        trackNumber = obj.optIntAny("trackNumber", "TrackNumber", defaultValue = 0),
                        discNumber = obj.optIntAny("discNumber", "DiscNumber", defaultValue = 1),
                        year = obj.optIntAny("year", "Year", defaultValue = 0),
                        durationMs = obj.optLongAny("durationMs", "DurationMs", defaultValue = 0L),
                        bitrate = obj.optIntAny("bitrate", "Bitrate", defaultValue = 0),
                        sizeBytes = obj.optLongAny("sizeBytes", "SizeBytes", defaultValue = 0L),
                        container = obj.optStringAny("container", "Container", defaultValue = "mp3"),
                        mimeType = obj.optStringAny("mimeType", "MimeType", defaultValue = "audio/mpeg"),
                        fileName = obj.optStringAny("fileName", "FileName", defaultValue = "$trackId.mp3"),
                        isFavorite = obj.optBooleanAny("isFavorite", "IsFavorite", defaultValue = false),
                        playCount = obj.optIntAny("playCount", "PlayCount", defaultValue = 0),
                        hasCover = obj.optBooleanAny("hasCover", "HasCover", defaultValue = false),
                        hasLyrics = obj.optBooleanAny("hasLyrics", "HasLyrics", defaultValue = false),
                        waveform = waveBytes,
                        lyrics = null,
                        modifiedMs = obj.optLongAny("modifiedEpochMs", "ModifiedEpochMs", defaultValue = System.currentTimeMillis())
                    )
                )
            }

            val deleted = ArrayList<String>(deletedArr.length())
            for (i in 0 until deletedArr.length()) {
                deleted.add(deletedArr.getString(i))
            }

            return ParsedPluginSync(isFull, newCursor, tracks, deleted)
        }

        fun normalizeJellyfinId(id: String): String =
            id.trim().replace("-", "").lowercase()

        internal fun buildItemRefreshUrl(baseUrl: String, libraryId: String): String {
            val normalizedBase = normalizeUrl(baseUrl)
            val encodedId = URLEncoder.encode(libraryId.trim(), "UTF-8")
            return "$normalizedBase/Items/$encodedId/Refresh" +
                "?Recursive=true" +
                "&ImageRefreshMode=Default" +
                "&MetadataRefreshMode=Default" +
                "&ReplaceAllImages=false" +
                "&ReplaceAllMetadata=false"
        }

        internal fun parseMusicLibrariesPayload(json: JSONObject): List<JellyfinLibrary> {
            val items = json.optJSONArrayAny("Items", "items") ?: return emptyList()
            val out = ArrayList<JellyfinLibrary>()
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val id = obj.optStringAny("Id", "id")
                val name = obj.optStringAny("Name", "name")
                val collectionType = obj.optStringAny("CollectionType", "collectionType")
                if (id.isBlank() || name.isBlank()) continue
                if (collectionType.equals("music", ignoreCase = true)) {
                    out.add(JellyfinLibrary(id = id, name = name, collectionType = collectionType))
                }
            }
            return out
        }

        internal fun parseVirtualFoldersRefreshProgress(
            arr: JSONArray,
            targetLibraryIds: Set<String>
        ): List<JellyfinScanProgress> {
            val normalizedTargets = targetLibraryIds.map { normalizeJellyfinId(it) }.toSet()
            val out = ArrayList<JellyfinScanProgress>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optStringAny("ItemId", "itemId")
                val name = obj.optStringAny("Name", "name")
                val collectionType = obj.optStringAny("CollectionType", "collectionType")
                if (id.isBlank()) continue

                val matchesTarget = if (normalizedTargets.isEmpty()) {
                    collectionType.equals("music", ignoreCase = true)
                } else {
                    normalizeJellyfinId(id) in normalizedTargets
                }
                if (!matchesTarget) continue

                val status = obj.optStringAny("RefreshStatus", "refreshStatus", defaultValue = "Idle")
                val pctKey = when {
                    obj.has("RefreshProgress") && !obj.isNull("RefreshProgress") -> "RefreshProgress"
                    obj.has("refreshProgress") && !obj.isNull("refreshProgress") -> "refreshProgress"
                    else -> null
                }
                val pct = pctKey?.let { key ->
                    val raw = obj.optDouble(key, Double.NaN)
                    if (raw.isNaN()) null else raw.toFloat().coerceIn(0f, 100f)
                }
                out.add(
                    JellyfinScanProgress(
                        libraryId = id,
                        libraryName = name.ifBlank { "Music" },
                        status = status,
                        progressPercent = pct
                    )
                )
            }
            return out
        }

        fun normalizeUrl(url: String): String {
            val trimmed = url.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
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

/**
 * SocketFactory that establishes a TLS connection (with SNI & HTTPS hostname verification) to an
 * HTTPS forward proxy endpoint before OkHttp issues HTTP requests or HTTPS CONNECT tunnels over it.
 */
private class ProxyTlsSocketFactory(
    private val proxyHost: String
) : SocketFactory() {
    private val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory

    override fun createSocket(): Socket = ProxyTlsSocket(sslFactory, proxyHost)

    override fun createSocket(host: String, port: Int): Socket =
        ProxyTlsSocket(sslFactory, proxyHost).apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        ProxyTlsSocket(sslFactory, proxyHost).apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        ProxyTlsSocket(sslFactory, proxyHost).apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        ProxyTlsSocket(sslFactory, proxyHost).apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }
}

private class ProxyTlsSocket(
    private val sslFactory: SSLSocketFactory,
    private val proxyHost: String
) : Socket() {
    private val plainSocket = Socket()

    @Volatile
    private var tlsSocket: SSLSocket? = null

    private fun active(): Socket = tlsSocket ?: plainSocket

    override fun bind(bindpoint: SocketAddress?) {
        plainSocket.bind(bindpoint)
    }

    override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        plainSocket.connect(endpoint, timeout)
        val port = (endpoint as? InetSocketAddress)?.port ?: 443
        val cleanHost = proxyHost.trim().removePrefix("[").removeSuffix("]")
        val ssl = sslFactory.createSocket(plainSocket, cleanHost, port, true) as SSLSocket
        val params = ssl.sslParameters
        if (cleanHost.isNotBlank() && !isIpAddressLiteral(cleanHost)) {
            runCatching { params.serverNames = listOf(SNIHostName(cleanHost)) }
            params.endpointIdentificationAlgorithm = "HTTPS"
        }
        ssl.sslParameters = params
        ssl.startHandshake()
        tlsSocket = ssl
    }

    override fun getInputStream(): InputStream = active().getInputStream()
    override fun getOutputStream(): OutputStream = active().getOutputStream()
    override fun setSoTimeout(timeout: Int) { active().soTimeout = timeout }
    override fun getSoTimeout(): Int = active().soTimeout
    override fun setTcpNoDelay(on: Boolean) { active().tcpNoDelay = on }
    override fun getTcpNoDelay(): Boolean = active().tcpNoDelay
    override fun setKeepAlive(on: Boolean) { active().keepAlive = on }
    override fun getKeepAlive(): Boolean = active().keepAlive
    override fun isClosed(): Boolean = active().isClosed
    override fun isConnected(): Boolean = active().isConnected
    override fun getInetAddress(): InetAddress? = active().inetAddress
    override fun getPort(): Int = active().port
    override fun getLocalAddress(): InetAddress = active().localAddress
    override fun getLocalPort(): Int = active().localPort
    override fun getRemoteSocketAddress(): SocketAddress? = active().remoteSocketAddress
    override fun getLocalSocketAddress(): SocketAddress? = active().localSocketAddress
    override fun shutdownInput() = active().shutdownInput()
    override fun shutdownOutput() = active().shutdownOutput()

    override fun close() {
        val ssl = tlsSocket
        if (ssl != null) {
            ssl.close()
        } else {
            plainSocket.close()
        }
    }

    private fun isIpAddressLiteral(host: String): Boolean {
        if (host.contains(':')) return true // IPv6
        val parts = host.split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }
}

private fun JSONObject.hasAny(vararg keys: String): Boolean =
    keys.any { has(it) && !isNull(it) }

private fun JSONObject.optStringAny(vararg keys: String, defaultValue: String = ""): String {
    for (key in keys) {
        if (has(key) && !isNull(key)) {
            val v = optString(key, "")
            if (v.isNotEmpty()) return v
        }
    }
    return defaultValue
}

private fun JSONObject.optIntAny(vararg keys: String, defaultValue: Int = 0): Int {
    for (key in keys) {
        if (has(key) && !isNull(key)) return optInt(key, defaultValue)
    }
    return defaultValue
}

private fun JSONObject.optLongAny(vararg keys: String, defaultValue: Long = 0L): Long {
    for (key in keys) {
        if (has(key) && !isNull(key)) return optLong(key, defaultValue)
    }
    return defaultValue
}

private fun JSONObject.optBooleanAny(vararg keys: String, defaultValue: Boolean = false): Boolean {
    for (key in keys) {
        if (has(key) && !isNull(key)) return optBoolean(key, defaultValue)
    }
    return defaultValue
}

private fun JSONObject.optJSONArrayAny(vararg keys: String): JSONArray? {
    for (key in keys) {
        if (has(key) && !isNull(key)) return optJSONArray(key)
    }
    return null
}
