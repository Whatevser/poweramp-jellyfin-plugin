package com.powerfin.bridge.cache

import android.content.Context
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
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.TrackEntity
import com.powerfin.bridge.network.JellyfinApiClient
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
 * Manages Powerfin's persistent audio & cover cache with configurable retention policies:
 *  - FOREVER: keep all played/downloaded songs permanently.
 *  - MAX_SIZE_GB: cap total disk usage and evict least-recently played songs.
 *  - LAST_N_TRACKS: retain only the most recently played/cached N songs.
 *
 * CRITICAL ANDROID DETAIL:
 * Never stores permanent audio inside context.cacheDir (which Android silently evicts under
 * low storage). Uses getExternalFilesDir("audio_cache") with fallback to filesDir("audio_cache").
 */
class TrackCacheManager(private val context: Context) {
    private val db = PowerfinDatabase.getInstance(context)
    private val api = JellyfinApiClient()
    private val downloadLocks = ConcurrentHashMap<String, Any>()

    val audioCacheDir: File
        get() = (context.getExternalFilesDir("audio_cache") ?: File(context.filesDir, "audio_cache"))
            .apply { mkdirs() }

    val coverCacheDir: File
        get() = (context.getExternalFilesDir("cover_cache") ?: File(context.filesDir, "cover_cache"))
            .apply { mkdirs() }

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

    fun getOrFetchCoverFile(config: AppConfig, albumId: String): File? {
        val coverFile = File(coverCacheDir, "$albumId.jpg")
        if (coverFile.exists() && coverFile.length() > 0L) {
            return coverFile
        }
        if (!config.isConfigured) return null
        return if (api.downloadCover(config, albumId, coverFile)) coverFile else null
    }

    /**
     * Computes which currently cached tracks would be evicted if [candidateConfig] is applied.
     * Used by the UI to warn the user before applying tighter cache limits or importing settings.
     */
    fun computeTracksToEvict(candidateConfig: AppConfig): List<TrackEntity> {
        return when (candidateConfig.cachePolicy) {
            CachePolicy.FOREVER -> emptyList()

            CachePolicy.MAX_SIZE_GB -> {
                val maxBytes = candidateConfig.maxCacheGb.toLong().coerceAtLeast(1L) * 1024L * 1024L * 1024L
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

    /**
     * Returns true when bulk downloading should stop because the active cache cap is already full.
     */
    fun isCacheCapReached(config: AppConfig): Boolean {
        val stats = db.getStats()
        return when (config.cachePolicy) {
            CachePolicy.FOREVER -> false
            CachePolicy.MAX_SIZE_GB -> {
                val maxBytes = config.maxCacheGb.toLong().coerceAtLeast(1L) * 1024L * 1024L * 1024L
                stats.cachedBytes >= maxBytes
            }
            CachePolicy.LAST_N_TRACKS -> {
                stats.cachedTracks >= config.maxCachedTracks.coerceAtLeast(1)
            }
        }
    }

    /**
     * Opens a ParcelFileDescriptor for Poweramp:
     * - Tier 1 (Cached): Direct kernel ParcelFileDescriptor.open(file). Completely immune to background killing!
     * - Tier 2 (Uncached): Progressive burst-download proxy FD that downloads the entire file at max
     *   line speed into a temp file while serving Poweramp immediately, then commits permanently to disk.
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

        val storageManager = context.getSystemService(StorageManager::class.java)
            ?: throw IOException("StorageManager unavailable")

        val ext = resolveCacheExtension(config, track)
        val finalFile = File(audioCacheDir, "${track.id}.$ext")
        val partFile = File(audioCacheDir, "${track.id}.$ext.part")

        val callback = ProgressiveCacheProxyCallback(
            api = api,
            config = config,
            track = track,
            partFile = partFile,
            finalFile = finalFile,
            onCommitted = { committedFile ->
                db.markTrackCached(track.id, committedFile.absolutePath, committedFile.length())
                enforceCacheCapIfEnabled(db.loadConfig())
            }
        )

        return storageManager.openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_ONLY,
            callback,
            proxyHandler
        )
    }

    /**
     * Downloads a track completely in the background (used for next-track pre-caching,
     * direct-stream parallel caching, and "Cache All" bulk offline mode).
     */
    fun downloadTrackToForeverCache(track: TrackEntity): Boolean {
        if (getCachedAudioFile(track) != null) return true
        val config = db.loadConfig()
        if (!config.isConfigured) return false

        val lock = downloadLocks.computeIfAbsent(track.id) { Any() }
        synchronized(lock) {
            if (getCachedAudioFile(track) != null) return true

            val ext = resolveCacheExtension(config, track)
            val finalFile = File(audioCacheDir, "${track.id}.$ext")
            val tmpFile = File(audioCacheDir, "${track.id}.$ext.dl")

            return try {
                val request = api.buildAudioRequest(config, track)
                api.httpClientFor(config).newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return false
                    val body = resp.body ?: return false
                    FileOutputStream(tmpFile).use { out ->
                        body.byteStream().copyTo(out, bufferSize = 64 * 1024)
                    }
                }

                if (tmpFile.length() == 0L) {
                    tmpFile.delete()
                    return false
                }

                if (finalFile.exists()) finalFile.delete()
                if (!tmpFile.renameTo(finalFile)) {
                    tmpFile.copyTo(finalFile, overwrite = true)
                    tmpFile.delete()
                }

                db.markTrackCached(track.id, finalFile.absolutePath, finalFile.length())
                enforceCacheCapIfEnabled(config)

                // Also pre-fetch deduplicated album cover once
                if (track.hasCover) {
                    getOrFetchCoverFile(config, track.albumId)
                }
                true
            } catch (_: Exception) {
                tmpFile.delete()
                false
            } finally {
                downloadLocks.remove(track.id)
            }
        }
    }

    fun enforceCacheCapIfEnabled(config: AppConfig): Int {
        val victims = computeTracksToEvict(config)
        for (track in victims) {
            track.cachedPath?.let { path ->
                runCatching { File(path).delete() }
            }
            db.markTrackUncached(track.id)
        }
        return victims.size
    }

    fun clearAllCachedAudio() {
        audioCacheDir.listFiles()?.forEach { runCatching { it.delete() } }
        db.clearAllCacheFlags()
    }

    private fun resolveCacheExtension(config: AppConfig, track: TrackEntity): String {
        return when (config.preferredCodec.lowercase()) {
            "opus" -> "opus"
            "aac" -> "m4a"
            "mp3" -> "mp3"
            else -> track.container.lowercase().ifBlank { "mp3" }
        }
    }

    companion object {
        private val proxyThread = HandlerThread("PowerfinProxyFD").apply { start() }
        private val proxyHandler = Handler(proxyThread.looper)
        internal val burstExecutor: ExecutorService = Executors.newCachedThreadPool()
    }
}

/**
 * Progressive burst-download ProxyFileDescriptorCallback:
 * Immediately downloads the entire audio file at maximum network speed into [partFile],
 * serving Poweramp's read/seek calls directly out of [partFile] as bytes arrive.
 * Once 100% downloaded (typically 1-3s), atomically commits [partFile] -> [finalFile]
 * so the track is permanently cached according to the active CachePolicy.
 */
private class ProgressiveCacheProxyCallback(
    private val api: JellyfinApiClient,
    private val config: AppConfig,
    private val track: TrackEntity,
    private val partFile: File,
    private val finalFile: File,
    private val onCommitted: (File) -> Unit
) : ProxyFileDescriptorCallback() {

    private val lock = Object()
    private val downloadedBytes = AtomicLong(0L)
    private val totalBytes = AtomicLong(track.sizeBytes.takeIf { it > 0L } ?: -1L)
    private val downloadFinished = AtomicBoolean(false)
    private val downloadFailed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    @Volatile
    private var readerFile: RandomAccessFile? = null

    init {
        startBurstDownload()
    }

    private fun startBurstDownload() {
        TrackCacheManager.burstExecutor.execute {
            try {
                val request = api.buildAudioRequest(config, track)
                api.httpClientFor(config).newCall(request).execute().use { resp ->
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
                    }

                    val buffer = ByteArray(64 * 1024)
                    FileOutputStream(partFile).use { out ->
                        val input = body.byteStream()
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            out.write(buffer, 0, read)
                            out.flush()
                            downloadedBytes.addAndGet(read.toLong())
                            synchronized(lock) { lock.notifyAll() }
                        }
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
                markFailure()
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
        val deadline = System.currentTimeMillis() + 10_000L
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

        val activeFile = if (finalFile.exists()) finalFile else partFile
        if (!activeFile.exists()) {
            throw ErrnoException("onRead", OsConstants.ENOENT)
        }

        return try {
            val raf = ensureReader(activeFile)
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
    private fun ensureReader(file: File): RandomAccessFile {
        val current = readerFile
        if (current != null) {
            if (file == finalFile && partFile.exists().not()) {
                runCatching { current.close() }
                val fresh = RandomAccessFile(file, "r")
                readerFile = fresh
                return fresh
            }
            return current
        }
        val fresh = RandomAccessFile(file, "r")
        readerFile = fresh
        return fresh
    }

    override fun onRelease() {
        released.set(true)
        synchronized(lock) { lock.notifyAll() }
        synchronized(this) {
            runCatching { readerFile?.close() }
            readerFile = null
        }
    }
}
