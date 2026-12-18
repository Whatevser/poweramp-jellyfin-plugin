package com.powerfin.bridge.workers

import android.content.Context
import android.provider.DocumentsContract
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.network.JellyfinApiClient
import com.powerfin.bridge.provider.PowerfinDocumentsProvider
import java.util.concurrent.TimeUnit

/**
 * Syncs Jellyfin music catalog (using Powerfin Plugin delta-sync if present,
 * or standard Jellyfin 10.11/12.x paginated REST API otherwise).
 */
class LibrarySyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val db = PowerfinDatabase.getInstance(applicationContext)
        val config = db.loadConfig()
        if (!config.isConfigured) return Result.success()

        val forceFull = inputData.getBoolean(KEY_FORCE_FULL, false)
        val api = JellyfinApiClient()

        return try {
            val outcome = api.syncLibrary(config, forceFull) { tracks, replaceAll, deletedIds ->
                db.upsertTracksPreservingCache(tracks, replaceAll, deletedIds)
            }

            val updated = config.copy(
                serverMode = if (outcome.usedPlugin) ServerMode.POWERFIN_PLUGIN else ServerMode.STANDARD_JELLYFIN,
                lastSyncCursor = outcome.newCursor.ifBlank { config.lastSyncCursor },
                lastSyncEpochMs = System.currentTimeMillis()
            )
            db.saveConfig(updated)

            // Notify Android SAF & Poweramp that the virtual library tree updated
            val rootUri = DocumentsContract.buildRootsUri("${applicationContext.packageName}.documents")
            applicationContext.contentResolver.notifyChange(rootUri, null)

            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        private const val KEY_FORCE_FULL = "force_full"
        private const val PERIODIC_WORK_NAME = "powerfin_periodic_sync"
        private const val ONE_SHOT_WORK_NAME = "powerfin_manual_sync"

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<LibrarySyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        fun enqueueNow(context: Context, forceFull: Boolean = false) {
            val req = OneTimeWorkRequestBuilder<LibrarySyncWorker>()
                .setInputData(Data.Builder().putBoolean(KEY_FORCE_FULL, forceFull).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                ONE_SHOT_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}

/**
 * Downloads specific tracks (active track + next tracks in album) into the permanent forever-cache.
 */
class TrackDownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val ids = inputData.getStringArray(KEY_TRACK_IDS) ?: return Result.success()
        val db = PowerfinDatabase.getInstance(applicationContext)
        val cache = TrackCacheManager(applicationContext)

        for (id in ids) {
            if (isStopped) break
            val track = db.getTrackById(id) ?: continue
            cache.downloadTrackToForeverCache(track)
        }
        return Result.success()
    }

    companion object {
        private const val KEY_TRACK_IDS = "track_ids"

        fun enqueueTracks(context: Context, trackIds: List<String>) {
            if (trackIds.isEmpty()) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val data = Data.Builder()
                .putStringArray(KEY_TRACK_IDS, trackIds.distinct().toTypedArray())
                .build()
            val req = OneTimeWorkRequestBuilder<TrackDownloadWorker>()
                .setConstraints(constraints)
                .setInputData(data)
                .build()
            WorkManager.getInstance(context).enqueue(req)
        }
    }
}

/**
 * Bulk offline downloader ("Cache Entire Library") that progressively downloads every uncached
 * song in the catalog up to the user's configured cache cap (or all songs when Unlimited is enabled).
 */
class FullLibraryCacheWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val db = PowerfinDatabase.getInstance(applicationContext)
        val cache = TrackCacheManager(applicationContext)
        val uncachedIds = db.getUncachedTrackIds(limit = 50_000)

        for (id in uncachedIds) {
            if (isStopped) break
            val cfg = db.loadConfig()
            if (cache.isCacheCapReached(cfg)) break
            val track = db.getTrackById(id) ?: continue
            cache.downloadTrackToForeverCache(track)
        }
        return Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "powerfin_cache_all"

        fun enqueue(context: Context, wifiOnly: Boolean = true) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<FullLibraryCacheWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.KEEP,
                req
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
        }
    }
}
