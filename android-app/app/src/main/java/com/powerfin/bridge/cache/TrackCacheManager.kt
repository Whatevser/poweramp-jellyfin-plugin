package com.powerfin.bridge.cache

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.CacheEvictionPreview
import com.powerfin.bridge.data.CachePolicy
import com.powerfin.bridge.data.CoverCacheStats
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.RedundantCacheStats
import com.powerfin.bridge.data.RedundantCleanupResult
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.data.TrackEntity
import com.powerfin.bridge.network.JellyfinApiClient
import com.powerfin.bridge.provider.PowerampScannerHelper
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Manages Powerfin's persistent offline audio & album art cache:
 *  - Audio cache respects the active [CachePolicy] (FOREVER, MAX_SIZE_MB, LAST_N_TRACKS).
 *  - Tracks exact cached codec (`original`, `opus:192`, `aac:192`, `mp3:192`) per cached track.
 *  - Album artwork cache stores lightweight deduplicated JPEGs (~30-60 KB per album) separately
 *    from audio files so album art displays reliably even when completely offline.
 *
 * CRITICAL ANDROID DETAIL:
 * Never stores permanent data inside context.cacheDir (which Android silently evicts under
 * low storage). Uses getExternalFilesDir(...) with fallback to filesDir.
 */
class TrackCacheManager(private val context: Context) {
    private val appContext = context.applicationContext
    private val db = PowerfinDatabase.getInstance(appContext)
    private val api = JellyfinApiClient()
    private val downloadLocks = ConcurrentHashMap<String, Any>()
    private val coverLocks = ConcurrentHashMap<String, Any>()

    val audioCacheDir: File by lazy {
        (appContext.getExternalFilesDir("audio_cache") ?: File(appContext.filesDir, "audio_cache"))
            .apply { mkdirs() }
    }

    val coverCacheDir: File by lazy {
        (appContext.getExternalFilesDir("cover_cache") ?: File(appContext.filesDir, "cover_cache"))
            .apply { mkdirs() }
    }

    fun isNetworkAvailable(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun getCachedAudioFile(track: TrackEntity): File? {
        if (track.isCached && !track.cachedPath.isNullOrBlank()) {
            val file = File(track.cachedPath)
            if (file.exists() && file.length() > 0L) {
                return file
            }
            db.markTrackUncached(track.id)
        }

        // Also check deterministic filename in case DB was rebuilt
        val ext = resolveCacheExtension(db.loadConfig(), track)
        val candidate = File(audioCacheDir, "${track.id}.$ext")
        if (candidate.exists() && candidate.length() > 0L) {
            db.markTrackCached(track.id, candidate.absolutePath, candidate.length(), track.cachedCodec)
            return candidate
        }
        return null
    }

    fun hasLocalCover(albumId: String, trackId: String? = null): Boolean {
        if (albumId.isNotBlank()) {
            val albumFile = File(coverCacheDir, "$albumId.jpg")
            if (albumFile.exists() && albumFile.length() > 0L) return true
        }
        if (!trackId.isNullOrBlank()) {
            val trackFile = File(coverCacheDir, "track_$trackId.jpg")
            if (trackFile.exists() && trackFile.length() > 0L) return true
        }
        return false
    }

    /**
     * Offline-first cover art lookup for a track:
     * 1. Local deduplicated album cover (`<albumId>.jpg`)
     * 2. Local track-specific cover (`track_<trackId>.jpg`)
     * 3. Embedded cover art extracted offline from the locally cached audio file (if cached)
     * 4. Remote download from Jellyfin (only if [allowNetwork] && online): tries albumId, then trackId.
     */
    fun getCoverFileForTrack(
        config: AppConfig,
        track: TrackEntity,
        allowNetwork: Boolean = true
    ): File? {
        val albumFile = if (track.albumId.isNotBlank()) File(coverCacheDir, "${track.albumId}.jpg") else null
        if (albumFile != null && albumFile.exists() && albumFile.length() > 0L) {
            return albumFile
        }
        val trackFile = File(coverCacheDir, "track_${track.id}.jpg")
        if (trackFile.exists() && trackFile.length() > 0L) {
            return trackFile
        }

        val localAudio = getCachedAudioFile(track)
        if (localAudio != null) {
            val dest = albumFile ?: trackFile
            extractEmbeddedArtToFile(localAudio, dest)?.let { return it }
        }

        if (!allowNetwork || !config.isConfigured || !isNetworkAvailable()) {
            return null
        }

        val lockKey = track.albumId.ifBlank { track.id }
        val lock = coverLocks.computeIfAbsent(lockKey) { Any() }
        synchronized(lock) {
            try {
                if (albumFile != null && albumFile.exists() && albumFile.length() > 0L) return albumFile
                if (trackFile.exists() && trackFile.length() > 0L) return trackFile

                if (albumFile != null && api.downloadCover(config, track.albumId, albumFile)) {
                    return albumFile
                }
                if (track.id != track.albumId && api.downloadCover(config, track.id, trackFile)) {
                    if (albumFile != null && !albumFile.exists()) {
                        runCatching { trackFile.copyTo(albumFile, overwrite = false) }
                    }
                    return trackFile
                }
                return null
            } finally {
                coverLocks.remove(lockKey)
            }
        }
    }

    /**
     * Offline-first cover art lookup for an album folder.
     */
    fun getCoverFileForAlbum(
        config: AppConfig,
        albumId: String,
        fallbackTrackId: String? = null,
        allowNetwork: Boolean = true
    ): File? {
        if (albumId.isBlank()) return null
        val albumFile = File(coverCacheDir, "$albumId.jpg")
        if (albumFile.exists() && albumFile.length() > 0L) {
            return albumFile
        }
        if (!fallbackTrackId.isNullOrBlank()) {
            val trackFile = File(coverCacheDir, "track_$fallbackTrackId.jpg")
            if (trackFile.exists() && trackFile.length() > 0L) {
                return trackFile
            }
            db.getTrackById(fallbackTrackId)?.let { track ->
                getCachedAudioFile(track)?.let { audio ->
                    extractEmbeddedArtToFile(audio, albumFile)?.let { return it }
                }
            }
        }

        if (!allowNetwork || !config.isConfigured || !isNetworkAvailable()) {
            return null
        }

        val lock = coverLocks.computeIfAbsent(albumId) { Any() }
        synchronized(lock) {
            try {
                if (albumFile.exists() && albumFile.length() > 0L) return albumFile
                if (api.downloadCover(config, albumId, albumFile)) {
                    return albumFile
                }
                if (!fallbackTrackId.isNullOrBlank() && fallbackTrackId != albumId) {
                    if (api.downloadCover(config, fallbackTrackId, albumFile)) {
                        return albumFile
                    }
                }
                return null
            } finally {
                coverLocks.remove(albumId)
            }
        }
    }

    /**
     * Prefetches lightweight deduplicated album covers for the synced catalog (never downloads audio).
     */
    fun prefetchAllAlbumCovers(
        shouldStop: () -> Boolean = { false },
        onProgress: (processed: Int, total: Int, newlyCached: Int) -> Unit = { _, _, _ -> }
    ): Int {
        val config = db.loadConfig()
        if (!config.isConfigured || !isNetworkAvailable()) return 0

        val albums = db.getAlbumsForCoverPrefetch()
        val total = albums.size
        var processed = 0
        var newlyCached = 0
        onProgress(0, total, 0)

        for ((albumId, fallbackTrackId) in albums) {
            if (shouldStop()) break
            if (!hasLocalCover(albumId, fallbackTrackId)) {
                val fetched = getCoverFileForAlbum(
                    config = config,
                    albumId = albumId,
                    fallbackTrackId = fallbackTrackId,
                    allowNetwork = true
                )
                if (fetched != null) {
                    newlyCached++
                }
            }
            processed++
            if (processed == total || processed % 3 == 0) {
                onProgress(processed, total, newlyCached)
            }
        }
        return newlyCached
    }

    fun getCoverCacheStats(): CoverCacheStats {
        val validAlbumIds = db.getAllAlbumIds()
        val totalAlbums = validAlbumIds.size
        val files = coverCacheDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg", ignoreCase = true) && f.length() > 0L }
            ?: emptyArray()
        val activeAlbumCovers = files.count { f ->
            val stem = f.name.substringBeforeLast('.')
            !stem.startsWith("track_") && stem in validAlbumIds
        }
        val totalBytes = files.sumOf { it.length() }
        return CoverCacheStats(
            cachedCovers = activeAlbumCovers.coerceAtMost(totalAlbums),
            totalAlbums = totalAlbums,
            coverBytes = totalBytes
        )
    }

    private fun extractEmbeddedArtToFile(audioFile: File, destFile: File): File? {
        return runCatching {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(audioFile.absolutePath)
                val pic = mmr.embeddedPicture ?: return null
                if (pic.isEmpty()) return null
                val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
                tmp.writeBytes(pic)
                if (tmp.renameTo(destFile)) destFile else {
                    tmp.copyTo(destFile, overwrite = true)
                    tmp.delete()
                    destFile
                }
            } finally {
                runCatching { mmr.release() }
            }
        }.getOrNull()
    }

    /**
     * Computes which currently cached tracks would be evicted if [candidateConfig] is applied.
     */
    fun computeTracksToEvict(candidateConfig: AppConfig): List<TrackEntity> {
        return when (candidateConfig.cachePolicy) {
            CachePolicy.FOREVER -> emptyList()

            CachePolicy.MAX_SIZE_MB -> {
                val maxBytes = candidateConfig.maxCacheMb.toLong()
                    .coerceIn(1L, AppConfig.MAX_CACHE_MB_LIMIT.toLong()) * 1024L * 1024L
                val lruTracks = db.getLeastRecentlyUsedCachedTracks()
                var currentBytes = lruTracks.sumOf { it.cachedSize }
                val toEvict = ArrayList<TrackEntity>()
                for (track in lruTracks) {
                    if (currentBytes <= maxBytes) break
                    toEvict.add(track)
                    currentBytes -= track.cachedSize
                }
                toEvict
            }

            CachePolicy.LAST_N_TRACKS -> {
                val maxTracks = candidateConfig.maxCachedTracks.coerceAtLeast(1)
                val lruTracks = db.getLeastRecentlyUsedCachedTracks()
                val excess = lruTracks.size - maxTracks
                if (excess <= 0) emptyList() else lruTracks.take(excess)
            }
        }
    }

    fun previewEviction(candidateConfig: AppConfig): CacheEvictionPreview {
        val victims = computeTracksToEvict(candidateConfig)
        return CacheEvictionPreview(
            tracksToDelete = victims.size,
            bytesToFree = victims.sumOf { it.cachedSize }
        )
    }

    fun isCacheCapReached(config: AppConfig): Boolean {
        val stats = db.getStats()
        return when (config.cachePolicy) {
            CachePolicy.FOREVER -> false
            CachePolicy.MAX_SIZE_MB -> {
                val maxBytes = config.maxCacheMb.toLong()
                    .coerceIn(1L, AppConfig.MAX_CACHE_MB_LIMIT.toLong()) * 1024L * 1024L
                stats.cachedBytes >= maxBytes
            }
            CachePolicy.LAST_N_TRACKS -> {
                stats.cachedTracks >= config.maxCachedTracks.coerceAtLeast(1)
            }
        }
    }

    /**
     * Fallback FD opener used only if a SAF client calls openDocument() directly (Poweramp uses
     * Dynamic URL live streaming via [com.powerfin.bridge.provider.LocalCachedAudioServer]).
     * Never uses FUSE ProxyFileDescriptor.
     */
    @Throws(IOException::class)
    fun openTrackFdFallback(track: TrackEntity): ParcelFileDescriptor {
        getCachedAudioFile(track)?.let { existing ->
            db.touchTrackAccess(track.id)
            return ParcelFileDescriptor.open(existing, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        if (!downloadTrackToForeverCache(track)) {
            throw IOException("Track is not cached and could not be downloaded")
        }

        val downloaded = db.getTrackById(track.id)?.let { getCachedAudioFile(it) }
            ?: getCachedAudioFile(track)
            ?: throw IOException("Downloaded track unavailable on disk")
        db.touchTrackAccess(track.id)
        return ParcelFileDescriptor.open(downloaded, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    fun downloadTrackToForeverCache(track: TrackEntity): Boolean {
        if (getCachedAudioFile(track) != null) {
            val cfg = db.loadConfig()
            runCatching { getCoverFileForTrack(cfg, track, allowNetwork = true) }
            return true
        }
        val config = db.loadConfig()
        if (!config.isConfigured || !isNetworkAvailable()) return false

        val lock = downloadLocks.computeIfAbsent(track.id) { Any() }
        synchronized(lock) {
            if (getCachedAudioFile(track) != null) return true

            val tmpFile = File(audioCacheDir, "${track.id}.${System.nanoTime()}.dl")
            var upstreamMime: String? = null
            var streamHeader: String? = null

            return try {
                val request = api.buildAudioRequest(config, track)
                api.httpClientFor(config).newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return false
                    upstreamMime = resp.header("Content-Type")?.substringBefore(';')?.trim()
                    streamHeader = resp.header("X-Powerfin-Stream")
                    val body = resp.body ?: return false
                    FileOutputStream(tmpFile).use { out ->
                        body.byteStream().copyTo(out, bufferSize = 64 * 1024)
                    }
                }

                if (tmpFile.length() == 0L) {
                    tmpFile.delete()
                    return false
                }

                val ext = resolveCacheExtension(config, track, upstreamMime)
                val finalFile = File(audioCacheDir, "${track.id}.$ext")
                if (finalFile.exists()) finalFile.delete()
                if (!tmpFile.renameTo(finalFile)) {
                    tmpFile.copyTo(finalFile, overwrite = true)
                    tmpFile.delete()
                }

                val cachedCodec = resolveCachedCodecTag(config, streamHeader)
                db.markTrackCached(track.id, finalFile.absolutePath, finalFile.length(), cachedCodec)
                enforceCacheCapIfEnabled(config)

                // Always cache album/track cover and embedded lyrics alongside the audio file
                runCatching { getCoverFileForTrack(config, track, allowNetwork = true) }
                if (track.hasLyrics && track.lyrics.isNullOrBlank()) {
                    runCatching {
                        api.fetchLyrics(config, track.id)?.let { db.updateTrackLyrics(track.id, it) }
                    }
                }
                PowerampScannerHelper.notifyCacheChanged(appContext, forceRescan = false, cause = "track_downloaded")
                true
            } catch (_: Exception) {
                tmpFile.delete()
                false
            } finally {
                downloadLocks.remove(track.id)
            }
        }
    }

    fun evictSingleTrack(trackId: String): Boolean {
        val track = db.getTrackById(trackId) ?: return false
        track.cachedPath?.let { path -> runCatching { File(path).delete() } }
        db.markTrackUncached(track.id)
        PowerampScannerHelper.notifyCacheChanged(appContext, forceRescan = true, cause = "track_evicted")
        return true
    }

    fun enforceCacheCapIfEnabled(config: AppConfig): Int {
        val victims = computeTracksToEvict(config)
        for (track in victims) {
            track.cachedPath?.let { path ->
                runCatching { File(path).delete() }
            }
            db.markTrackUncached(track.id)
        }
        if (victims.isNotEmpty()) {
            PowerampScannerHelper.notifyCacheChanged(appContext, forceRescan = true, cause = "cache_cap_enforced")
        }
        return victims.size
    }

    fun clearAllCachedAudio() {
        audioCacheDir.listFiles()?.forEach { runCatching { it.delete() } }
        db.clearAllCacheFlags()
        PowerampScannerHelper.notifyCacheChanged(appContext, forceRescan = true, cause = "cache_cleared")
    }

    fun clearCoverCache(): Int {
        val files = coverCacheDir.listFiles { f -> f.isFile } ?: emptyArray()
        var deleted = 0
        for (file in files) {
            if (runCatching { file.delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        return deleted
    }

    /**
     * Inspects `audio_cache/` and `cover_cache/` for files that no longer belong to any track/album
     * in the synced Jellyfin catalog, stale duplicate extensions, or abandoned `.dl`/`.part` files.
     */
    fun scanRedundantCache(): RedundantCacheStats {
        val report = findRedundantFiles(
            audioDir = audioCacheDir,
            coverDir = coverCacheDir,
            validTrackIds = db.getAllTrackIds(),
            validAlbumIds = db.getAllAlbumIds(),
            activeCachedPaths = db.getActiveCachedPaths(),
            trackToAlbumMap = db.getTrackToAlbumMap()
        )
        return RedundantCacheStats(
            redundantAudioFiles = report.audioFiles.size,
            redundantCoverFiles = report.coverFiles.size,
            staleTempFiles = report.tempFiles.size,
            redundantBytes = report.totalBytes
        )
    }

    /**
     * Deletes all orphaned cached audio files (tracks removed from Jellyfin), orphaned/duplicate/corrupt
     * album art files, duplicate stale audio extensions, and abandoned `.dl`/`.part` temp files.
     */
    fun removeRedundantCacheFiles(): RedundantCleanupResult {
        val report = findRedundantFiles(
            audioDir = audioCacheDir,
            coverDir = coverCacheDir,
            validTrackIds = db.getAllTrackIds(),
            validAlbumIds = db.getAllAlbumIds(),
            activeCachedPaths = db.getActiveCachedPaths(),
            trackToAlbumMap = db.getTrackToAlbumMap()
        )
        var removedAudio = 0
        var removedCovers = 0
        var removedTemp = 0
        var freedBytes = 0L

        for (file in report.audioFiles) {
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                removedAudio++
                freedBytes += size
            }
        }
        for (file in report.coverFiles) {
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                removedCovers++
                freedBytes += size
            }
        }
        for (file in report.tempFiles) {
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                removedTemp++
                freedBytes += size
            }
        }
        return RedundantCleanupResult(
            removedAudioFiles = removedAudio,
            removedCoverFiles = removedCovers,
            removedTempFiles = removedTemp,
            freedBytes = freedBytes
        )
    }

    fun createStreamingPartFile(config: AppConfig, track: TrackEntity, upstreamMimeType: String? = null): File {
        val ext = resolveCacheExtension(config, track, upstreamMimeType)
        return File(audioCacheDir, "${track.id}.$ext.${System.nanoTime()}.part")
    }

    fun commitStreamedAudioFile(
        config: AppConfig,
        track: TrackEntity,
        partFile: File,
        upstreamMimeType: String? = null,
        cachedCodec: String = ""
    ): File? {
        if (!partFile.exists() || partFile.length() <= 0L) {
            runCatching { partFile.delete() }
            return null
        }

        val lock = downloadLocks.computeIfAbsent(track.id) { Any() }
        return synchronized(lock) {
            try {
                getCachedAudioFile(track)?.let { existing ->
                    runCatching { partFile.delete() }
                    return@synchronized existing
                }
                val ext = resolveCacheExtension(config, track, upstreamMimeType)
                val finalFile = File(audioCacheDir, "${track.id}.$ext")
                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                db.markTrackCached(track.id, finalFile.absolutePath, finalFile.length(), cachedCodec)
                backgroundExecutor.execute {
                    runCatching { enforceCacheCapIfEnabled(db.loadConfig()) }
                    runCatching { getCoverFileForTrack(config, track, allowNetwork = true) }
                    if (track.hasLyrics && track.lyrics.isNullOrBlank()) {
                        runCatching {
                            api.fetchLyrics(config, track.id)?.let { db.updateTrackLyrics(track.id, it) }
                        }
                    }
                }
                PowerampScannerHelper.notifyCacheChanged(appContext, forceRescan = false, cause = "track_stream_cached")
                finalFile
            } catch (_: Exception) {
                runCatching { partFile.delete() }
                null
            } finally {
                downloadLocks.remove(track.id)
            }
        }
    }

    private fun resolveCacheExtension(
        config: AppConfig,
        track: TrackEntity,
        upstreamMimeType: String? = null
    ): String {
        val mimeExt = when (upstreamMimeType?.lowercase()) {
            "audio/ogg", "audio/opus" -> if (config.preferredCodec.equals("opus", ignoreCase = true)) "opus" else "ogg"
            "audio/mp4", "audio/aac", "audio/x-m4a" -> "m4a"
            "audio/mpeg" -> "mp3"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/wav", "audio/x-wav" -> "wav"
            else -> null
        }
        if (mimeExt != null) return mimeExt

        if (config.serverMode != ServerMode.POWERFIN_PLUGIN) {
            return track.container.lowercase().ifBlank { "mp3" }
        }
        return when (config.preferredCodec.lowercase()) {
            "opus" -> "m4a"
            "aac" -> "m4a"
            "mp3" -> "mp3"
            else -> track.container.lowercase().ifBlank { "mp3" }
        }
    }

    internal data class RedundantFilesScan(
        val audioFiles: List<File>,
        val coverFiles: List<File>,
        val tempFiles: List<File>,
        val totalBytes: Long
    )

    companion object {
        private val backgroundExecutor: ExecutorService by lazy { Executors.newCachedThreadPool() }
        private const val STALE_TEMP_AGE_MS = 10L * 60L * 1000L

        /**
         * Pure filesystem orphan detector (JVM unit-testable without Android Context).
         */
        internal fun findRedundantFiles(
            audioDir: File,
            coverDir: File,
            validTrackIds: Set<String>,
            validAlbumIds: Set<String>,
            activeCachedPaths: Set<String>,
            trackToAlbumMap: Map<String, String> = emptyMap(),
            nowMs: Long = System.currentTimeMillis()
        ): RedundantFilesScan {
            val orphanAudio = ArrayList<File>()
            val orphanCovers = ArrayList<File>()
            val staleTemps = ArrayList<File>()
            var totalBytes = 0L

            val activeCanonical = activeCachedPaths.mapTo(HashSet()) { File(it).name }

            audioDir.listFiles()?.filter { it.isFile }?.forEach { file ->
                val name = file.name
                val isTemp = name.endsWith(".part", ignoreCase = true) ||
                    name.endsWith(".dl", ignoreCase = true) ||
                    name.endsWith(".tmp", ignoreCase = true)
                if (isTemp) {
                    val ageMs = (nowMs - file.lastModified()).coerceAtLeast(0L)
                    if (ageMs >= STALE_TEMP_AGE_MS) {
                        staleTemps.add(file)
                        totalBytes += file.length()
                    }
                    return@forEach
                }

                val trackId = name.substringBefore('.')
                val isMissingFromCatalog = trackId.isBlank() || trackId !in validTrackIds
                // If track still exists AND has an active cached file under a different extension, this file is redundant
                val isSupersededDuplicate = !isMissingFromCatalog &&
                    activeCanonical.any { it.startsWith("$trackId.") } &&
                    name !in activeCanonical

                if (isMissingFromCatalog || isSupersededDuplicate) {
                    orphanAudio.add(file)
                    totalBytes += file.length()
                }
            }

            val coverFiles = coverDir.listFiles()?.filter { it.isFile }.orEmpty()
            val activeAlbumCoverIds = coverFiles.mapNotNullTo(HashSet()) { file ->
                val name = file.name
                if (!name.endsWith(".jpg", ignoreCase = true) || file.length() <= 0L) return@mapNotNullTo null
                val stem = name.substringBeforeLast('.')
                if (!stem.startsWith("track_") && stem in validAlbumIds) stem else null
            }

            coverFiles.forEach { file ->
                val name = file.name
                if (name.endsWith(".tmp", ignoreCase = true)) {
                    val ageMs = (nowMs - file.lastModified()).coerceAtLeast(0L)
                    if (ageMs >= STALE_TEMP_AGE_MS) {
                        staleTemps.add(file)
                        totalBytes += file.length()
                    }
                    return@forEach
                }
                if (!name.endsWith(".jpg", ignoreCase = true) || file.length() <= 0L) {
                    orphanCovers.add(file)
                    totalBytes += file.length()
                    return@forEach
                }

                val stem = name.substringBeforeLast('.')
                val redundant = if (stem.startsWith("track_")) {
                    val trackId = stem.removePrefix("track_")
                    val trackMissing = trackId.isBlank() || trackId !in validTrackIds
                    // If the parent album already has an active deduplicated `<albumId>.jpg`,
                    // `track_<trackId>.jpg` is never read and is pure duplicate album art.
                    val duplicatedByAlbumCover = !trackMissing &&
                        (trackToAlbumMap[trackId]?.let { it in activeAlbumCoverIds } == true)
                    trackMissing || duplicatedByAlbumCover
                } else {
                    stem.isBlank() || stem !in validAlbumIds
                }
                if (redundant) {
                    orphanCovers.add(file)
                    totalBytes += file.length()
                }
            }

            return RedundantFilesScan(
                audioFiles = orphanAudio,
                coverFiles = orphanCovers,
                tempFiles = staleTemps,
                totalBytes = totalBytes
            )
        }

        /**
         * Determines the exact `cached_codec` tag stored alongside a cached file:
         *  - "original" when served untouched (standard API, codec=original, or server fallback)
         *  - "<codec>:<bitrate>" (e.g. "opus:192", "aac:192", "mp3:192") when transcoded by the plugin
         */
        fun resolveCachedCodecTag(config: AppConfig, streamHeader: String?): String {
            if (streamHeader.equals("original", ignoreCase = true)) {
                return "original"
            }
            val pref = config.preferredCodec.trim().lowercase()
            if (config.serverMode == ServerMode.POWERFIN_PLUGIN && pref.isNotBlank() && pref != "original") {
                return "$pref:${config.preferredBitrateKbps}"
            }
            return "original"
        }

        fun resolveMimeTypeForFile(file: File, fallbackMime: String): String {
            return when (file.extension.lowercase()) {
                "opus" -> "audio/ogg"
                "ogg", "oga" -> "audio/ogg"
                "m4a", "mp4", "aac", "alac" -> "audio/mp4"
                "mp3" -> "audio/mpeg"
                "flac" -> "audio/flac"
                "wav" -> "audio/wav"
                "wv" -> "audio/x-wavpack"
                "wma" -> "audio/x-ms-wma"
                "aiff", "aif" -> "audio/aiff"
                else -> fallbackMime.ifBlank { "audio/mpeg" }
            }
        }
    }
}
