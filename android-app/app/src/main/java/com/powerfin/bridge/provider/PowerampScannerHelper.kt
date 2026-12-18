package com.powerfin.bridge.provider

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

/**
 * Triggers Poweramp's official incremental Track Provider scanner so newly cached/evicted tracks,
 * updated [Cached] badges, and the Cached Offline folder appear almost immediately in Poweramp.
 *
 * Matches official maxmpz/powerampapi PowerampAPI.Scanner & PowerampAPIHelper behavior:
 * - Poweramp build >= 1027: uses complete provider path EXTRA_PATH = "@authority/" (without EXTRA_PROVIDER).
 * - Poweramp build < 1027:  uses legacy EXTRA_PROVIDER = authority (without EXTRA_PATH, since setting both
 *   treats EXTRA_PATH as a relative subpath and breaks matching).
 * - Foreground Activity callers use PowerampAPIActivity (invisible trampoline that wakes Poweramp even when paused).
 * - Background callers (:provider / WorkManager while Poweramp is playing) broadcast to PowerampAPIReceiver.
 */
object PowerampScannerHelper {
    private const val TAG = "PowerampScanner"
    private const val POWERAMP_PACKAGE = "com.maxmpz.audioplayer"
    private const val POWERAMP_API_RECEIVER = "com.maxmpz.audioplayer.player.PowerampAPIReceiver"
    private const val POWERAMP_API_ACTIVITY = "com.maxmpz.audioplayer.PowerampAPIActivity"
    private const val ACTION_SCAN_DIRS = "com.maxmpz.audioplayer.ACTION_SCAN_DIRS"
    private const val EXTRA_PACKAGE = "pak"
    private const val EXTRA_SCAN_PROVIDERS = "scanProviders"
    private const val EXTRA_FAST_SCAN = "fastScan"
    private const val EXTRA_PATH = "path"
    private const val EXTRA_PROVIDER = "provider"
    private const val EXTRA_CAUSE = "cause"
    private const val BUILD_FULL_PATH_TARGETING = 1027
    private const val MIN_AUTO_INTERVAL_MS = 1_500L

    private val lastAutoScanMs = AtomicLong(0L)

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
            // If Poweramp isn't visible/installed, assume legacy-compatible provider extra
            999
        }
    }

    internal fun buildTargetedScanIntent(
        packageName: String,
        authority: String,
        powerampBuild: Int,
        cause: String
    ): Intent {
        return Intent(ACTION_SCAN_DIRS).apply {
            putExtra(EXTRA_PACKAGE, packageName)
            putExtra(EXTRA_SCAN_PROVIDERS, true)
            putExtra(EXTRA_FAST_SCAN, true)
            putExtra(EXTRA_CAUSE, cause)
            if (powerampBuild >= BUILD_FULL_PATH_TARGETING) {
                putExtra(EXTRA_PATH, "@$authority/")
            } else {
                putExtra(EXTRA_PROVIDER, authority)
            }
        }
    }

    fun notifyCacheChanged(
        context: Context,
        forceRescan: Boolean = false,
        cause: String = "powerfin_cache_update",
        preferActivity: Boolean = context is Activity
    ) {
        val appCtx = context.applicationContext
        val authority = "${appCtx.packageName}.documents"

        // Always notify Android SAF observers immediately
        runCatching {
            appCtx.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority), null)
            appCtx.contentResolver.notifyChange(
                DocumentsContract.buildChildDocumentsUri(authority, PowerfinDocumentsProvider.DOC_CACHED),
                null
            )
        }

        val now = System.currentTimeMillis()
        if (!forceRescan) {
            val prev = lastAutoScanMs.get()
            if (now - prev < MIN_AUTO_INTERVAL_MS || !lastAutoScanMs.compareAndSet(prev, now)) {
                return
            }
        } else {
            lastAutoScanMs.set(now)
        }

        val paBuild = getPowerampBuild(appCtx)
        val intent = buildTargetedScanIntent(
            packageName = appCtx.packageName,
            authority = authority,
            powerampBuild = paBuild,
            cause = cause
        )

        if (preferActivity && context is Activity) {
            val sentViaActivity = runCatching {
                val actIntent = Intent(intent).apply {
                    component = ComponentName(POWERAMP_PACKAGE, POWERAMP_API_ACTIVITY)
                }
                context.startActivity(actIntent)
                true
            }.getOrDefault(false)
            if (sentViaActivity) return
        }

        // Background or fallback: send directly to PowerampAPIReceiver (processed immediately while Poweramp is playing/visible)
        runCatching {
            intent.component = ComponentName(POWERAMP_PACKAGE, POWERAMP_API_RECEIVER)
            appCtx.sendBroadcast(intent)
        }.onFailure { th ->
            Log.w(TAG, "Failed to broadcast scan intent to Poweramp", th)
        }
    }
}
