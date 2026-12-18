package com.powerfin.bridge.cache

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.CacheEvictionPreview
import com.powerfin.bridge.data.CachePolicy
import com.powerfin.bridge.data.CoverCacheStats
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.ServerMode
import com.powerfin.bridge.data.TrackEntity
import com.powerfin.bridge.network.JellyfinApiClient
import com.powerfin.bridge.provider.PowerampScannerHelper
import okhttp3.Call
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages Powerfin's persistent offline audio & album art cache:
 *  - Audio cache respects the active [CachePolicy] (FOREVER, MAX_SIZE_MB, LAST_N_TRACKS).
 *  - Album artwork cache stores lightweight deduplicated JPEGs (~30-60 KB per album) separately
 *    from MP3s so album art displays reliably even when completely offline.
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
            db.markTrackCached(track.id, candidate.absolutePath, candidate.length())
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

        // Try offline extraction from embedded tags if the audio file is already cached on disk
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
                    // Also mirror under albumId if album had no separate cover so album folders get art too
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
            // Try offline embedded art from cached fallback track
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
     * Prefetches lightweight deduplicated album covers for the synced catalog (never downloads MP3s).
     * Reports `(processed, total, newlyCached)` via [onProgress].
     * Returns the number of covers newly downloaded.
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
        val totalAlbums = db.getStats().totalAlbums
        val files = coverCacheDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") && f.length() > 0L }
            ?: emptyArray()
        val albumCoverCount = files.count { !it.name.startsWith("track_") }
        val totalBytes = files.sumOf { it.length() }
        return CoverCacheStats(
            cachedCovers = albumCoverCount.coerceAtMost(totalAlbums.coerceAtLeast(albumCoverCount)),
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
     * Opens a ParcelFileDescriptor for Poweramp:
     * - Tier 1 (Cached): Direct kernel ParcelFileDescriptor.open(file). 100% offline & anti-kill!
     * - Tier 2 (Uncached): Progressive burst-download proxy FD that downloads the full file at max
     *   line speed into a temp file while serving Poweramp immediately, then commits permanently to disk
     *   and caches the track's album cover.
     */
    @Throws(IOException::class)
    fun openTrackForPoweramp(track: TrackEntity): ParcelFileDescriptor {
        val existing = getCachedAudioFile(track)
        if (existing != null) {
            db.touchTrackAccess(track.id)
            return ParcelFileDescriptor.open(existing, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        val config = db.loadConfig()
        if (!config.isConfigured) {
            throw IOException("Powerfin server is not configured")
        }
        if (!isNetworkAvailable()) {
            throw IOException("Track is not cached and device is offline")
        }

        val storageManager = appContext.getSystemService(StorageManager::class.java)
            ?: throw IOException("StorageManager unavailable")

        val ext = resolveCacheExtension(config, track)
        val finalFile = File(audioCacheDir, "${track.id}.$ext")
        val partFile = File(audioCacheDir, "${track.id}.$ext.${System.nanoTime()}.part")
        val isTranscoding = config.serverMode == ServerMode.POWERFIN_PLUGIN &&
            !config.preferredCodec.equals("original", ignoreCase = true)

        val callback = ProgressiveCacheProxyCallback(
            api = api,
            config = config,
            track = track,
            isTranscoding = isTranscoding,
            partFile = partFile,
            finalFile = finalFile,
            onCommitted = { committedFile ->
                db.markTrackCached(track.id, committedFile.absolutePath, committedFile.length())
                enforceCacheCapIfEnabled(db.loadConfig())
                burstExecutor.execute {
                    runCatching { getCoverFileForTrack(config, track, allowNetwork = true) }
                }
                PowerampScannerHelper.notifyCacheChanged(appContext, forceRescan = false, cause = "track_cached")
            }
        )

        return storageManager.openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_ONLY,
            callback,
            proxyHandler
        )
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

            return try {
                val request = api.buildAudioRequest(config, track)
                api.httpClientFor(config).newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return false
                    upstreamMime = resp.header("Content-Type")?.substringBefore(';')?.trim()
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

                db.markTrackCached(track.id, finalFile.absolutePath, finalFile.length())
                enforceCacheCapIfEnabled(config)

                // Always cache album/track cover alongside the audio file
                runCatching { getCoverFileForTrack(config, track, allowNetwork = true) }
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

    fun createStreamingPartFile(config: AppConfig, track: TrackEntity, upstreamMimeType: String? = null): File {
        val ext = resolveCacheExtension(config, track, upstreamMimeType)
        return File(audioCacheDir, "${track.id}.$ext.${System.nanoTime()}.part")
    }

    fun commitStreamedAudioFile(
        config: AppConfig,
        track: TrackEntity,
        partFile: File,
        upstreamMimeType: String? = null
    ): Boolean {
        if (!partFile.exists() || partFile.length() <= 0L) {
            runCatching { partFile.delete() }
            return false
        }

        val lock = downloadLocks.computeIfAbsent(track.id) { Any() }
        return synchronized(lock) {
            try {
                if (getCachedAudioFile(track) != null) {
                    runCatching { partFile.delete() }
                    return@synchronized true
                }
                val ext = resolveCacheExtension(config, track, upstreamMimeType)
                val finalFile = File(audioCacheDir, "${track.id}.$ext")
                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                db.markTrackCached(track.id, finalFile.absolutePath, finalFile.length())
                enforceCacheCapIfEnabled(db.loadConfig())
                burstExecutor.execute {
                    runCatching { getCoverFileForTrack(config, track, allowNetwork = true) }
                }
                PowerampScannerHelper.notifyCacheChanged(appContext, forceRescan = false, cause = "track_stream_cached")
                true
            } catch (_: Exception) {
                runCatching { partFile.delete() }
                false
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
            "opus" -> "opus"
            "aac" -> "m4a"
            "mp3" -> "mp3"
            else -> track.container.lowercase().ifBlank { "mp3" }
        }
    }

    companion object {
        private val proxyThread: HandlerThread by lazy { HandlerThread("PowerfinProxyFD").apply { start() } }
        private val proxyHandler: Handler by lazy { Handler(proxyThread.looper) }
        internal val burstExecutor: ExecutorService by lazy { Executors.newCachedThreadPool() }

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

private class ProgressiveCacheProxyCallback(
    private val api: JellyfinApiClient,
    private val config: AppConfig,
    private val track: TrackEntity,
    private val isTranscoding: Boolean,
    private val partFile: File,
    private val finalFile: File,
    private val onCommitted: (File) -> Unit
) : ProxyFileDescriptorCallback() {

    private val lock = Object()
    private val downloadedBytes = AtomicLong(0L)
    // Never pre-seed original track.sizeBytes when transcoding — the transcoded Opus/AAC/MP3
    // file is much smaller, and feeding the original size makes Ogg/MP4 demuxers seek past EOF.
    private val totalBytes = AtomicLong(if (!isTranscoding && track.sizeBytes > 0L) track.sizeBytes else -1L)
    private val downloadFinished = AtomicBoolean(false)
    private val downloadFailed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var readerFile: RandomAccessFile? = null

    @Volatile
    private var readerIsFinal: Boolean = false

    init {
        startBurstDownload()
    }

    private fun startBurstDownload() {
        TrackCacheManager.burstExecutor.execute {
            try {
                val request = api.buildAudioRequest(config, track)
                val call = api.httpClientFor(config).newCall(request)
                activeCall = call
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        markFailure()
                        return@execute
                    }
                    val body = resp.body ?: run {
                        markFailure()
                        return@execute
                    }
                    val contentLength = body.contentLength()
                    if (contentLength > 0L) {
                        totalBytes.set(contentLength)
                        synchronized(lock) { lock.notifyAll() }
                    }

                    val buffer = ByteArray(32 * 1024)
                    FileOutputStream(partFile).use { out ->
                        val input = body.byteStream()
                        while (!released.get()) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            out.write(buffer, 0, read)
                            out.flush()
                            downloadedBytes.addAndGet(read.toLong())
                            synchronized(lock) { lock.notifyAll() }
                        }
                    }

                    if (released.get()) {
                        runCatching { partFile.delete() }
                        downloadFinished.set(true)
                        synchronized(lock) { lock.notifyAll() }
                        return@execute
                    }

                    val finalLen = partFile.length()
                    if (finalLen > 0L) {
                        totalBytes.set(finalLen)
                        if (finalFile.exists()) finalFile.delete()
                        if (partFile.renameTo(finalFile)) {
                            onCommitted(finalFile)
                        } else {
                            partFile.copyTo(finalFile, overwrite = true)
                            partFile.delete()
                            onCommitted(finalFile)
                        }
                    }
                    downloadFinished.set(true)
                    synchronized(lock) { lock.notifyAll() }
                }
            } catch (_: Exception) {
                runCatching { partFile.delete() }
                markFailure()
            } finally {
                activeCall = null
            }
        }
    }

    private fun markFailure() {
        downloadFailed.set(true)
        downloadFinished.set(true)
        synchronized(lock) { lock.notifyAll() }
    }

    @Throws(ErrnoException::class)
    override fun onGetSize(): Long {
        val deadline = System.currentTimeMillis() + 45_000L
        synchronized(lock) {
            while (totalBytes.get() <= 0L && !downloadFinished.get() && !released.get()) {
                val waitMs = deadline - System.currentTimeMillis()
                if (waitMs <= 0L) break
                try {
                    lock.wait(waitMs.coerceAtMost(250L))
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        val known = totalBytes.get()
        if (known > 0L) return known
        if (downloadFinished.get() && finalFile.exists()) return finalFile.length()
        if (downloadFailed.get()) throw ErrnoException("onGetSize", OsConstants.EIO)
        return downloadedBytes.get().coerceAtLeast(0L)
    }

    @Throws(ErrnoException::class)
    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        if (released.get()) throw ErrnoException("onRead", OsConstants.EBADF)
        val neededEnd = offset + size
        val deadline = System.currentTimeMillis() + 25_000L

        synchronized(lock) {
            while (downloadedBytes.get() < neededEnd && !downloadFinished.get() && !released.get()) {
                val waitMs = deadline - System.currentTimeMillis()
                if (waitMs <= 0L) break
                try {
                    lock.wait(waitMs.coerceAtMost(150L))
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        if (downloadFailed.get() && downloadedBytes.get() <= offset) {
            throw ErrnoException("onRead", OsConstants.EIO)
        }

        val usingFinal = finalFile.exists()
        val activeFile = if (usingFinal) finalFile else partFile
        if (!activeFile.exists()) {
            throw ErrnoException("onRead", OsConstants.ENOENT)
        }

        return try {
            val raf = ensureReader(activeFile, usingFinal)
            val fileLen = raf.length()
            if (offset >= fileLen) {
                0
            } else {
                raf.seek(offset)
                val toRead = minOf(size.toLong(), fileLen - offset).toInt()
                raf.read(data, 0, toRead).coerceAtLeast(0)
            }
        } catch (_: IOException) {
            throw ErrnoException("onRead", OsConstants.EIO)
        }
    }

    @Synchronized
    private fun ensureReader(file: File, isFinal: Boolean): RandomAccessFile {
        val current = readerFile
        if (current != null) {
            // Reopen ONCE when transitioning from .part to finalFile
            if (isFinal && !readerIsFinal) {
                runCatching { current.close() }
                val fresh = RandomAccessFile(file, "r")
                readerFile = fresh
                readerIsFinal = true
                return fresh
            }
            return current
        }
        val fresh = RandomAccessFile(file, "r")
        readerFile = fresh
        readerIsFinal = isFinal
        return fresh
    }

    override fun onRelease() {
        released.set(true)
        activeCall?.cancel()
        synchronized(lock) { lock.notifyAll() }
        synchronized(this) {
            runCatching { readerFile?.close() }
            readerFile = null
            readerIsFinal = false
        }
    }
}
