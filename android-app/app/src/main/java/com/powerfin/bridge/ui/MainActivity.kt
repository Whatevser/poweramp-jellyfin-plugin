package com.powerfin.bridge.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.powerfin.bridge.BuildConfig
import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.CacheEvictionPreview
import com.powerfin.bridge.data.CachePolicy
import com.powerfin.bridge.data.CachedCodecFormatter
import com.powerfin.bridge.data.CachedTracksSort
import com.powerfin.bridge.data.CatalogSyncDiff
import com.powerfin.bridge.data.CoverCacheStats
import com.powerfin.bridge.data.HttpScheme
import com.powerfin.bridge.data.PluginDiagnostic
import com.powerfin.bridge.data.PluginHealthState
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.RedundantCacheStats
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.data.ServerUrlHelper
import com.powerfin.bridge.data.SettingsBackupCodec
import com.powerfin.bridge.data.TrackEntity
import com.powerfin.bridge.network.JellyfinApiClient
import com.powerfin.bridge.provider.PlaybackTraceStore
import com.powerfin.bridge.provider.PowerampScannerHelper
import com.powerfin.bridge.update.AppUpdateChecker
import com.powerfin.bridge.update.ObtainiumLinkBuilder
import com.powerfin.bridge.update.UpdateCheckResult
import com.powerfin.bridge.workers.CoverArtCacheWorker
import com.powerfin.bridge.workers.FullLibraryCacheWorker
import com.powerfin.bridge.workers.LibrarySyncWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val darkTheme = isSystemInDarkTheme()
            val colorScheme = runCatching {
                if (darkTheme) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            }.getOrElse {
                if (darkTheme) darkColorScheme() else lightColorScheme()
            }
            MaterialTheme(colorScheme = colorScheme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    PowerfinScreen()
                }
            }
        }
    }
}

private data class PendingDestructiveAction(
    val title: String,
    val message: String,
    val confirmLabel: String,
    val onConfirm: () -> Unit,
    val onCancel: () -> Unit = {}
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PowerfinScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { PowerfinDatabase.getInstance(context) }
    val cacheManager = remember { TrackCacheManager(context) }
    val traceStore = remember { PlaybackTraceStore.forContext(context) }
    val api = remember { JellyfinApiClient() }

    var config by remember { mutableStateOf(db.loadConfig()) }
    var stats by remember { mutableStateOf(db.getStats()) }
    var coverStats by remember { mutableStateOf(cacheManager.getCoverCacheStats()) }
    var redundantStats by remember { mutableStateOf(cacheManager.scanRedundantCache()) }

    // Unified Cache Manager overlay
    var showCachedTracksScreen by remember { mutableStateOf(false) }
    var cachedTracksSort by remember { mutableStateOf(CachedTracksSort.MOST_RECENT) }
    var cachedTracksList by remember { mutableStateOf<List<TrackEntity>>(emptyList()) }
    var cleaningRedundant by remember { mutableStateOf(false) }
    var showClearCacheDialog by remember { mutableStateOf(false) }
    var showTagRepairDialog by remember { mutableStateOf(false) }
    var showPlaybackTraceDialog by remember { mutableStateOf(false) }
    var playbackTraceLines by remember { mutableStateOf<List<String>>(emptyList()) }

    // Unconditionally collapsible section spoilers (always toggleable by user)
    var showServerSpoiler by remember { mutableStateOf(!config.isConfigured) }
    var showCacheSettingsSpoiler by remember { mutableStateOf(true) }

    // Observe live WorkManager progress for Audio Library & Album Art caching
    val workManager = remember { WorkManager.getInstance(context) }
    val audioCacheWorkInfos by remember {
        workManager.getWorkInfosForUniqueWorkFlow(FullLibraryCacheWorker.UNIQUE_NAME)
    }.collectAsState(initial = emptyList())
    val coverCacheWorkInfos by remember {
        workManager.getWorkInfosForUniqueWorkFlow(CoverArtCacheWorker.UNIQUE_NAME)
    }.collectAsState(initial = emptyList())

    val activeAudioWork = audioCacheWorkInfos.firstOrNull {
        it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
    }
    val activeCoverWork = coverCacheWorkInfos.firstOrNull {
        it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
    }

    val audioDone = activeAudioWork?.progress?.getInt(FullLibraryCacheWorker.KEY_DONE, 0) ?: 0
    val audioTotal = activeAudioWork?.progress?.getInt(FullLibraryCacheWorker.KEY_TOTAL, 0) ?: 0
    val audioCurrentTitle = activeAudioWork?.progress?.getString(FullLibraryCacheWorker.KEY_CURRENT_TITLE).orEmpty()

    val coverDone = activeCoverWork?.progress?.getInt(CoverArtCacheWorker.KEY_DONE, 0) ?: 0
    val coverTotal = activeCoverWork?.progress?.getInt(CoverArtCacheWorker.KEY_TOTAL, 0) ?: 0

    // Structured Server URL fields
    var serverScheme by remember { mutableStateOf(config.serverScheme) }
    var serverHostInput by remember { mutableStateOf(config.serverHost) }
    var serverPortInput by remember { mutableStateOf(config.serverPort) }
    var serverBasePathInput by remember { mutableStateOf(config.serverBasePath) }
    var usernameInput by remember { mutableStateOf(config.username) }
    var passwordInput by remember { mutableStateOf(config.serverPassword) }

    // Forward Proxy & Reverse Proxy toggles + fields (each hidden until ticked)
    var forwardProxyEnabled by remember { mutableStateOf(config.forwardProxyEnabled) }
    var forwardProxyScheme by remember { mutableStateOf(config.forwardProxyScheme) }
    var forwardProxyHostInput by remember { mutableStateOf(config.forwardProxyHost) }
    var forwardProxyPortInput by remember { mutableStateOf(config.forwardProxyPort.toString()) }
    var forwardProxyUserInput by remember { mutableStateOf(config.forwardProxyUsername) }
    var forwardProxyPassInput by remember { mutableStateOf(config.forwardProxyPassword) }

    var reverseProxyEnabled by remember { mutableStateOf(config.reverseProxyEnabled) }
    var reverseBasicUserInput by remember { mutableStateOf(config.reverseProxyBasicUsername) }
    var reverseBasicPassInput by remember { mutableStateOf(config.reverseProxyBasicPassword) }
    var reverseHeaderNameInput by remember { mutableStateOf(config.reverseProxyHeaderName) }
    var reverseHeaderValueInput by remember { mutableStateOf(config.reverseProxyHeaderValue) }

    // Cache controls draft state & picker menus
    var mbSliderVal by remember(config.maxCacheMb) { mutableFloatStateOf(config.maxCacheMb.toFloat()) }
    var maxCacheMbInput by remember(config.maxCacheMb) { mutableStateOf(config.maxCacheMb.toString()) }
    var maxTracksInput by remember(config.maxCachedTracks) { mutableStateOf(config.maxCachedTracks.toString()) }
    var showRetentionMenu by remember { mutableStateOf(false) }
    var showLimitPickerDialog by remember { mutableStateOf(false) }
    var showLookaheadMenu by remember { mutableStateOf(false) }
    var showCodecMenu by remember { mutableStateOf(false) }
    var showBitrateMenu by remember { mutableStateOf(false) }
    var pendingDestructive by remember { mutableStateOf<PendingDestructiveAction?>(null) }

    // Plugin diagnostics (TODO #6)
    var pluginDiag by remember { mutableStateOf(PluginDiagnostic()) }
    var checkingPlugin by remember { mutableStateOf(false) }

    // Jellyfin server library rescan state
    var jellyfinRescanning by remember { mutableStateOf(false) }
    var jellyfinRescanLabel by remember { mutableStateOf("") }
    var jellyfinRescanProgress by remember { mutableStateOf<Float?>(null) }
    var jellyfinRescanJob by remember { mutableStateOf<Job?>(null) }

    // Settings Backup & Restore (TODO #7)
    var exportIncludeCredentials by remember { mutableStateOf(true) }

    // App Management (updates & Obtainium)
    val supportedAbis = remember { Build.SUPPORTED_ABIS.toList() }
    val primaryAbi = remember { supportedAbis.firstOrNull().orEmpty().ifBlank { "ARM" } }
    var checkingUpdates by remember { mutableStateOf(false) }
    var updateResult by remember { mutableStateOf<UpdateCheckResult?>(null) }
    var showObtainiumMissingDialog by remember { mutableStateOf(false) }

    fun isObtainiumInstalled(): Boolean = runCatching {
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("obtainium://app/"))
        context.packageManager.resolveActivity(probe, 0) != null
    }.getOrDefault(false)

    var obtainiumInstalled by remember { mutableStateOf(isObtainiumInstalled()) }

    var statusMessage by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    fun showNotice(message: String) {
        statusMessage = message
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message = message, duration = SnackbarDuration.Short)
        }
    }

    val powerManager = remember { context.getSystemService(PowerManager::class.java) }
    var batteryExempt by remember {
        mutableStateOf(powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true)
    }

    fun syncInputsFromConfig(cfg: AppConfig) {
        serverScheme = cfg.serverScheme
        serverHostInput = cfg.serverHost
        serverPortInput = cfg.serverPort
        serverBasePathInput = cfg.serverBasePath
        usernameInput = cfg.username
        passwordInput = cfg.serverPassword
        forwardProxyEnabled = cfg.forwardProxyEnabled
        forwardProxyScheme = cfg.forwardProxyScheme
        forwardProxyHostInput = cfg.forwardProxyHost
        forwardProxyPortInput = cfg.forwardProxyPort.toString()
        forwardProxyUserInput = cfg.forwardProxyUsername
        forwardProxyPassInput = cfg.forwardProxyPassword
        reverseProxyEnabled = cfg.reverseProxyEnabled
        reverseBasicUserInput = cfg.reverseProxyBasicUsername
        reverseBasicPassInput = cfg.reverseProxyBasicPassword
        reverseHeaderNameInput = cfg.reverseProxyHeaderName
        reverseHeaderValueInput = cfg.reverseProxyHeaderValue
        mbSliderVal = cfg.maxCacheMb.toFloat()
        maxCacheMbInput = cfg.maxCacheMb.toString()
        maxTracksInput = cfg.maxCachedTracks.toString()
        showServerSpoiler = !cfg.isConfigured
    }

    fun buildDraftConfig(base: AppConfig = config): AppConfig {
        return base.copy(
            serverScheme = serverScheme,
            serverHost = serverHostInput.trim(),
            serverPort = serverPortInput.trim().filter { it.isDigit() },
            serverBasePath = serverBasePathInput.trim(),
            username = usernameInput.trim(),
            serverPassword = passwordInput,
            forwardProxyEnabled = forwardProxyEnabled,
            forwardProxyScheme = forwardProxyScheme,
            forwardProxyHost = forwardProxyHostInput.trim(),
            forwardProxyPort = (forwardProxyPortInput.trim().toIntOrNull() ?: 8080).coerceIn(1, 65535),
            forwardProxyUsername = forwardProxyUserInput,
            forwardProxyPassword = forwardProxyPassInput,
            reverseProxyEnabled = reverseProxyEnabled,
            reverseProxyBasicUsername = reverseBasicUserInput,
            reverseProxyBasicPassword = reverseBasicPassInput,
            reverseProxyHeaderName = reverseHeaderNameInput.trim(),
            reverseProxyHeaderValue = reverseHeaderValueInput
        )
    }

    fun refreshState(reloadInputs: Boolean = false) {
        val loaded = db.loadConfig()
        config = loaded
        stats = db.getStats()
        coverStats = cacheManager.getCoverCacheStats()
        redundantStats = cacheManager.scanRedundantCache()
        batteryExempt = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        obtainiumInstalled = isObtainiumInstalled()
        if (reloadInputs) {
            syncInputsFromConfig(loaded)
        }
        if (showCachedTracksScreen) {
            cachedTracksList = db.getCachedTracks(cachedTracksSort)
        }
    }

    fun openCachedTracks(sort: CachedTracksSort = cachedTracksSort) {
        cachedTracksSort = sort
        showCachedTracksScreen = true
        scope.launch {
            val (loadedTracks, loadedRedundant) = withContext(Dispatchers.IO) {
                db.getCachedTracks(sort) to cacheManager.scanRedundantCache()
            }
            cachedTracksList = loadedTracks
            redundantStats = loadedRedundant
        }
    }

    fun notifyProviderChanged(
        forceRescan: Boolean = false,
        cause: String = "powerfin_ui_update",
        fastScan: Boolean = true
    ) {
        PowerampScannerHelper.notifyCacheChanged(
            context = context,
            forceRescan = forceRescan,
            cause = cause,
            preferActivity = forceRescan,
            fastScan = fastScan
        )
    }

    fun runRemoveRedundantCache() {
        if (cleaningRedundant) return
        cleaningRedundant = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val current = db.loadConfig()
                    var removedFromCatalog = 0
                    if (current.isConfigured && cacheManager.isNetworkAvailable()) {
                        val outcome = api.syncLibrary(current, forceFull = true) { tracks, replaceAll, deleted ->
                            val diff = db.upsertTracksPreservingCache(tracks, replaceAll, deleted)
                            removedFromCatalog = diff.deleted
                        }
                        db.saveConfig(
                            current.copy(
                                serverMode = if (outcome.usedPlugin) ServerMode.POWERFIN_PLUGIN else ServerMode.STANDARD_JELLYFIN,
                                pluginVersion = outcome.pluginDiagnostic?.pluginVersion ?: current.pluginVersion,
                                lastSyncCursor = outcome.newCursor.ifBlank { current.lastSyncCursor },
                                lastSyncEpochMs = System.currentTimeMillis()
                            )
                        )
                    }
                    val cleaned = cacheManager.removeRedundantCacheFiles()
                    removedFromCatalog to cleaned
                }
            }
            cleaningRedundant = false
            refreshState()
            res.fold(
                onSuccess = { (removedFromCatalog, cleaned) ->
                    if (removedFromCatalog > 0 || cleaned.totalRemoved > 0) {
                        notifyProviderChanged(forceRescan = true, cause = "redundant_cache_cleaned")
                    }
                    if (cleaned.totalRemoved > 0) {
                        val parts = buildList {
                            if (cleaned.removedAudioFiles > 0) add("${cleaned.removedAudioFiles} audio")
                            if (cleaned.removedCoverFiles > 0) add("${cleaned.removedCoverFiles} album art")
                            if (cleaned.removedTempFiles > 0) add("${cleaned.removedTempFiles} temp")
                        }.joinToString(", ")
                        showNotice("Removed $parts (${formatBytes(cleaned.freedBytes)} freed).")
                    } else if (removedFromCatalog > 0) {
                        showNotice("Removed $removedFromCatalog deleted track(s) from catalog; no redundant cached files found.")
                    } else {
                        showNotice("No redundant audio or album art found — everything matches Jellyfin.")
                    }
                },
                onFailure = { err ->
                    showNotice("Redundant check failed: ${err.message}")
                }
            )
        }
    }

    fun runPluginCheck(targetConfig: AppConfig = config) {
        if (!targetConfig.isConfigured) {
            pluginDiag = PluginDiagnostic(
                state = PluginHealthState.UNKNOWN,
                summary = "Sign in first to detect the Powerfin Jellyfin plugin."
            )
            return
        }
        checkingPlugin = true
        scope.launch {
            val diag = withContext(Dispatchers.IO) {
                val res = api.checkPluginHealth(targetConfig)
                val updatedMode = if (res.state == PluginHealthState.HEALTHY) {
                    ServerMode.POWERFIN_PLUGIN
                } else {
                    ServerMode.STANDARD_JELLYFIN
                }
                if (updatedMode != targetConfig.serverMode || res.pluginVersion != targetConfig.pluginVersion) {
                    db.saveConfig(targetConfig.copy(serverMode = updatedMode, pluginVersion = res.pluginVersion))
                }
                res
            }
            checkingPlugin = false
            pluginDiag = diag
            refreshState()
        }
    }

    fun startJellyfinRescan() {
        if (busy || jellyfinRescanning || !config.isConfigured) return
        jellyfinRescanning = true
        jellyfinRescanProgress = null
        jellyfinRescanLabel = "Requesting Jellyfin music library scan..."
        val job = scope.launch {
            try {
                val current = withContext(Dispatchers.IO) {
                    buildDraftConfig(db.loadConfig()).also { db.saveConfig(it) }
                }

                val scannedLibs = withContext(Dispatchers.IO) {
                    api.triggerLibraryRescan(current)
                }
                val targetLabel = if (scannedLibs.isNotEmpty()) {
                    scannedLibs.joinToString(", ") { it.name }
                } else {
                    "Music library"
                }
                val targetIds = scannedLibs.map { it.id }.toSet()

                jellyfinRescanLabel = "Scanning '$targetLabel' on Jellyfin..."
                delay(800L)

                var sawActive = false
                var consecutiveIdle = 0
                val maxPolls = 250 // ~5 minutes max wait
                for (poll in 0 until maxPolls) {
                    val progresses = withContext(Dispatchers.IO) {
                        api.fetchLibraryRefreshProgress(current, targetIds)
                    }
                    if (progresses == null) {
                        jellyfinRescanLabel = "Jellyfin scan started for '$targetLabel' — waiting briefly before syncing..."
                        delay(3000L)
                        break
                    }

                    val activeEntries = progresses.filter { it.isActive }
                    if (activeEntries.isNotEmpty()) {
                        sawActive = true
                        consecutiveIdle = 0
                        val numericPcts = activeEntries.mapNotNull { it.progressPercent }
                        if (numericPcts.isNotEmpty()) {
                            val avgPct = numericPcts.average().toFloat().coerceIn(0f, 100f)
                            jellyfinRescanProgress = avgPct / 100f
                            jellyfinRescanLabel = "Scanning '$targetLabel' on Jellyfin (${avgPct.toInt()}%)..."
                        } else {
                            jellyfinRescanProgress = null
                            jellyfinRescanLabel = "Scanning '$targetLabel' on Jellyfin..."
                        }
                    } else {
                        consecutiveIdle++
                        if (sawActive || consecutiveIdle >= 4) {
                            break
                        }
                        jellyfinRescanLabel = "Waiting for Jellyfin scan of '$targetLabel'..."
                    }
                    delay(1200L)
                }

                jellyfinRescanProgress = null
                jellyfinRescanLabel = "Jellyfin scan finished — syncing new files into Powerfin..."

                val (syncDiff, outcome) = withContext(Dispatchers.IO) {
                    var capturedDiff = CatalogSyncDiff(0, 0, 0, db.getStats().totalTracks)
                    val syncOutcome = api.syncLibrary(current, forceFull = true) { tracks, replaceAll, deleted ->
                        capturedDiff = db.upsertTracksPreservingCache(tracks, replaceAll, deleted)
                    }
                    runCatching { cacheManager.removeRedundantCacheFiles() }
                    db.saveConfig(
                        current.copy(
                            serverMode = if (syncOutcome.usedPlugin) ServerMode.POWERFIN_PLUGIN else ServerMode.STANDARD_JELLYFIN,
                            pluginVersion = syncOutcome.pluginDiagnostic?.pluginVersion ?: current.pluginVersion,
                            lastSyncCursor = syncOutcome.newCursor.ifBlank { current.lastSyncCursor },
                            lastSyncEpochMs = System.currentTimeMillis()
                        )
                    )
                    if (current.autoCacheAlbumArt) {
                        CoverArtCacheWorker.enqueue(context)
                    }
                    capturedDiff to syncOutcome
                }

                outcome.pluginDiagnostic?.let { pluginDiag = it }
                notifyProviderChanged(forceRescan = true, cause = "jellyfin_rescan_sync")
                showNotice("Jellyfin rescanned '$targetLabel': ${syncDiff.formatSummary()}.")
            } catch (_: CancellationException) {
                showNotice("Stopped waiting for Jellyfin scan (scan continues on server; tap Sync Now when finished).")
            } catch (ex: Exception) {
                showNotice(ex.message ?: "Jellyfin rescan failed.")
            } finally {
                jellyfinRescanning = false
                jellyfinRescanLabel = ""
                jellyfinRescanProgress = null
                jellyfinRescanJob = null
                refreshState()
            }
        }
        jellyfinRescanJob = job
    }

    /**
     * Checks whether applying [candidate] will evict any currently cached tracks.
     * If so, prompts the user with an explicit AlertDialog showing exact track count & size before proceeding.
     */
    fun applyConfigWithEvictionGuard(
        candidate: AppConfig,
        actionDescription: String,
        reloadInputsOnApply: Boolean = false,
        onApplied: (Int) -> Unit = {},
        onCancelled: () -> Unit = {}
    ) {
        scope.launch {
            val preview: CacheEvictionPreview = withContext(Dispatchers.IO) {
                cacheManager.previewEviction(candidate)
            }
            if (preview.willDeleteAnything) {
                pendingDestructive = PendingDestructiveAction(
                    title = "Cached Tracks Will Be Cleared",
                    message = "$actionDescription will immediately delete ${preview.tracksToDelete} cached " +
                        "track${if (preview.tracksToDelete == 1) "" else "s"} (${formatBytes(preview.bytesToFree)}) " +
                        "from offline storage, starting with the oldest played songs.\n\nDo you want to apply this limit?",
                    confirmLabel = "Apply & Clear ${preview.tracksToDelete}",
                    onConfirm = {
                        scope.launch {
                            val deleted = withContext(Dispatchers.IO) {
                                db.saveConfig(candidate)
                                cacheManager.enforceCacheCapIfEnabled(candidate)
                            }
                            notifyProviderChanged()
                            refreshState(reloadInputs = reloadInputsOnApply)
                            onApplied(deleted)
                        }
                    },
                    onCancel = {
                        mbSliderVal = config.maxCacheMb.toFloat()
                        maxCacheMbInput = config.maxCacheMb.toString()
                        maxTracksInput = config.maxCachedTracks.toString()
                        onCancelled()
                    }
                )
            } else {
                withContext(Dispatchers.IO) {
                    db.saveConfig(candidate)
                }
                notifyProviderChanged()
                refreshState(reloadInputs = reloadInputsOnApply)
                onApplied(0)
            }
        }
    }

    // SAF Export Settings launcher (TODO #7)
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val toExport = buildDraftConfig(db.loadConfig())
                    val json = SettingsBackupCodec.exportToJson(
                        config = toExport,
                        includeCredentials = exportIncludeCredentials
                    )
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } ?: error("Unable to open destination file for writing.")
                }
            }
            statusMessage = res.fold(
                onSuccess = {
                    if (exportIncludeCredentials) {
                        "Exported settings (including passwords/tokens) to JSON."
                    } else {
                        "Exported settings (without credentials) to JSON."
                    }
                },
                onFailure = { "Export failed: ${it.message}" }
            )
        }
    }

    // SAF Import Settings launcher (TODO #7)
    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                        input.readBytes().toString(Charsets.UTF_8)
                    } ?: error("Unable to read selected file.")
                    SettingsBackupCodec.importFromJson(raw, db.loadConfig())
                }
            }
            parsed.fold(
                onSuccess = { imported ->
                    applyConfigWithEvictionGuard(
                        candidate = imported.config,
                        actionDescription = "Importing these settings (${imported.config.cachePolicy.label})",
                        reloadInputsOnApply = true,
                        onApplied = { evicted ->
                            val evictNote = if (evicted > 0) " Cleared $evicted cached tracks per imported limit." else ""
                            val credNote = if (imported.includedCredentials) " Credentials restored." else " Enter password to sign in."
                            statusMessage = "Imported ${imported.importedFieldCount} settings.$credNote$evictNote"
                            if (imported.config.isConfigured) {
                                LibrarySyncWorker.schedulePeriodic(context)
                                runPluginCheck(imported.config)
                            }
                        },
                        onCancelled = {
                            statusMessage = "Settings import cancelled; existing cache preserved."
                        }
                    )
                },
                onFailure = {
                    statusMessage = "Import failed: ${it.message}"
                }
            )
        }
    }

    // Refresh live counters whenever WorkManager progress advances or workers finish
    LaunchedEffect(audioDone, activeAudioWork?.state, coverDone, activeCoverWork?.state) {
        val loadedStats = withContext(Dispatchers.IO) { db.getStats() to cacheManager.getCoverCacheStats() }
        stats = loadedStats.first
        coverStats = loadedStats.second
        if (showCachedTracksScreen) {
            cachedTracksList = withContext(Dispatchers.IO) { db.getCachedTracks(cachedTracksSort) }
        }
    }

    // Refresh counters & battery status whenever user returns to Powerfin (e.g. from Poweramp or Battery Settings)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Also listen to SAF provider notifications so background/:provider caching updates counters live
    DisposableEffect(context) {
        val rootsUri = DocumentsContract.buildRootsUri("${context.packageName}.documents")
        val contentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                scope.launch {
                    val loadedStats = withContext(Dispatchers.IO) { db.getStats() to cacheManager.getCoverCacheStats() }
                    stats = loadedStats.first
                    coverStats = loadedStats.second
                    if (showCachedTracksScreen) {
                        cachedTracksList = withContext(Dispatchers.IO) { db.getCachedTracks(cachedTracksSort) }
                    }
                }
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(rootsUri, true, contentObserver)
        }
        onDispose {
            runCatching { context.contentResolver.unregisterContentObserver(contentObserver) }
        }
    }

    LaunchedEffect(Unit) {
        if (config.isConfigured) {
            LibrarySyncWorker.schedulePeriodic(context)
            runPluginCheck(config)
        }
    }

    // Destructive cache confirmation dialog (TODO #2)
    pendingDestructive?.let { dialog ->
        AlertDialog(
            onDismissRequest = {
                dialog.onCancel()
                pendingDestructive = null
            },
            title = {
                Text(
                    text = dialog.title,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = { Text(dialog.message) },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    onClick = {
                        pendingDestructive = null
                        dialog.onConfirm()
                    }
                ) {
                    Text(dialog.confirmLabel)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingDestructive = null
                        dialog.onCancel()
                    }
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showObtainiumMissingDialog) {
        AlertDialog(
            onDismissRequest = { showObtainiumMissingDialog = false },
            title = { Text("Obtainium Not Installed", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "Obtainium was not detected on this device. The pre-configured obtainium:// import link has been copied to your clipboard."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showObtainiumMissingDialog = false
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(ObtainiumLinkBuilder.OBTAINIUM_RELEASES_URL))
                            )
                        }.onFailure {
                            showNotice("No browser found to open Obtainium releases.")
                        }
                    }
                ) {
                    Text("Get Obtainium")
                }
            },
            dismissButton = {
                TextButton(onClick = { showObtainiumMissingDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    if (showLimitPickerDialog && config.cachePolicy != CachePolicy.FOREVER) {
        val isSizeCap = config.cachePolicy == CachePolicy.MAX_SIZE_MB
        AlertDialog(
            onDismissRequest = {
                mbSliderVal = config.maxCacheMb.toFloat()
                maxCacheMbInput = config.maxCacheMb.toString()
                maxTracksInput = config.maxCachedTracks.toString()
                showLimitPickerDialog = false
            },
            title = {
                Text(
                    text = if (isSizeCap) "Size Cap" else "Last Played",
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (isSizeCap) {
                        Slider(
                            value = mbSliderVal.coerceIn(50f, AppConfig.MAX_CACHE_MB_LIMIT.toFloat()),
                            onValueChange = { raw ->
                                val snapped = (((raw / 50f).toInt()) * 50).coerceIn(50, AppConfig.MAX_CACHE_MB_LIMIT)
                                mbSliderVal = snapped.toFloat()
                                maxCacheMbInput = snapped.toString()
                            },
                            valueRange = 50f..AppConfig.MAX_CACHE_MB_LIMIT.toFloat()
                        )
                        listOf(
                            listOf(1024 to "1 GB", 2048 to "2 GB", 4096 to "4 GB"),
                            listOf(8192 to "8 GB", 16384 to "16 GB", 32000 to "32 GB")
                        ).forEach { rowPresets ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                rowPresets.forEach { (mb, label) ->
                                    OutlinedButton(
                                        onClick = {
                                            mbSliderVal = mb.toFloat()
                                            maxCacheMbInput = mb.toString()
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(label, maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                        OutlinedTextField(
                            value = maxCacheMbInput,
                            onValueChange = { raw ->
                                val digits = raw.filter { it.isDigit() }.take(5)
                                maxCacheMbInput = digits
                                digits.toIntOrNull()?.let { parsed ->
                                    mbSliderVal = parsed.coerceIn(50, AppConfig.MAX_CACHE_MB_LIMIT).toFloat()
                                }
                            },
                            label = { Text("MB (1–32000)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        listOf(
                            listOf(25, 50, 100),
                            listOf(250, 500, 1000)
                        ).forEach { rowPresets ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                rowPresets.forEach { preset ->
                                    OutlinedButton(
                                        onClick = { maxTracksInput = preset.toString() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("$preset", maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                        OutlinedTextField(
                            value = maxTracksInput,
                            onValueChange = { maxTracksInput = it.filter { ch -> ch.isDigit() }.take(6) },
                            label = { Text("Tracks") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                if (isSizeCap) {
                    val parsedMb = maxCacheMbInput.toIntOrNull()
                    Button(
                        enabled = parsedMb != null &&
                            parsedMb in 1..AppConfig.MAX_CACHE_MB_LIMIT &&
                            parsedMb != config.maxCacheMb,
                        onClick = {
                            val newCapMb = (parsedMb ?: config.maxCacheMb).coerceIn(1, AppConfig.MAX_CACHE_MB_LIMIT)
                            showLimitPickerDialog = false
                            applyConfigWithEvictionGuard(
                                candidate = config.copy(maxCacheMb = newCapMb),
                                actionDescription = "Setting Size Cap to $newCapMb MB",
                                onApplied = { evicted ->
                                    showNotice(
                                        if (evicted > 0) "Size Cap: $newCapMb MB (cleared $evicted older tracks)."
                                        else "Size Cap set to $newCapMb MB."
                                    )
                                }
                            )
                        }
                    ) {
                        Text("Apply")
                    }
                } else {
                    val parsedTracks = maxTracksInput.toIntOrNull()
                    Button(
                        enabled = parsedTracks != null &&
                            parsedTracks in 1..100_000 &&
                            parsedTracks != config.maxCachedTracks,
                        onClick = {
                            val count = (parsedTracks ?: config.maxCachedTracks).coerceIn(1, 100_000)
                            showLimitPickerDialog = false
                            applyConfigWithEvictionGuard(
                                candidate = config.copy(maxCachedTracks = count),
                                actionDescription = "Limiting cache to Last Played $count tracks",
                                onApplied = { evicted ->
                                    showNotice(
                                        if (evicted > 0) "Last Played: $count tracks (cleared $evicted older tracks)."
                                        else "Last Played limit set to $count tracks."
                                    )
                                }
                            )
                        }
                    ) {
                        Text("Apply")
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        mbSliderVal = config.maxCacheMb.toFloat()
                        maxCacheMbInput = config.maxCacheMb.toString()
                        maxTracksInput = config.maxCachedTracks.toString()
                        showLimitPickerDialog = false
                    }
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showClearCacheDialog) {
        AlertDialog(
            onDismissRequest = { showClearCacheDialog = false },
            title = {
                Text(
                    text = "Clear Offline Cache",
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Text(
                    "Audio cache: ${stats.cachedTracks} tracks (${formatBytes(stats.cachedBytes)})\n" +
                        "Album art: ${coverStats.cachedCovers} covers (${formatBytes(coverStats.coverBytes)})\n" +
                        "Redundant files: ${redundantStats.totalFiles} (${formatBytes(redundantStats.redundantBytes)})\n\n" +
                        "Choose whether to clear cached audio only (keeps album covers) or wipe everything."
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = stats.cachedTracks > 0 || redundantStats.redundantAudioFiles > 0 || redundantStats.staleTempFiles > 0,
                        onClick = {
                            showClearCacheDialog = false
                            scope.launch(Dispatchers.IO) {
                                FullLibraryCacheWorker.cancel(context)
                                cacheManager.clearAllCachedAudio()
                                cacheManager.removeRedundantCacheFiles()
                                withContext(Dispatchers.Main) {
                                    notifyProviderChanged(forceRescan = true, cause = "cache_cleared")
                                    refreshState()
                                    showNotice("Cleared cached audio files (album art preserved).")
                                }
                            }
                        }
                    ) {
                        Text("Audio Only")
                    }
                    Button(
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        onClick = {
                            showClearCacheDialog = false
                            scope.launch(Dispatchers.IO) {
                                FullLibraryCacheWorker.cancel(context)
                                CoverArtCacheWorker.cancel(context)
                                cacheManager.clearAllCachedAudio()
                                cacheManager.clearCoverCache()
                                withContext(Dispatchers.Main) {
                                    notifyProviderChanged(forceRescan = true, cause = "all_cache_cleared")
                                    refreshState()
                                    showNotice("Cleared all cached audio and album art.")
                                }
                            }
                        }
                    ) {
                        Text("Clear All")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearCacheDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showTagRepairDialog) {
        AlertDialog(
            onDismissRequest = { showTagRepairDialog = false },
            title = { Text("Repair Poweramp Tags", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "Runs on-demand only (no background service). Choose how Poweramp should repair tracks showing raw filenames:\n\n" +
                        "• Scan Missing Tags (Safe): only scans tracks stuck at unscanned status; fastest and keeps all playlists.\n" +
                        "• Re-read All Tags: forces Poweramp to refresh tags without running a destructive Full Rescan (keeps unmounted storage tracks; clears .cue playlist entries if used)."
                )
            },
            confirmButton = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            showTagRepairDialog = false
                            val ok = PowerampScannerHelper.triggerTagRepair(context, eraseTags = false)
                            showNotice(
                                if (ok) "Sent Safe Tag Scan (ACTION_SCAN_TAGS) to Poweramp."
                                else "Could not reach Poweramp scanner."
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Scan Missing Tags (Safe)")
                    }
                    OutlinedButton(
                        onClick = {
                            showTagRepairDialog = false
                            val ok = PowerampScannerHelper.triggerTagRepair(context, eraseTags = true)
                            showNotice(
                                if (ok) "Sent Non-Destructive Tag Re-read (eraseTags) to Poweramp."
                                else "Could not reach Poweramp scanner."
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Re-read All Tags")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showTagRepairDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showPlaybackTraceDialog) {
        AlertDialog(
            onDismissRequest = { showPlaybackTraceDialog = false },
            title = { Text("Playback Trace (Local Bridge)", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Newest events appear at the top. Captures GET_URL, every loopback HTTP request/range/error, FGS anti-freeze status, upstream Range retries, and :provider PID restarts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.small,
                        tonalElevation = 2.dp
                    ) {
                        Text(
                            text = if (playbackTraceLines.isEmpty()) {
                                "No playback events recorded yet. Play a track in Poweramp first."
                            } else {
                                playbackTraceLines.asReversed().joinToString("\n")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(
                        onClick = {
                            playbackTraceLines = traceStore.readLines()
                        }
                    ) {
                        Text("Refresh")
                    }
                    TextButton(
                        enabled = playbackTraceLines.isNotEmpty(),
                        onClick = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(
                                ClipData.newPlainText(
                                    "Powerfin Playback Trace",
                                    playbackTraceLines.joinToString("\n")
                                )
                            )
                            showNotice("Copied playback trace to clipboard.")
                        }
                    ) {
                        Text("Copy")
                    }
                    TextButton(
                        enabled = playbackTraceLines.isNotEmpty(),
                        onClick = {
                            traceStore.clear()
                            playbackTraceLines = emptyList()
                        }
                    ) {
                        Text("Clear", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showPlaybackTraceDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    val resolvedUrlPreview = ServerUrlHelper.buildUrl(
        scheme = serverScheme,
        rawHost = serverHostInput,
        rawPort = serverPortInput,
        rawBasePath = if (reverseProxyEnabled) serverBasePathInput else ""
    )

    if (showCachedTracksScreen) {
        CachedTracksScreen(
            tracks = cachedTracksList,
            totalBytes = stats.cachedBytes,
            coverStats = coverStats,
            redundantStats = redundantStats,
            isConfigured = config.isConfigured,
            cleaningRedundant = cleaningRedundant,
            activeAudioWork = activeAudioWork,
            audioDone = audioDone,
            audioTotal = audioTotal,
            audioCurrentTitle = audioCurrentTitle,
            activeCoverWork = activeCoverWork,
            coverDone = coverDone,
            coverTotal = coverTotal,
            snackbarHostState = snackbarHostState,
            sort = cachedTracksSort,
            onSortChange = { nextSort ->
                cachedTracksSort = nextSort
                scope.launch {
                    cachedTracksList = withContext(Dispatchers.IO) {
                        db.getCachedTracks(nextSort)
                    }
                }
            },
            onCacheLibrary = {
                FullLibraryCacheWorker.enqueue(context, wifiOnly = true)
                showNotice(
                    when (config.cachePolicy) {
                        CachePolicy.FOREVER -> "Queued full library offline cache on Wi-Fi."
                        CachePolicy.MAX_SIZE_MB -> "Queued Wi-Fi caching up to ${config.maxCacheMb} MB cap."
                        CachePolicy.LAST_N_TRACKS -> "Queued Wi-Fi caching up to ${config.maxCachedTracks} tracks."
                    }
                )
            },
            onCancelAudioCache = { FullLibraryCacheWorker.cancel(context) },
            onCacheAlbumArt = {
                CoverArtCacheWorker.enqueue(context, replace = true)
                showNotice("Started background album art caching (no audio downloaded).")
            },
            onCancelCoverCache = { CoverArtCacheWorker.cancel(context) },
            onRemoveRedundant = { runRemoveRedundantCache() },
            onClearCache = { showClearCacheDialog = true },
            onRemoveTrack = { track ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        cacheManager.evictSingleTrack(track.id)
                    }
                    refreshState()
                    cachedTracksList = withContext(Dispatchers.IO) {
                        db.getCachedTracks(cachedTracksSort)
                    }
                    showNotice("Removed '${track.title}' from offline cache.")
                }
            },
            onBack = { showCachedTracksScreen = false }
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Powerfin v${BuildConfig.VERSION_NAME}", fontWeight = FontWeight.SemiBold) }
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Server Connection (always hideable via spoiler) & Plugin Diagnostics
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Jellyfin Server", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = { showServerSpoiler = !showServerSpoiler }) {
                            Text(if (showServerSpoiler) "Hide" else "Show")
                        }
                    }

                    Text(
                        text = if (config.isConfigured) {
                            "Connected to ${config.serverName} (${config.username}) · ${config.serverUrl}\nMode: ${config.serverMode.label}"
                        } else {
                            "Choose HTTP/HTTPS, enter host (port defaults to 8096), and sign in."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (showServerSpoiler) {
                        // Scheme chips
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Protocol:", style = MaterialTheme.typography.bodySmall)
                            HttpScheme.entries.forEach { scheme ->
                                FilterChip(
                                    selected = serverScheme == scheme,
                                    onClick = { serverScheme = scheme },
                                    label = { Text(scheme.displayPrefix) }
                                )
                            }
                        }

                        // Host input with full-URL / host:port paste auto-parsing
                        OutlinedTextField(
                            value = serverHostInput,
                            onValueChange = { raw ->
                                val looksLikeHostPort = raw.count { it == ':' } == 1 &&
                                    !raw.startsWith("[") &&
                                    raw.substringAfter(':').let { it.isNotEmpty() && it.all(Char::isDigit) }
                                if (raw.contains("://") || raw.contains('/') || looksLikeHostPort) {
                                    val parsed = ServerUrlHelper.parseInput(
                                        raw = raw,
                                        fallbackScheme = serverScheme,
                                        fallbackPort = serverPortInput.ifBlank { ServerUrlHelper.DEFAULT_JELLYFIN_PORT }
                                    )
                                    serverScheme = parsed.scheme
                                    serverHostInput = parsed.host
                                    serverPortInput = parsed.port
                                    if (parsed.basePath.isNotBlank()) {
                                        reverseProxyEnabled = true
                                        serverBasePathInput = parsed.basePath
                                    }
                                } else {
                                    serverHostInput = raw
                                }
                            },
                            label = { Text("Host / Domain or IP (e.g. 192.168.1.50)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        // Clean Port field (defaults to 8096 unless otherwise specified)
                        OutlinedTextField(
                            value = serverPortInput,
                            onValueChange = { input ->
                                serverPortInput = input.filter { it.isDigit() }.take(5)
                            },
                            label = { Text("Port (default 8096)") },
                            placeholder = { Text(ServerUrlHelper.DEFAULT_JELLYFIN_PORT) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )

                        if (resolvedUrlPreview.isNotBlank()) {
                            Text(
                                text = "URL: $resolvedUrlPreview",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        OutlinedTextField(
                            value = usernameInput,
                            onValueChange = { usernameInput = it },
                            label = { Text("Username") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = passwordInput,
                            onValueChange = { passwordInput = it },
                            label = { Text("Password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )

                        HorizontalDivider()

                        // Forward Proxy flag (fields hidden until ticked)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Forward Proxy", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "Route traffic through an HTTP or HTTPS forward proxy with optional credentials.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = forwardProxyEnabled,
                                onCheckedChange = { forwardProxyEnabled = it }
                            )
                        }

                        if (forwardProxyEnabled) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Proxy Protocol:", style = MaterialTheme.typography.bodySmall)
                                HttpScheme.entries.forEach { scheme ->
                                    FilterChip(
                                        selected = forwardProxyScheme == scheme,
                                        onClick = { forwardProxyScheme = scheme },
                                        label = { Text(scheme.displayPrefix) }
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = forwardProxyHostInput,
                                    onValueChange = { forwardProxyHostInput = it },
                                    label = { Text("Proxy Host") },
                                    singleLine = true,
                                    modifier = Modifier.weight(2f)
                                )
                                OutlinedTextField(
                                    value = forwardProxyPortInput,
                                    onValueChange = { forwardProxyPortInput = it.filter { ch -> ch.isDigit() }.take(5) },
                                    label = { Text("Port") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = forwardProxyUserInput,
                                    onValueChange = { forwardProxyUserInput = it },
                                    label = { Text("Proxy User (optional)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = forwardProxyPassInput,
                                    onValueChange = { forwardProxyPassInput = it },
                                    label = { Text("Proxy Password") },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        // Reverse Proxy flag (fields hidden until ticked)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Reverse Proxy", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "Configure subpath, Basic Auth (sends Jellyfin auth via X-Emby-Authorization), or custom header.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = reverseProxyEnabled,
                                onCheckedChange = { reverseProxyEnabled = it }
                            )
                        }

                        if (reverseProxyEnabled) {
                            OutlinedTextField(
                                value = serverBasePathInput,
                                onValueChange = { serverBasePathInput = it },
                                label = { Text("Base Path (optional, e.g. /jellyfin)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = reverseBasicUserInput,
                                    onValueChange = { reverseBasicUserInput = it },
                                    label = { Text("Basic Auth User") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = reverseBasicPassInput,
                                    onValueChange = { reverseBasicPassInput = it },
                                    label = { Text("Basic Auth Pass") },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = reverseHeaderNameInput,
                                    onValueChange = { reverseHeaderNameInput = it },
                                    label = { Text("Custom Header Name") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = reverseHeaderValueInput,
                                    onValueChange = { reverseHeaderValueInput = it },
                                    label = { Text("Header Value") },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                enabled = !busy && serverHostInput.isNotBlank() && usernameInput.isNotBlank(),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    busy = true
                                    statusMessage = "Authenticating and checking Powerfin plugin..."
                                    val draft = buildDraftConfig(config)
                                    scope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            runCatching {
                                                val auth = api.authenticate(draft, usernameInput.trim(), passwordInput)
                                                val next = draft.copy(
                                                    serverName = auth.serverName,
                                                    userId = auth.userId,
                                                    username = usernameInput.trim(),
                                                    serverPassword = passwordInput,
                                                    accessToken = auth.accessToken,
                                                    serverMode = auth.serverMode,
                                                    pluginVersion = auth.pluginVersion,
                                                    lastSyncCursor = ""
                                                )
                                                db.saveConfig(next)
                                                LibrarySyncWorker.schedulePeriodic(context)
                                                var syncDiff = CatalogSyncDiff(0, 0, 0, 0)
                                                val sync = api.syncLibrary(next, forceFull = true) { tracks, replaceAll, deleted ->
                                                    syncDiff = db.upsertTracksPreservingCache(tracks, replaceAll, deleted)
                                                }
                                                val finalDiag = sync.pluginDiagnostic ?: auth.pluginDiagnostic
                                                db.saveConfig(
                                                    next.copy(
                                                        serverMode = if (sync.usedPlugin) ServerMode.POWERFIN_PLUGIN else ServerMode.STANDARD_JELLYFIN,
                                                        pluginVersion = finalDiag.pluginVersion,
                                                        lastSyncCursor = sync.newCursor,
                                                        lastSyncEpochMs = System.currentTimeMillis()
                                                    )
                                                )
                                                if (next.autoCacheAlbumArt) {
                                                    CoverArtCacheWorker.enqueue(context)
                                                }
                                                Triple(sync, finalDiag, syncDiff)
                                            }
                                        }
                                        busy = false
                                        notifyProviderChanged(forceRescan = true, cause = "signin_sync")
                                        refreshState()
                                        result.fold(
                                            onSuccess = { (sync, diag, syncDiff) ->
                                                pluginDiag = diag
                                                showServerSpoiler = false
                                                val mode = if (sync.usedPlugin) "Powerfin Plugin" else "Standard Jellyfin API"
                                                showNotice("Synced via $mode: ${syncDiff.formatSummary()}.")
                                            },
                                            onFailure = { err ->
                                                showNotice("Connection failed: ${err.message}")
                                            }
                                        )
                                    }
                                }
                            ) {
                                Text(if (config.isConfigured) "Reconnect & Sync" else "Sign In & Sync")
                            }

                            if (config.isConfigured) {
                                val hasUnsavedServerChanges = buildDraftConfig(config) != config
                                OutlinedButton(
                                    enabled = hasUnsavedServerChanges,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        val next = buildDraftConfig(config)
                                        db.saveConfig(next)
                                        notifyProviderChanged()
                                        refreshState()
                                        statusMessage = "Saved connection & proxy settings."
                                        runPluginCheck(next)
                                    }
                                ) {
                                    Text("Save Settings")
                                }
                            }
                        }
                    }

                    if (config.isConfigured) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                enabled = !busy && !jellyfinRescanning,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    busy = true
                                    statusMessage = "Syncing library..."
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            runCatching {
                                                val current = buildDraftConfig(db.loadConfig())
                                                db.saveConfig(current)
                                                var syncDiff = CatalogSyncDiff(0, 0, 0, db.getStats().totalTracks)
                                                val outcome = api.syncLibrary(current, forceFull = false) { tracks, replaceAll, deleted ->
                                                    syncDiff = db.upsertTracksPreservingCache(tracks, replaceAll, deleted)
                                                }
                                                val cleaned = runCatching { cacheManager.removeRedundantCacheFiles() }.getOrNull()
                                                db.saveConfig(
                                                    current.copy(
                                                        serverMode = if (outcome.usedPlugin) ServerMode.POWERFIN_PLUGIN else ServerMode.STANDARD_JELLYFIN,
                                                        pluginVersion = outcome.pluginDiagnostic?.pluginVersion ?: current.pluginVersion,
                                                        lastSyncCursor = outcome.newCursor.ifBlank { current.lastSyncCursor },
                                                        lastSyncEpochMs = System.currentTimeMillis()
                                                    )
                                                )
                                                if (current.autoCacheAlbumArt) {
                                                    CoverArtCacheWorker.enqueue(context)
                                                }
                                                Triple(outcome, syncDiff, cleaned)
                                            }
                                        }
                                        busy = false
                                        notifyProviderChanged(forceRescan = true, cause = "manual_sync")
                                        refreshState()
                                        res.fold(
                                            onSuccess = { (outcome, syncDiff, cleaned) ->
                                                outcome.pluginDiagnostic?.let { pluginDiag = it }
                                                val orphanSuffix = if (cleaned != null && cleaned.totalRemoved > 0) {
                                                    " · cleaned ${cleaned.totalRemoved} redundant file(s) (${formatBytes(cleaned.freedBytes)})"
                                                } else ""
                                                showNotice("Sync complete: ${syncDiff.formatSummary()}$orphanSuffix.")
                                            },
                                            onFailure = { err ->
                                                showNotice("Sync error: ${err.message}")
                                            }
                                        )
                                    }
                                }
                            ) {
                                Text("Sync Now")
                            }

                            OutlinedButton(
                                enabled = !busy && !jellyfinRescanning,
                                modifier = Modifier.weight(1f),
                                onClick = { startJellyfinRescan() }
                            ) {
                                Text(if (jellyfinRescanning) "Scanning..." else "Rescan Jellyfin")
                            }
                        }

                        if (jellyfinRescanning) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = jellyfinRescanLabel.ifBlank { "Scanning Jellyfin library..." },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(onClick = { jellyfinRescanJob?.cancel() }) {
                                        Text("Stop", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                                val pct = jellyfinRescanProgress
                                if (pct != null) {
                                    LinearProgressIndicator(
                                        progress = { pct },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                } else {
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }

                    // Dedicated Plugin Status & Red Error Debug Panel (TODO #6)
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Server Plugin Status",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        TextButton(
                            enabled = !checkingPlugin && config.isConfigured,
                            onClick = {
                                val next = buildDraftConfig(config)
                                db.saveConfig(next)
                                refreshState()
                                runPluginCheck(next)
                            }
                        ) {
                            Text(if (checkingPlugin) "Checking..." else "Check Plugin")
                        }
                    }

                    val pluginColor = when (pluginDiag.state) {
                        PluginHealthState.ERROR -> MaterialTheme.colorScheme.error
                        PluginHealthState.HEALTHY -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = pluginDiag.summary,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (pluginDiag.state == PluginHealthState.ERROR) FontWeight.SemiBold else FontWeight.Normal,
                        color = pluginColor
                    )

                    if (pluginDiag.state == PluginHealthState.ERROR && pluginDiag.debugDetails.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "Plugin Debug Info",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Text(
                                    text = pluginDiag.debugDetails,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.error
                                )
                                TextButton(
                                    onClick = {
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        cm?.setPrimaryClip(
                                            ClipData.newPlainText(
                                                "Powerfin Plugin Debug",
                                                "${pluginDiag.summary}\n${pluginDiag.debugDetails}"
                                            )
                                        )
                                        statusMessage = "Copied plugin debug info to clipboard."
                                    }
                                ) {
                                    Text("Copy Debug Info", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }

                    if (statusMessage.isNotBlank()) {
                        Text(
                            text = statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // 2. Offline Cache & Library (settings always hideable via spoiler + live progress bars)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Offline Cache & Library", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = { showCacheSettingsSpoiler = !showCacheSettingsSpoiler }) {
                            Text(if (showCacheSettingsSpoiler) "Hide Settings" else "Show Settings")
                        }
                    }
                    Text(
                        text = "${stats.totalTracks} tracks · ${stats.totalAlbums} albums · ${stats.totalArtists} artists",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Cached audio: ${stats.cachedTracks} / ${stats.totalTracks} songs (${formatBytes(stats.cachedBytes)})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "Cached album art: ${coverStats.cachedCovers} / ${coverStats.totalAlbums} albums (${formatBytes(coverStats.coverBytes)})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (redundantStats.totalFiles > 0) {
                        Text(
                            text = "Redundant files on disk: ${redundantStats.totalFiles} (${formatBytes(redundantStats.redundantBytes)}) — open Cache Manager to clean.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    // Live progress bar for Audio Library caching
                    if (activeAudioWork != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val label = if (activeAudioWork.state == WorkInfo.State.ENQUEUED && audioTotal == 0) {
                                    "Audio caching queued (waiting for Wi-Fi)..."
                                } else if (audioTotal > 0) {
                                    "Caching audio: $audioDone / $audioTotal" +
                                        if (audioCurrentTitle.isNotBlank()) " · $audioCurrentTitle" else ""
                                } else {
                                    "Caching audio..."
                                }
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { FullLibraryCacheWorker.cancel(context) }) {
                                    Text("Cancel", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            if (audioTotal > 0) {
                                LinearProgressIndicator(
                                    progress = { (audioDone.toFloat() / audioTotal.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }

                    // Live progress bar for Album Art caching
                    if (activeCoverWork != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val label = if (coverTotal > 0) {
                                    "Caching album art: $coverDone / $coverTotal albums"
                                } else {
                                    "Caching album art..."
                                }
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { CoverArtCacheWorker.cancel(context) }) {
                                    Text("Cancel", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            if (coverTotal > 0) {
                                LinearProgressIndicator(
                                    progress = { (coverDone.toFloat() / coverTotal.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }

                    Button(
                        onClick = { openCachedTracks(CachedTracksSort.MOST_RECENT) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val redundantTag = if (redundantStats.totalFiles > 0) " · ${redundantStats.totalFiles} redundant" else ""
                        Text("Manage Cache & Tracks (${stats.cachedTracks}$redundantTag)")
                    }

                    if (showCacheSettingsSpoiler) {
                        HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Auto-Cache Album Art", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "Prefetch covers on sync (no audio).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = config.autoCacheAlbumArt,
                                onCheckedChange = { enabled ->
                                    val next = config.copy(autoCacheAlbumArt = enabled)
                                    db.saveConfig(next)
                                    refreshState()
                                    if (enabled && next.isConfigured) {
                                        CoverArtCacheWorker.enqueue(context)
                                    }
                                }
                            )
                        }

                        // Row 1: Two vertical columns — Cache Retention | Size Cap / Last Played
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "Cache Retention",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        onClick = { showRetentionMenu = true },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = "${config.cachePolicy.label} ▾",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showRetentionMenu,
                                        onDismissRequest = { showRetentionMenu = false }
                                    ) {
                                        CachePolicy.entries.forEach { policy ->
                                            DropdownMenuItem(
                                                text = { Text(policy.label) },
                                                onClick = {
                                                    showRetentionMenu = false
                                                    if (policy == config.cachePolicy) return@DropdownMenuItem
                                                    applyConfigWithEvictionGuard(
                                                        candidate = config.copy(cachePolicy = policy),
                                                        actionDescription = "Switching to '${policy.label}'",
                                                        onApplied = { evicted ->
                                                            showNotice(
                                                                if (evicted > 0) "${policy.label} (cleared $evicted older tracks)."
                                                                else "Retention set to ${policy.label}."
                                                            )
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                val limitLabel = when (config.cachePolicy) {
                                    CachePolicy.FOREVER -> "Limit"
                                    CachePolicy.MAX_SIZE_MB -> "Size Cap"
                                    CachePolicy.LAST_N_TRACKS -> "Last Played"
                                }
                                val limitValue = when (config.cachePolicy) {
                                    CachePolicy.FOREVER -> "Unlimited"
                                    CachePolicy.MAX_SIZE_MB -> "${config.maxCacheMb} MB"
                                    CachePolicy.LAST_N_TRACKS -> "${config.maxCachedTracks} tracks"
                                }
                                Text(
                                    text = limitLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(
                                    enabled = config.cachePolicy != CachePolicy.FOREVER,
                                    onClick = {
                                        mbSliderVal = config.maxCacheMb.toFloat()
                                        maxCacheMbInput = config.maxCacheMb.toString()
                                        maxTracksInput = config.maxCachedTracks.toString()
                                        showLimitPickerDialog = true
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = if (config.cachePolicy == CachePolicy.FOREVER) limitValue else "$limitValue ▾",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        // Row 2: Three compact columns on one line — Lookahead | Codec | Bitrate
                        val transcodingAvailable = config.isConfigured &&
                            config.serverMode == ServerMode.POWERFIN_PLUGIN &&
                            (pluginDiag.state != PluginHealthState.HEALTHY || pluginDiag.transcodeCacheEnabled)
                        val effectiveCodec = if (transcodingAvailable) config.preferredCodec else "original"
                        val bitrateEditable = transcodingAvailable && !effectiveCodec.equals("original", ignoreCase = true)
                        val codecLabel = when (effectiveCodec.lowercase()) {
                            "opus" -> "Opus"
                            "aac" -> "AAC"
                            "mp3" -> "MP3"
                            else -> "Original"
                        }
                        val lookaheadShort = if (config.precacheNextCount == 0) "Off" else "${config.precacheNextCount}"

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "Lookahead",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        onClick = { showLookaheadMenu = true },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("$lookaheadShort ▾", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                    DropdownMenu(
                                        expanded = showLookaheadMenu,
                                        onDismissRequest = { showLookaheadMenu = false }
                                    ) {
                                        listOf(0 to "Off", 1 to "1 track", 2 to "2 tracks", 3 to "3 tracks", 5 to "5 tracks").forEach { (count, label) ->
                                            DropdownMenuItem(
                                                text = { Text(label) },
                                                onClick = {
                                                    showLookaheadMenu = false
                                                    if (config.precacheNextCount != count) {
                                                        db.saveConfig(config.copy(precacheNextCount = count))
                                                        refreshState()
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "Codec",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        onClick = { showCodecMenu = true },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("$codecLabel ▾", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                    DropdownMenu(
                                        expanded = showCodecMenu,
                                        onDismissRequest = { showCodecMenu = false }
                                    ) {
                                        listOf("original" to "Original", "opus" to "Opus", "aac" to "AAC", "mp3" to "MP3").forEach { (code, label) ->
                                            val itemEnabled = code == "original" || transcodingAvailable
                                            DropdownMenuItem(
                                                text = { Text(label) },
                                                enabled = itemEnabled,
                                                onClick = {
                                                    showCodecMenu = false
                                                    if (!config.preferredCodec.equals(code, ignoreCase = true)) {
                                                        db.saveConfig(config.copy(preferredCodec = code))
                                                        notifyProviderChanged()
                                                        refreshState()
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "Bitrate",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        enabled = bitrateEditable,
                                        onClick = { showBitrateMenu = true },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = if (bitrateEditable) "${config.preferredBitrateKbps}k ▾" else "—",
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showBitrateMenu,
                                        onDismissRequest = { showBitrateMenu = false }
                                    ) {
                                        listOf(64, 96, 128, 160, 192, 256, 320).forEach { kbps ->
                                            DropdownMenuItem(
                                                text = { Text("${kbps}k · ${shortBitrateTag(effectiveCodec, kbps)}") },
                                                onClick = {
                                                    showBitrateMenu = false
                                                    if (config.preferredBitrateKbps != kbps) {
                                                        db.saveConfig(config.copy(preferredBitrateKbps = kbps))
                                                        refreshState()
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (!transcodingAvailable) {
                            Text(
                                text = when {
                                    !config.isConfigured -> "Sign in to enable server transcoding."
                                    config.serverMode != ServerMode.POWERFIN_PLUGIN -> "Transcoding requires the Jellyfin plugin."
                                    else -> "Transcoding disabled in Jellyfin plugin settings."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // 3. Settings Export & Import (TODO #7)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Settings Backup & Restore", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "Export or import server URL, port, proxy settings, caching policy, audio codec, and (optionally) passwords & tokens.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Include Passwords & Tokens", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Turn off if sharing a config file without secrets.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = exportIncludeCredentials,
                            onCheckedChange = { exportIncludeCredentials = it }
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { exportLauncher.launch("powerfin-settings.json") }
                        ) {
                            Text("Export JSON")
                        }
                        OutlinedButton(
                            onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
                        ) {
                            Text("Import JSON")
                        }
                    }
                }
            }

            // 4. Anti-Kill & Poweramp Connection Setup
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Poweramp & Background Survival", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (batteryExempt) {
                            "Battery Optimization: Unrestricted (Protected against Doze/OEM kills)."
                        } else {
                            "Battery Optimization: Restricted — set Powerfin to Unrestricted so background caching never stalls."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Clean Track Display Names", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "Expose clean song titles without '01.' prefixes or '.mp3' extensions as Poweramp filenames so Poweramp's filename bug stays readable. Toggling triggers a one-time Poweramp rescan.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = config.cleanTrackDisplayNames,
                            onCheckedChange = { enabled ->
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        val now = System.currentTimeMillis()
                                        db.saveConfig(
                                            config.copy(
                                                cleanTrackDisplayNames = enabled,
                                                lastSyncEpochMs = now
                                            )
                                        )
                                        db.bumpAllTrackModifiedTimestamps(now)
                                    }
                                    refreshState()
                                    if (config.isConfigured) {
                                        notifyProviderChanged(
                                            forceRescan = true,
                                            fastScan = false,
                                            cause = "display_name_mode_changed"
                                        )
                                    }
                                    showNotice(
                                        if (enabled) "Enabled Clean Track Display Names and triggered Poweramp rescan."
                                        else "Restored raw filenames and triggered Poweramp rescan."
                                    )
                                }
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        @SuppressLint("BatteryLife")
                        Button(
                            enabled = !batteryExempt,
                            onClick = {
                                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                }
                                runCatching { context.startActivity(intent) }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (batteryExempt) "Battery Unrestricted" else "Disable Battery Limit")
                        }
                        OutlinedButton(
                            enabled = config.isConfigured,
                            onClick = {
                                notifyProviderChanged(forceRescan = true, cause = "manual_poweramp_rescan")
                                showNotice("Sent targeted provider rescan request to Poweramp.")
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Rescan Poweramp")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { showTagRepairDialog = true },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Repair Tags")
                        }
                        OutlinedButton(
                            onClick = {
                                playbackTraceLines = traceStore.readLines()
                                showPlaybackTraceDialog = true
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Playback Trace")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val opened = runCatching {
                                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                        data = Uri.fromParts("package", context.packageName, null)
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                    true
                                }.getOrDefault(false)
                                if (!opened) {
                                    showNotice("Could not open System App Settings.")
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("App Settings")
                        }
                        OutlinedButton(
                            onClick = {
                                val launch = context.packageManager.getLaunchIntentForPackage("com.maxmpz.audioplayer")
                                if (launch != null) {
                                    context.startActivity(launch)
                                } else {
                                    showNotice("Poweramp is not installed on this device.")
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Open Poweramp")
                        }
                    }
                }
            }

            // 5. App Management (Updates, Obtainium & GitHub)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("App Management", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "Installed: Powerfin v${BuildConfig.VERSION_NAME} · $primaryAbi",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    val hasForwardProxy = config.forwardProxyEnabled && config.forwardProxyHost.isNotBlank()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Use Forward Proxy for Updates", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = when {
                                    hasForwardProxy && config.useProxyForUpdates ->
                                        "GitHub update checks route via ${config.forwardProxyScheme.wireValue}://${config.forwardProxyHost}:${config.forwardProxyPort}."
                                    hasForwardProxy ->
                                        "GitHub update checks connect directly without Forward Proxy."
                                    else ->
                                        "Enable and save Forward Proxy above to route update checks through it."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = config.useProxyForUpdates,
                            enabled = hasForwardProxy,
                            onCheckedChange = { enabled ->
                                db.saveConfig(config.copy(useProxyForUpdates = enabled))
                                refreshState()
                            }
                        )
                    }

                    Button(
                        enabled = !checkingUpdates,
                        onClick = {
                            checkingUpdates = true
                            val snapshot = config
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    val routeViaProxy = snapshot.useProxyForUpdates &&
                                        snapshot.forwardProxyEnabled &&
                                        snapshot.forwardProxyHost.isNotBlank()
                                    val client = if (routeViaProxy) {
                                        api.httpClientFor(snapshot)
                                    } else {
                                        api.directHttpClient()
                                    }
                                    AppUpdateChecker.checkForUpdate(
                                        client = client,
                                        currentVersion = BuildConfig.VERSION_NAME,
                                        supportedAbis = supportedAbis
                                    )
                                }
                                updateResult = res
                                checkingUpdates = false
                                when (res) {
                                    is UpdateCheckResult.UpdateAvailable ->
                                        showNotice("Update available: Powerfin v${res.release.versionName}")
                                    is UpdateCheckResult.UpToDate ->
                                        showNotice("Powerfin is up to date (v${res.currentVersion}).")
                                    is UpdateCheckResult.Error ->
                                        showNotice(res.message)
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (checkingUpdates) "Checking GitHub..." else "Check for Updates")
                    }

                    if (checkingUpdates) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    when (val res = updateResult) {
                        is UpdateCheckResult.UpdateAvailable -> {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "Update available: v${res.release.versionName}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    if (!res.release.apkAssetName.isNullOrBlank()) {
                                        val sizePart = if (res.release.apkSizeBytes > 0L) {
                                            " (${formatBytes(res.release.apkSizeBytes)})"
                                        } else {
                                            ""
                                        }
                                        Text(
                                            text = "${res.release.apkAssetName}$sizePart",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                    val notesPreview = res.release.releaseNotes
                                        .lines()
                                        .map { it.trim() }
                                        .filter { it.isNotEmpty() }
                                        .take(3)
                                        .joinToString("\n")
                                    if (notesPreview.isNotBlank()) {
                                        Text(
                                            text = notesPreview,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Button(
                                            onClick = {
                                                val targetUrl = res.release.apkDownloadUrl ?: res.release.htmlUrl
                                                runCatching {
                                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                                                }.onFailure {
                                                    showNotice("No browser found to download APK.")
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Download APK")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                runCatching {
                                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(res.release.htmlUrl)))
                                                }.onFailure {
                                                    showNotice("No browser found to open release page.")
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Release Page")
                                        }
                                    }
                                }
                            }
                        }

                        is UpdateCheckResult.UpToDate -> {
                            Text(
                                text = "Up to date — Powerfin v${res.currentVersion} is the latest Android release.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        is UpdateCheckResult.Error -> {
                            Text(
                                text = res.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        null -> Unit
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val deepLink = ObtainiumLinkBuilder.buildDeepLinkUri()
                                try {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(deepLink)))
                                } catch (_: ActivityNotFoundException) {
                                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                                    clipboard?.setPrimaryClip(ClipData.newPlainText("Obtainium Import Link", deepLink))
                                    showObtainiumMissingDialog = true
                                } catch (e: Exception) {
                                    showNotice("Could not launch Obtainium: ${e.message}")
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Add to Obtainium")
                        }
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(ObtainiumLinkBuilder.GITHUB_REPO_URL))
                                    )
                                }.onFailure {
                                    showNotice("No browser found to open GitHub.")
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Visit GitHub")
                        }
                    }

                    Text(
                        text = if (obtainiumInstalled) {
                            "Add to Obtainium forwards Android-only release filters and automatic ARM ABI selection."
                        } else {
                            "Obtainium link pre-configures Android-only app-v* tracking so Jellyfin plugin updates never trigger false alerts."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CachedTracksScreen(
    tracks: List<TrackEntity>,
    totalBytes: Long,
    coverStats: CoverCacheStats,
    redundantStats: RedundantCacheStats,
    isConfigured: Boolean,
    cleaningRedundant: Boolean,
    activeAudioWork: WorkInfo?,
    audioDone: Int,
    audioTotal: Int,
    audioCurrentTitle: String,
    activeCoverWork: WorkInfo?,
    coverDone: Int,
    coverTotal: Int,
    snackbarHostState: SnackbarHostState,
    sort: CachedTracksSort,
    onSortChange: (CachedTracksSort) -> Unit,
    onCacheLibrary: () -> Unit,
    onCancelAudioCache: () -> Unit,
    onCacheAlbumArt: () -> Unit,
    onCancelCoverCache: () -> Unit,
    onRemoveRedundant: () -> Unit,
    onClearCache: () -> Unit,
    onRemoveTrack: (TrackEntity) -> Unit,
    onBack: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Cache Manager (${tracks.size})", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    TextButton(onClick = onBack) {
                        Text("Back")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Audio cache: ${tracks.size} tracks · ${formatBytes(totalBytes)}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "Album art: ${coverStats.cachedCovers} / ${coverStats.totalAlbums} albums · ${formatBytes(coverStats.coverBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (redundantStats.totalFiles > 0) {
                            "Redundant files: ${redundantStats.totalFiles} (${formatBytes(redundantStats.redundantBytes)} — removed from server or leftover)"
                        } else {
                            "Redundant files: 0 (auto-cleaned on sync; tap Remove Redundant to re-check Jellyfin)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (redundantStats.totalFiles > 0) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )

                    if (activeAudioWork != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val label = if (audioTotal > 0) {
                                    "Caching audio: $audioDone / $audioTotal" +
                                        if (audioCurrentTitle.isNotBlank()) " · $audioCurrentTitle" else ""
                                } else {
                                    "Audio caching queued (waiting for Wi-Fi)..."
                                }
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = onCancelAudioCache) {
                                    Text("Cancel", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            if (audioTotal > 0) {
                                LinearProgressIndicator(
                                    progress = { (audioDone.toFloat() / audioTotal.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }

                    if (activeCoverWork != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val label = if (coverTotal > 0) {
                                    "Caching album art: $coverDone / $coverTotal albums"
                                } else {
                                    "Caching album art..."
                                }
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = onCancelCoverCache) {
                                    Text("Cancel", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            if (coverTotal > 0) {
                                LinearProgressIndicator(
                                    progress = { (coverDone.toFloat() / coverTotal.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            enabled = isConfigured && activeAudioWork == null,
                            onClick = onCacheLibrary,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (activeAudioWork != null) "Caching..." else "Cache Library (Wi-Fi)")
                        }
                        OutlinedButton(
                            enabled = isConfigured && activeCoverWork == null,
                            onClick = onCacheAlbumArt,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (activeCoverWork != null) "Caching Art..." else "Cache Album Art")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            enabled = !cleaningRedundant && (isConfigured || redundantStats.totalFiles > 0),
                            onClick = onRemoveRedundant,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (cleaningRedundant) "Checking..." else "Remove Redundant")
                        }
                        OutlinedButton(
                            enabled = tracks.isNotEmpty() || coverStats.cachedCovers > 0 || redundantStats.totalFiles > 0,
                            onClick = onClearCache,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Clear Cache")
                        }
                    }
                }
            }

            Text(
                text = "Available offline in Poweramp under Playlists -> Cached Offline.m3u8.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            var showSortMenu by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Cached Tracks (${tracks.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Box {
                    OutlinedButton(
                        onClick = { showSortMenu = true },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Sort: ${sort.label} ▾", maxLines = 1, softWrap = false)
                    }
                    DropdownMenu(
                        expanded = showSortMenu,
                        onDismissRequest = { showSortMenu = false }
                    ) {
                        CachedTracksSort.entries.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label) },
                                onClick = {
                                    showSortMenu = false
                                    onSortChange(option)
                                }
                            )
                        }
                    }
                }
            }

            if (tracks.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 1.dp
                ) {
                    Text(
                        text = "No cached audio tracks yet. Play any track in Poweramp or tap 'Cache Library (Wi-Fi)' above to save tracks for offline listening.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(tracks, key = { it.id }) { track ->
                        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = track.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "${track.artist} · ${track.album}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = "${formatBytes(track.cachedSize.takeIf { it > 0L } ?: track.sizeBytes)} · ${CachedCodecFormatter.format(track)} · ${formatRelativeTime(track.lastAccessedMs)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                TextButton(onClick = { onRemoveTrack(track) }) {
                                    Text("Remove", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatRelativeTime(epochMs: Long): String {
    if (epochMs <= 0L) return "Cached"
    val diffMs = (System.currentTimeMillis() - epochMs).coerceAtLeast(0L)
    val mins = diffMs / 60_000L
    val hours = mins / 60L
    val days = hours / 24L
    return when {
        mins < 1L -> "Just now"
        mins < 60L -> "${mins}m ago"
        hours < 24L -> "${hours}h ago"
        days < 7L -> "${days}d ago"
        else -> SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(epochMs))
    }
}

private fun shortBitrateTag(codec: String, kbps: Int): String = when (codec.lowercase()) {
    "opus" -> when {
        kbps <= 64 -> "Data saver"
        kbps <= 96 -> "Mobile"
        kbps <= 128 -> "Transparent"
        kbps <= 160 -> "High"
        kbps <= 192 -> "Very high"
        else -> "Max"
    }
    "aac" -> when {
        kbps <= 96 -> "Data saver"
        kbps <= 128 -> "Mobile"
        kbps <= 192 -> "Transparent"
        else -> "High"
    }
    else -> when {
        kbps <= 128 -> "Data saver"
        kbps <= 192 -> "Standard"
        kbps <= 256 -> "High"
        else -> "Max"
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val df = DecimalFormat("#,##0.#")
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) "${df.format(gb)} GB" else "${df.format(bytes / (1024.0 * 1024.0))} MB"
}
