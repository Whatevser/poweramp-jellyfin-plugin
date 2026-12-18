package com.powerfin.bridge.provider

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import java.util.concurrent.atomic.AtomicLong

/**
 * Triggers Poweramp's official incremental Track Provider scanner so newly cached/evicted tracks,
 * updated [Offline] badges, and the Cached Offline folder appear promptly inside Poweramp.
 */
object PowerampScannerHelper {
    private const val POWERAMP_PACKAGE = "com.maxmpz.audioplayer"
    private const val POWERAMP_API_RECEIVER = "com.maxmpz.audioplayer.player.PowerampAPIReceiver"
    private const val ACTION_SCAN_DIRS = "com.maxmpz.audioplayer.ACTION_SCAN_DIRS"
    private const val EXTRA_SCAN_PROVIDERS = "scanProviders"
    private const val EXTRA_PATH = "path"
    private const val EXTRA_PROVIDER = "provider"
    private const val EXTRA_CAUSE = "cause"
    private const val MIN_AUTO_INTERVAL_MS = 3_000L

    private val lastAutoScanMs = AtomicLong(0L)

    fun notifyCacheChanged(context: Context, forceRescan: Boolean = false, cause: String = "powerfin_cache_update") {
        val appCtx = context.applicationContext
        val authority = "${appCtx.packageName}.documents"

        // Always notify Android SAF observers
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

        // Send official Poweramp targeted provider scan broadcast
        runCatching {
            val intent = Intent(ACTION_SCAN_DIRS).apply {
                component = ComponentName(POWERAMP_PACKAGE, POWERAMP_API_RECEIVER)
                putExtra(EXTRA_SCAN_PROVIDERS, true)
                putExtra(EXTRA_PATH, "@$authority/")
                putExtra(EXTRA_PROVIDER, authority)
                putExtra(EXTRA_CAUSE, cause)
            }
            appCtx.sendBroadcast(intent)
        }
    }
}
