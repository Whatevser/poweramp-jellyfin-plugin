package com.powerfin.bridge.workers

import android.content.Context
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
import androidx.work.workDataOf
import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.network.JellyfinApiClient
import com.powerfin.bridge.provider.PowerampScannerHelper
import java.util.concurrent.TimeUnit

/**
 * Syncs Jellyfin music catalog (using Powerfin Plugin delta-sync if present,
 * or standard Jellyfin 10.11/12.x paginated REST API otherwise), then prefetches
 * lightweight album artwork (no MP3s) so covers display offline.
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

            // Auto-clean cached audio/covers for tracks removed from Jellyfin
            runCatching { TrackCacheManager(applicationContext).removeRedundantCacheFiles() }

            val updated = config.copy(
                serverMode = if (outcome.usedPlugin) ServerMode.POWERFIN_PLUGIN else ServerMode.STANDARD_JELLYFIN,
                pluginVersion = outcome.pluginDiagnostic?.pluginVersion ?: config.pluginVersion,
                lastSyncCursor = outcome.newCursor.ifBlank { config.lastSyncCursor },
                lastSyncEpochMs = System.currentTimeMillis()
            )
            db.saveConfig(updated)

            if (updated.autoCacheAlbumArt) {
                CoverArtCacheWorker.enqueue(applicationContext)
            }

            PowerampScannerHelper.notifyCacheChanged(
                applicationContext,
                forceRescan = true,
                cause = "library_synced"
            )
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
 * Lightweight background worker that caches deduplicated album cover JPEGs (~30-60 KB per album)
 * without downloading any MP3/audio files, so album art always renders offline in Poweramp.
 */
class CoverArtCacheWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val cache = TrackCacheManager(applicationContext)
        val downloaded = cache.prefetchAllAlbumCovers(
            shouldStop = { isStopped },
            onProgress = { processed, total, newlyCached ->
                setProgressAsync(
                    workDataOf(
                        KEY_DONE to processed,
                        KEY_TOTAL to total,
                        KEY_NEWLY_CACHED to newlyCached
                    )
                )
            }
        )
        if (downloaded > 0) {
            PowerampScannerHelper.notifyCacheChanged(
                applicationContext,
                forceRescan = false,
                cause = "covers_cached"
            )
        }
        return Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "powerfin_cover_art_cache"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_NEWLY_CACHED = "newly_cached"

        fun enqueue(context: Context, replace: Boolean = false) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<CoverArtCacheWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                req
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
        }
    }
}

/**
 * Downloads specific tracks (active track + next tracks in album) into the offline audio cache.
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
        private const val PRECACHE_WORK_NAME = "powerfin_precache_next"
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
            WorkManager.getInstance(context).enqueueUniqueWork(
                PRECACHE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}

/**
 * Bulk offline downloader ("Cache Library") that progressively downloads uncached songs
 * up to the user's configured cache cap (or all songs when Forever is enabled).
 */
class FullLibraryCacheWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val db = PowerfinDatabase.getInstance(applicationContext)
        val cache = TrackCacheManager(applicationContext)
        val uncachedIds = db.getUncachedTrackIds(limit = 50_000)
        val total = uncachedIds.size
        var processed = 0

        setProgress(workDataOf(KEY_DONE to 0, KEY_TOTAL to total, KEY_CURRENT_TITLE to ""))

        for (id in uncachedIds) {
            if (isStopped) break
            val cfg = db.loadConfig()
            if (cache.isCacheCapReached(cfg)) break
            val track = db.getTrackById(id) ?: continue
            setProgress(
                workDataOf(
                    KEY_DONE to processed,
                    KEY_TOTAL to total,
                    KEY_CURRENT_TITLE to track.title
                )
            )
            cache.downloadTrackToForeverCache(track)
            processed++
            setProgress(
                workDataOf(
                    KEY_DONE to processed,
                    KEY_TOTAL to total,
                    KEY_CURRENT_TITLE to track.title
                )
            )
        }
        return Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "powerfin_cache_all"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_CURRENT_TITLE = "current_title"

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
