package com.powerfin.bridge.provider

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.util.Log

/**
 * Triggers Poweramp's official incremental Track Provider scanner so `Cached Offline.m3u8`
 * and newly synced Jellyfin tracks stay up to date without overlapping scans or mutating existing tracks.
 *
 * Uses trailing-edge debouncing for background cache completions so rapid multi-track precaching
 * (current track + next 2 tracks) coalesces into ONE single fast scan (~100-200ms; Poweramp skips
 * the unchanged `Library/` tree and only re-reads `Cached Offline.m3u8`).
 */
object PowerampScannerHelper {
    private const val TAG = "PowerampScanner"
    private const val POWERAMP_PACKAGE = "com.maxmpz.audioplayer"
    private const val POWERAMP_API_RECEIVER = "com.maxmpz.audioplayer.player.PowerampAPIReceiver"
    private const val POWERAMP_API_ACTIVITY = "com.maxmpz.audioplayer.PowerampAPIActivity"
    private const val ACTION_SCAN_DIRS = "com.maxmpz.audioplayer.ACTION_SCAN_DIRS"
    private const val ACTION_SCAN_TAGS = "com.maxmpz.audioplayer.ACTION_SCAN_TAGS"
    private const val EXTRA_PACKAGE = "pak"
    private const val EXTRA_SCAN_PROVIDERS = "scanProviders"
    private const val EXTRA_FAST_SCAN = "fastScan"
    private const val EXTRA_ERASE_TAGS = "eraseTags"
    private const val EXTRA_FULL_RESCAN = "fullRescan"
    private const val EXTRA_PATH = "path"
    private const val EXTRA_PROVIDER = "provider"
    private const val EXTRA_CAUSE = "cause"
    private const val BUILD_FULL_PATH_TARGETING = 1027
    private const val TRAILING_DEBOUNCE_MS = 1_800L

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var pendingRunnable: Runnable? = null

    @Volatile
    private var cachedPowerampBuild: Int = 0

    internal fun getPowerampBuild(context: Context): Int {
        if (cachedPowerampBuild > 0) return cachedPowerampBuild
        return try {
            val pi = context.packageManager.getPackageInfo(POWERAMP_PACKAGE, 0)
            @Suppress("DEPRECATION")
            val rawCode = pi.versionCode
            val build = if (rawCode > 1000) rawCode / 1000 else rawCode
            cachedPowerampBuild = build
            build
        } catch (_: Throwable) {
            999
        }
    }

    internal fun buildTargetedScanIntent(
        packageName: String,
        authority: String,
        powerampBuild: Int,
        cause: String,
        fastScan: Boolean = true
    ): Intent {
        return Intent(ACTION_SCAN_DIRS).apply {
            putExtra(EXTRA_PACKAGE, packageName)
            putExtra(EXTRA_SCAN_PROVIDERS, true)
            putExtra(EXTRA_FAST_SCAN, fastScan)
            putExtra(EXTRA_CAUSE, cause)
            if (powerampBuild >= BUILD_FULL_PATH_TARGETING) {
                putExtra(EXTRA_PATH, "@$authority/")
            } else {
                putExtra(EXTRA_PROVIDER, authority)
            }
        }
    }

    internal fun buildTagRepairIntent(
        packageName: String,
        eraseTags: Boolean
    ): Intent {
        return if (!eraseTags) {
            Intent(ACTION_SCAN_TAGS).apply {
                putExtra(EXTRA_PACKAGE, packageName)
                putExtra(EXTRA_FAST_SCAN, false)
                putExtra(EXTRA_CAUSE, "powerfin_tag_repair")
            }
        } else {
            Intent(ACTION_SCAN_DIRS).apply {
                putExtra(EXTRA_PACKAGE, packageName)
                putExtra(EXTRA_SCAN_PROVIDERS, true)
                putExtra(EXTRA_FAST_SCAN, false)
                putExtra(EXTRA_ERASE_TAGS, true)
                putExtra(EXTRA_FULL_RESCAN, false)
                putExtra(EXTRA_CAUSE, "powerfin_tag_reread")
            }
        }
    }

    /**
     * Zero-background on-demand tag repair triggered only when the user taps the button.
     * - `eraseTags = false`: sends `ACTION_SCAN_TAGS` (scans tracks stuck at TAG_NOT_SCANNED).
     * - `eraseTags = true`: sends `ACTION_SCAN_DIRS` with `eraseTags=true, fullRescan=false`
     *   (re-reads tags across the library without dropping unmounted storages).
     */
    fun triggerTagRepair(context: Context, eraseTags: Boolean = false): Boolean {
        val appCtx = context.applicationContext
        val intent = buildTagRepairIntent(appCtx.packageName, eraseTags)

        if (context is Activity) {
            val sentViaActivity = runCatching {
                val actIntent = Intent(intent).apply {
                    component = ComponentName(POWERAMP_PACKAGE, POWERAMP_API_ACTIVITY)
                }
                context.startActivity(actIntent)
                true
            }.getOrDefault(false)
            if (sentViaActivity) return true
        }

        return runCatching {
            intent.component = ComponentName(POWERAMP_PACKAGE, POWERAMP_API_RECEIVER)
            appCtx.sendBroadcast(intent)
            true
        }.onFailure { th ->
            Log.w(TAG, "Failed to send tag repair intent to Poweramp", th)
        }.getOrDefault(false)
    }

    fun notifyCacheChanged(
        context: Context,
        forceRescan: Boolean = false,
        cause: String = "powerfin_cache_update",
        preferActivity: Boolean = context is Activity,
        fastScan: Boolean = true
    ) {
        val appCtx = context.applicationContext
        val authority = "${appCtx.packageName}.documents"

        // Always notify Android SAF observers immediately (updates Powerfin UI live too)
        runCatching {
            appCtx.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority), null)
            appCtx.contentResolver.notifyChange(
                DocumentsContract.buildChildDocumentsUri(authority, PowerfinDocumentsProvider.DOC_ROOT),
                null
            )
            appCtx.contentResolver.notifyChange(
                DocumentsContract.buildDocumentUri(authority, PowerfinDocumentsProvider.DOC_CACHED_PLAYLIST),
                null
            )
        }

        if (forceRescan) {
            synchronized(this) {
                pendingRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingRunnable = null
            }
            dispatchScanNow(context, appCtx, authority, cause, preferActivity, fastScan)
        } else {
            // Trailing-edge debounce: wait 1.8s after the last track finishes caching so back-to-back
            // precaches coalesce into ONE single clean fast scan instead of restarting Poweramp's scanner.
            synchronized(this) {
                pendingRunnable?.let { mainHandler.removeCallbacks(it) }
                val task = Runnable {
                    synchronized(this@PowerampScannerHelper) {
                        pendingRunnable = null
                    }
                    dispatchScanNow(appCtx, appCtx, authority, cause, preferActivity = false, fastScan = true)
                }
                pendingRunnable = task
                mainHandler.postDelayed(task, TRAILING_DEBOUNCE_MS)
            }
        }
    }

    private fun dispatchScanNow(
        callerContext: Context,
        appCtx: Context,
        authority: String,
        cause: String,
        preferActivity: Boolean,
        fastScan: Boolean = true
    ) {
        val paBuild = getPowerampBuild(appCtx)
        val intent = buildTargetedScanIntent(
            packageName = appCtx.packageName,
            authority = authority,
            powerampBuild = paBuild,
            cause = cause,
            fastScan = fastScan
        )

        if (preferActivity && callerContext is Activity) {
            val sentViaActivity = runCatching {
                val actIntent = Intent(intent).apply {
                    component = ComponentName(POWERAMP_PACKAGE, POWERAMP_API_ACTIVITY)
                }
                callerContext.startActivity(actIntent)
                true
            }.getOrDefault(false)
            if (sentViaActivity) return
        }

        runCatching {
            intent.component = ComponentName(POWERAMP_PACKAGE, POWERAMP_API_RECEIVER)
            appCtx.sendBroadcast(intent)
        }.onFailure { th ->
            Log.w(TAG, "Failed to broadcast scan intent to Poweramp", th)
        }
    }
}
