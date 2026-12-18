package com.powerfin.bridge.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.LibraryStats
import com.powerfin.bridge.data.PlaybackStrategy
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.network.JellyfinApiClient
import com.powerfin.bridge.workers.FullLibraryCacheWorker
import com.powerfin.bridge.workers.LibrarySyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DecimalFormat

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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PowerfinScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { PowerfinDatabase.getInstance(context) }
    val cacheManager = remember { TrackCacheManager(context) }
    val api = remember { JellyfinApiClient() }

    var config by remember { mutableStateOf(db.loadConfig()) }
    var stats by remember { mutableStateOf(db.getStats()) }

    var serverUrlInput by remember { mutableStateOf(config.serverUrl) }
    var usernameInput by remember { mutableStateOf(config.username) }
    var passwordInput by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    val powerManager = remember { context.getSystemService(PowerManager::class.java) }
    var batteryExempt by remember {
        mutableStateOf(powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true)
    }

    LaunchedEffect(Unit) {
        if (config.isConfigured) {
            LibrarySyncWorker.schedulePeriodic(context)
        }
    }

    fun refreshState() {
        config = db.loadConfig()
        stats = db.getStats()
        batteryExempt = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Powerfin — Poweramp Bridge", fontWeight = FontWeight.SemiBold) }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Server Connection & Dual-Mode Status
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Jellyfin Server", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (config.isConfigured) {
                            "Connected to ${config.serverName} · Mode: ${config.serverMode.label}"
                        } else {
                            "Works with standard Jellyfin 10.11/12.x and unlocks delta sync + waveforms with the Powerfin plugin."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = serverUrlInput,
                        onValueChange = { serverUrlInput = it },
                        label = { Text("Server URL (e.g. https://music.example.com)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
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
                        label = { Text("Password (used once to obtain token)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !busy && serverUrlInput.isNotBlank() && usernameInput.isNotBlank(),
                            onClick = {
                                busy = true
                                statusMessage = "Authenticating and detecting server capabilities..."
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val auth = api.authenticate(
                                                serverUrlInput,
                                                usernameInput,
                                                passwordInput,
                                                config.deviceId
                                            )
                                            val next = config.copy(
                                                serverUrl = JellyfinApiClient.normalizeUrl(serverUrlInput),
                                                serverName = auth.serverName,
                                                userId = auth.userId,
                                                username = usernameInput,
                                                accessToken = auth.accessToken,
                                                serverMode = auth.serverMode,
                                                pluginVersion = auth.pluginVersion,
                                                lastSyncCursor = ""
                                            )
                                            db.saveConfig(next)
                                            LibrarySyncWorker.schedulePeriodic(context)
                                            val sync = api.syncLibrary(next, forceFull = true) { tracks, replaceAll, deleted ->
                                                db.upsertTracksPreservingCache(tracks, replaceAll, deleted)
                                            }
                                            db.saveConfig(
                                                next.copy(
                                                    lastSyncCursor = sync.newCursor,
                                                    lastSyncEpochMs = System.currentTimeMillis()
                                                )
                                            )
                                            sync
                                        }
                                    }
                                    busy = false
                                    passwordInput = ""
                                    refreshState()
                                    statusMessage = result.fold(
                                        onSuccess = {
                                            val mode = if (it.usedPlugin) "Powerfin Plugin" else "Standard Jellyfin API"
                                            "Synced ${it.tracksSynced} tracks via $mode."
                                        },
                                        onFailure = { "Connection failed: ${it.message}" }
                                    )
                                }
                            }
                        ) {
                            Text(if (config.isConfigured) "Reconnect & Sync" else "Sign In & Sync")
                        }

                        if (config.isConfigured) {
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    busy = true
                                    statusMessage = "Syncing library..."
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            runCatching {
                                                val current = db.loadConfig()
                                                val outcome = api.syncLibrary(current, forceFull = false) { tracks, replaceAll, deleted ->
                                                    db.upsertTracksPreservingCache(tracks, replaceAll, deleted)
                                                }
                                                db.saveConfig(
                                                    current.copy(
                                                        serverMode = if (outcome.usedPlugin) ServerMode.POWERFIN_PLUGIN else ServerMode.STANDARD_JELLYFIN,
                                                        lastSyncCursor = outcome.newCursor.ifBlank { current.lastSyncCursor },
                                                        lastSyncEpochMs = System.currentTimeMillis()
                                                    )
                                                )
                                                outcome
                                            }
                                        }
                                        busy = false
                                        refreshState()
                                        statusMessage = res.fold(
                                            onSuccess = { "Updated ${it.tracksSynced} tracks (${it.deletedCount} removed)." },
                                            onFailure = { "Sync error: ${it.message}" }
                                        )
                                    }
                                }
                            ) {
                                Text("Sync Now")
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

            // 2. Local Catalog & Forever Cache Stats
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Forever Cache & Library", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "${stats.totalTracks} tracks · ${stats.totalAlbums} albums · ${stats.totalArtists} artists",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Cached offline: ${stats.cachedTracks} / ${stats.totalTracks} songs (${formatBytes(stats.cachedBytes)})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Cache Forever (Unlimited)", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Keep every played song permanently on disk up to your full library.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = config.cacheUnlimited,
                            onCheckedChange = { unlimited ->
                                val next = config.copy(cacheUnlimited = unlimited)
                                db.saveConfig(next)
                                refreshState()
                            }
                        )
                    }

                    if (!config.cacheUnlimited) {
                        var sliderVal by remember(config.maxCacheGb) { mutableFloatStateOf(config.maxCacheGb.toFloat()) }
                        Text("Cache Cap: ${sliderVal.toInt()} GB", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = sliderVal,
                            onValueChange = { sliderVal = it },
                            onValueChangeFinished = {
                                val next = config.copy(maxCacheGb = sliderVal.toInt())
                                db.saveConfig(next)
                                scope.launch(Dispatchers.IO) {
                                    cacheManager.enforceCacheCapIfEnabled(next)
                                    withContext(Dispatchers.Main) { refreshState() }
                                }
                            },
                            valueRange = 2f..256f
                        )
                    }

                    HorizontalDivider()

                    Text("Uncached Playback Strategy", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PlaybackStrategy.entries.forEach { strat ->
                            FilterChip(
                                selected = config.playbackStrategy == strat,
                                onClick = {
                                    db.saveConfig(config.copy(playbackStrategy = strat))
                                    refreshState()
                                },
                                label = { Text(strat.label) }
                            )
                        }
                    }

                    Text("Audio Codec for Downloads & Cache", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("original" to "Original", "opus" to "Opus 192k", "aac" to "AAC 192k", "mp3" to "MP3 192k").forEach { (code, label) ->
                            FilterChip(
                                selected = config.preferredCodec == code,
                                onClick = {
                                    db.saveConfig(config.copy(preferredCodec = code))
                                    refreshState()
                                },
                                label = { Text(label) }
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = config.isConfigured,
                            onClick = {
                                FullLibraryCacheWorker.enqueue(context, wifiOnly = true)
                                statusMessage = "Queued full library offline cache on Wi-Fi."
                            }
                        ) {
                            Text("Cache All (Wi-Fi)")
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    FullLibraryCacheWorker.cancel(context)
                                    cacheManager.clearAllCachedAudio()
                                    withContext(Dispatchers.Main) {
                                        refreshState()
                                        statusMessage = "Cleared cached audio files."
                                    }
                                }
                            }
                        ) {
                            Text("Clear Cache")
                        }
                    }
                }
            }

            // 3. Anti-Kill & Poweramp Connection Setup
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
                    Text(
                        text = "Connect in Poweramp: Settings -> Library -> Music Folders -> Add folder or storage -> select Powerfin.",
                        style = MaterialTheme.typography.bodySmall
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        @SuppressLint("BatteryLife")
                        Button(
                            onClick = {
                                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                }
                                runCatching { context.startActivity(intent) }
                            }
                        ) {
                            Text(if (batteryExempt) "Battery Settings" else "Disable Battery Limit")
                        }
                        OutlinedButton(
                            onClick = {
                                val launch = context.packageManager.getLaunchIntentForPackage("com.maxmpz.audioplayer")
                                if (launch != null) {
                                    context.startActivity(launch)
                                } else {
                                    statusMessage = "Poweramp is not installed on this device."
                                }
                            }
                        ) {
                            Text("Open Poweramp")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val df = DecimalFormat("#,##0.#")
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) "${df.format(gb)} GB" else "${df.format(bytes / (1024.0 * 1024.0))} MB"
}
