package com.powerfin.bridge.provider

import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.provider.MediaStore
import android.util.Log
import com.powerfin.bridge.R
import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.AppConfig
import com.powerfin.bridge.data.CachedTracksSort
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.TrackEntity
import com.powerfin.bridge.network.JellyfinApiClient
import java.io.File
import java.io.FileNotFoundException
import java.net.URLEncoder

/**
 * Android DocumentsProvider + Official Poweramp Track Provider running in an isolated :provider process.
 *
 * Single canonical virtual folder layout exposed to Poweramp (strictly 1:1 by album_id — zero duplicates
 * even when multi-artist/featured tracks share an album):
 *   root
 *   ├── Library/<Album — Artist>/<FileName>        (immutable canonical identity for every track)
 *   ├── Cached Offline.m3u8                        (dynamic playlist ordered by most recent; entries: track%3A<id>)
 *   └── Favorites.m3u8                             (dynamic playlist of Jellyfin favorites; entries: track%3A<id>)
 *
 * Track metadata (documentId, displayName, title, lastModified, size, url) NEVER mutates when a song
 * transitions between uncached, cached, and evicted — preserving Poweramp's Recently Played,
 * Recently Added, play counts, ratings, and user-created playlists.
 */
class PowerfinDocumentsProvider : DocumentsProvider() {

    private lateinit var db: PowerfinDatabase
    private lateinit var cacheManager: TrackCacheManager
    private lateinit var traceStore: PlaybackTraceStore
    private lateinit var localAudioServer: LocalCachedAudioServer
    private val api = JellyfinApiClient()
    private val appUpdatedMs: Long by lazy {
        val ctx = context ?: return@lazy 0L
        runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
    }

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        val appCtx = ctx.applicationContext
        db = PowerfinDatabase.getInstance(appCtx)
        cacheManager = TrackCacheManager(appCtx)
        traceStore = PlaybackTraceStore.forContext(appCtx)
        localAudioServer = LocalCachedAudioServer(
            db = db,
            cacheManager = cacheManager,
            api = api,
            traceStore = traceStore,
            bridgeLifecycle = object : PlaybackBridgeLifecycle {
                override fun onTransferStarted(trackTitle: String, trackDurationMs: Long) {
                    PlaybackBridgeService.onTransferStarted(appCtx, trackTitle, trackDurationMs, traceStore)
                }

                override fun onTransferFinished() {
                    PlaybackBridgeService.onTransferFinished()
                }
            },
            batteryUnrestrictedProvider = { PlaybackBridgeService.isBatteryOptimizationIgnored(appCtx) }
        )
        return true
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cols = projection ?: DEFAULT_ROOT_PROJECTION
        val cursor = MatrixCursor(cols)
        return try {
            val config = db.loadConfig()
            val row = cursor.newRow()
            for (col in cols) {
                when (col) {
                    Root.COLUMN_ROOT_ID -> row.add(ROOT_ID)
                    Root.COLUMN_DOCUMENT_ID -> row.add(DOC_ROOT)
                    Root.COLUMN_TITLE -> row.add("Powerfin (${config.serverName.ifBlank { "Jellyfin" }})")
                    Root.COLUMN_SUMMARY -> row.add(
                        if (config.isConfigured) config.serverMode.label else "Open Powerfin to sign in"
                    )
                    Root.COLUMN_FLAGS -> row.add(Root.FLAG_SUPPORTS_IS_CHILD)
                    Root.COLUMN_ICON -> row.add(R.drawable.ic_launcher_vector)
                    Root.COLUMN_MIME_TYPES -> row.add("audio/*")
                    else -> row.add(null)
                }
            }
            cursor
        } catch (th: Throwable) {
            Log.e(TAG, "queryRoots failed", th)
            cursor
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val cols = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val cursor = MatrixCursor(cols)
        return try {
            val config = db.loadConfig()
            val catalogTs = stableCatalogTimestamp(config)
            val cacheTs = stableCacheTimestamp(config)

            when {
                documentId == DOC_ROOT -> addDirectoryRow(
                    cursor, cols, DOC_ROOT, "Powerfin Library",
                    hasSubdirs = true, hasThumb = false, lastModifiedMs = maxOf(catalogTs, cacheTs)
                )
                documentId == DOC_LIBRARY -> addDirectoryRow(
                    cursor, cols, DOC_LIBRARY, LIBRARY_DIR_NAME,
                    hasSubdirs = true, hasThumb = false, lastModifiedMs = catalogTs
                )
                documentId == DOC_CACHED_PLAYLIST -> addPlaylistRow(
                    cursor, cols, DOC_CACHED_PLAYLIST, CACHED_PLAYLIST_DISPLAY_NAME, cacheTs
                )
                documentId == DOC_FAVORITES_PLAYLIST -> addPlaylistRow(
                    cursor, cols, DOC_FAVORITES_PLAYLIST, FAVORITES_PLAYLIST_DISPLAY_NAME, catalogTs
                )
                documentId.startsWith(PREFIX_ALBUM) -> {
                    val albumId = documentId.removePrefix(PREFIX_ALBUM)
                    val summary = db.getAlbumSummary(albumId)
                    val albumTs = maxOf(summary?.lastModifiedMs ?: 0L, catalogTs)
                    val displayName = PowerfinCanonicalPaths.albumFolderDisplayNameFor(
                        album = summary?.album.orEmpty(),
                        albumArtist = summary?.albumArtist.orEmpty()
                    )
                    addDirectoryRow(
                        cursor, cols, documentId, displayName,
                        hasSubdirs = false, hasThumb = true, lastModifiedMs = albumTs
                    )
                }
                documentId.startsWith(PREFIX_TRACK) -> {
                    val trackId = documentId.removePrefix(PREFIX_TRACK)
                    val track = db.getTrackById(trackId)
                    if (track != null) {
                        val wantsLyrics = projection != null && (
                            projection.contains(PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS) ||
                                projection.contains(PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS_SYNCED)
                            )
                        val displayNameOverride = if (config.cleanTrackDisplayNames) {
                            PowerfinCanonicalPaths.computeAlbumDisplayNames(
                                tracks = db.getTracksInAlbum(track.albumId),
                                cleanNames = true
                            )[track.id]
                        } else null
                        addTrackRow(
                            cursor = cursor,
                            cols = cols,
                            config = config,
                            docId = documentId,
                            track = track,
                            includeLyrics = wantsLyrics,
                            displayNameOverride = displayNameOverride
                        )
                    }
                }
            }
            cursor
        } catch (th: Throwable) {
            Log.e(TAG, "queryDocument($documentId) failed", th)
            cursor
        }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val cols = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val cursor = MatrixCursor(cols)
        return try {
            val config = db.loadConfig()
            val catalogTs = stableCatalogTimestamp(config)
            val cacheTs = stableCacheTimestamp(config)

            when {
                parentDocumentId == DOC_ROOT -> {
                    addDirectoryRow(
                        cursor, cols, DOC_LIBRARY, LIBRARY_DIR_NAME,
                        hasSubdirs = true, hasThumb = false, lastModifiedMs = catalogTs
                    )
                    if (db.hasAnyCachedTracks()) {
                        addPlaylistRow(cursor, cols, DOC_CACHED_PLAYLIST, CACHED_PLAYLIST_DISPLAY_NAME, cacheTs)
                    }
                    if (db.hasAnyFavoriteTracks()) {
                        addPlaylistRow(cursor, cols, DOC_FAVORITES_PLAYLIST, FAVORITES_PLAYLIST_DISPLAY_NAME, catalogTs)
                    }
                }
                parentDocumentId == DOC_LIBRARY -> {
                    for (album in db.getAllAlbumsWithLastModified()) {
                        val displayName = PowerfinCanonicalPaths.albumFolderDisplayNameFor(
                            album = album.album,
                            albumArtist = album.albumArtist
                        )
                        addDirectoryRow(
                            cursor, cols, PREFIX_ALBUM + album.albumId, displayName,
                            hasSubdirs = false, hasThumb = true, lastModifiedMs = maxOf(album.lastModifiedMs, catalogTs)
                        )
                    }
                }
                parentDocumentId.startsWith(PREFIX_ALBUM) -> {
                    val albumId = parentDocumentId.removePrefix(PREFIX_ALBUM)
                    val albumTracks = db.getTracksInAlbum(albumId)
                    val displayNames = PowerfinCanonicalPaths.computeAlbumDisplayNames(
                        tracks = albumTracks,
                        cleanNames = config.cleanTrackDisplayNames
                    )
                    for (track in albumTracks) {
                        addTrackRow(
                            cursor = cursor,
                            cols = cols,
                            config = config,
                            docId = PREFIX_TRACK + track.id,
                            track = track,
                            includeLyrics = false,
                            displayNameOverride = displayNames[track.id]
                        )
                    }
                }
            }
            cursor
        } catch (th: Throwable) {
            Log.e(TAG, "queryChildDocuments($parentDocumentId) failed", th)
            cursor
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        if (parentDocumentId == DOC_ROOT) return true
        if (parentDocumentId == DOC_LIBRARY &&
            (documentId.startsWith(PREFIX_ALBUM) || documentId.startsWith(PREFIX_TRACK))
        ) return true
        if (parentDocumentId.startsWith(PREFIX_ALBUM) && documentId.startsWith(PREFIX_TRACK)) return true
        return false
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        signal?.throwIfCanceled()

        if (documentId == DOC_CACHED_PLAYLIST) {
            return openPlaylistDocument("cached_offline.m3u8", db.getCachedTracks(CachedTracksSort.MOST_RECENT))
        }
        if (documentId == DOC_FAVORITES_PLAYLIST) {
            return openPlaylistDocument("favorites.m3u8", db.getFavoriteTracks())
        }

        if (!documentId.startsWith(PREFIX_TRACK)) {
            throw FileNotFoundException("Not a playable track: $documentId")
        }
        val trackId = documentId.removePrefix(PREFIX_TRACK)
        val track = db.getTrackById(trackId)
            ?: throw FileNotFoundException("Track not found in Powerfin catalog: $trackId")

        val isCached = cacheManager.getCachedAudioFile(track) != null
        traceStore.append("OPEN_FD \"${track.title.ifBlank { track.id }.take(36)}\" cached=$isCached")
        return try {
            cacheManager.openTrackFdFallback(track)
        } catch (ex: Throwable) {
            Log.w(TAG, "openDocument($documentId) failed: ${ex.message}")
            traceStore.append("OPEN_FD_ERR \"${track.title.ifBlank { track.id }.take(36)}\" ${ex.message ?: "error"}")
            throw FileNotFoundException("Unable to open track $trackId: ${ex.message}")
        }
    }

    private fun openPlaylistDocument(fileName: String, tracks: List<TrackEntity>): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val content = PowerfinCanonicalPaths.buildM3u8PlaylistContent(tracks)
        val dir = File(ctx.cacheDir, "playlists").apply { mkdirs() }
        val tmpFile = File.createTempFile(fileName.substringBeforeLast('.') + "_", ".m3u8", dir)
        return try {
            tmpFile.writeText(content, Charsets.UTF_8)
            ParcelFileDescriptor.open(tmpFile, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            // Unlink after opening so parallel Poweramp scanner threads never collide on a shared file.
            tmpFile.delete()
        }
    }

    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point?,
        signal: CancellationSignal?
    ): AssetFileDescriptor {
        signal?.throwIfCanceled()
        return try {
            val config = db.loadConfig()
            val allowNetwork = cacheManager.isNetworkAvailable()

            val coverFile: File? = when {
                documentId.startsWith(PREFIX_TRACK) -> {
                    val trackId = documentId.removePrefix(PREFIX_TRACK)
                    val track = db.getTrackById(trackId)
                    if (track != null) {
                        cacheManager.getCoverFileForTrack(config, track, allowNetwork = allowNetwork)
                    } else null
                }
                documentId.startsWith(PREFIX_ALBUM) -> {
                    val albumId = documentId.removePrefix(PREFIX_ALBUM)
                    val firstTrack = db.getTracksInAlbum(albumId).firstOrNull()
                    cacheManager.getCoverFileForAlbum(
                        config = config,
                        albumId = albumId,
                        fallbackTrackId = firstTrack?.id,
                        allowNetwork = allowNetwork
                    )
                }
                else -> null
            }

            if (coverFile == null || !coverFile.exists() || coverFile.length() == 0L) {
                throw FileNotFoundException("Cover unavailable for $documentId")
            }

            val pfd = ParcelFileDescriptor.open(coverFile, ParcelFileDescriptor.MODE_READ_ONLY)
            AssetFileDescriptor(pfd, 0, coverFile.length())
        } catch (ex: FileNotFoundException) {
            throw ex
        } catch (th: Throwable) {
            Log.e(TAG, "openDocumentThumbnail($documentId) failed", th)
            throw FileNotFoundException("Cover error for $documentId")
        }
    }

    /**
     * Handles official Poweramp Track Provider ContentProvider.call() methods:
     * - CALL_GET_URL ("com.maxmpz.audioplayer:get_url"):
     *     Routes through Powerfin's 127.0.0.1 streaming+caching bridge:
     *     - Cached locally -> 100% offline with exact HTTP 206 seeking.
     *     - Uncached & online -> live-streams through Forward/Reverse Proxy settings and caches in 1x data.
     * - CALL_GET_DIR_METADATA ("com.maxmpz.audioplayer:get_dir_metadata"):
     *     Returns EXTRA_ANCESTORS (String[] of ancestor docIds) per Poweramp API spec.
     * - CALL_RESCAN ("com.maxmpz.audioplayer:rescan"):
     *     Acknowledges Poweramp scan notifications cleanly without blocking.
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return try {
            when (method) {
                PowerampTrackProviderConsts.CALL_GET_URL -> handleGetUrl(arg, extras)
                PowerampTrackProviderConsts.CALL_GET_DIR_METADATA -> handleGetDirMetadata(arg)
                PowerampTrackProviderConsts.CALL_RESCAN -> null
                else -> super.call(method, arg, extras)
            }
        } catch (th: Throwable) {
            Log.e(TAG, "call($method, $arg) failed", th)
            null
        }
    }

    private fun handleGetUrl(arg: String?, extras: Bundle?): Bundle? {
        val docId = extractDocumentId(arg) ?: extras?.getString(Document.COLUMN_DOCUMENT_ID)
        if (docId.isNullOrBlank()) {
            traceStore.append("GET_URL_NULL reason=missing_docId arg=\"${arg?.take(48).orEmpty()}\"")
            return null
        }
        if (!docId.startsWith(PREFIX_TRACK)) return null

        val trackId = docId.removePrefix(PREFIX_TRACK)
        val track = db.getTrackById(trackId)
        if (track == null) {
            traceStore.append("GET_URL_NULL reason=track_not_found id=\"${trackId.take(36)}\"")
            return null
        }

        val title = track.title.ifBlank { track.id }.take(36)
        val durSec = (track.durationMs / 1000L).coerceAtLeast(0L)

        // Offline-first! If cached on disk, serve over loopback 127.0.0.1 so playback works 100% offline.
        val cachedFile = cacheManager.getCachedAudioFile(track)
        if (cachedFile != null) {
            db.touchTrackAccess(track.id)
            context?.let { PlaybackBridgeService.acquireTrackLease(it, title, track.durationMs, traceStore) }
            val localUrl = localAudioServer.buildTrackUrl(track.id)
            traceStore.append("GET_URL \"$title\" cached=true bytes=${cachedFile.length()} dur=${durSec}s")
            return Bundle().apply {
                putString(PowerampTrackProviderConsts.COLUMN_URL, localUrl)
                putString(PowerampTrackProviderConsts.COLUMN_HTTP_METHOD, "GET")
            }
        }

        if (!cacheManager.isNetworkAvailable()) {
            traceStore.append("GET_URL_NULL \"$title\" reason=offline")
            return null
        }

        val config = db.loadConfig()
        if (!config.isConfigured) {
            traceStore.append("GET_URL_NULL \"$title\" reason=not_configured")
            return null
        }

        // Route uncached streaming through the local 127.0.0.1 bridge so Forward/Reverse Proxy auth,
        // live chunked transcodes, connection pooling, and single-pass offline caching all work together.
        context?.let { PlaybackBridgeService.acquireTrackLease(it, title, track.durationMs, traceStore) }
        val localUrl = localAudioServer.buildTrackUrl(track.id)
        traceStore.append("GET_URL \"$title\" cached=false dur=${durSec}s")
        return Bundle().apply {
            putString(PowerampTrackProviderConsts.COLUMN_URL, localUrl)
            putString(PowerampTrackProviderConsts.COLUMN_HTTP_METHOD, "GET")
        }
    }

    private fun handleGetDirMetadata(arg: String?): Bundle {
        val docId = extractDocumentId(arg) ?: return Bundle.EMPTY
        val ancestors: Array<String> = when {
            docId == DOC_ROOT -> emptyArray()
            docId == DOC_LIBRARY -> arrayOf(DOC_ROOT)
            docId.startsWith(PREFIX_ALBUM) -> arrayOf(DOC_ROOT, DOC_LIBRARY)
            else -> emptyArray()
        }
        return if (ancestors.isEmpty()) {
            Bundle.EMPTY
        } else {
            Bundle().apply {
                putStringArray(PowerampTrackProviderConsts.EXTRA_ANCESTORS, ancestors)
            }
        }
    }

    private fun extractDocumentId(arg: String?): String? {
        if (arg.isNullOrBlank()) return null
        if (arg.startsWith("content://")) {
            return runCatching { DocumentsContract.getDocumentId(Uri.parse(arg)) }.getOrNull()
        }
        return arg
    }

    private fun stableCatalogTimestamp(config: AppConfig): Long =
        maxOf(config.lastSyncEpochMs.takeIf { it > 0L } ?: FALLBACK_EPOCH_MS, appUpdatedMs)

    private fun stableCacheTimestamp(config: AppConfig): Long =
        maxOf(db.getCacheStateModifiedMs(), stableCatalogTimestamp(config))

    private fun addDirectoryRow(
        cursor: MatrixCursor,
        cols: Array<out String>,
        docId: String,
        displayName: String,
        hasSubdirs: Boolean,
        hasThumb: Boolean,
        lastModifiedMs: Long
    ) {
        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                Document.COLUMN_DOCUMENT_ID -> row.add(docId)
                Document.COLUMN_DISPLAY_NAME -> row.add(displayName)
                Document.COLUMN_MIME_TYPE -> row.add(Document.MIME_TYPE_DIR)
                Document.COLUMN_FLAGS -> row.add(if (hasThumb) Document.FLAG_SUPPORTS_THUMBNAIL else 0)
                Document.COLUMN_SIZE -> row.add(0L)
                Document.COLUMN_LAST_MODIFIED -> row.add(lastModifiedMs)
                PowerampTrackProviderConsts.COLUMN_FLAGS -> row.add(
                    if (hasSubdirs) PowerampTrackProviderConsts.FLAG_HAS_SUBDIRS
                    else PowerampTrackProviderConsts.FLAG_NO_SUBDIRS
                )
                else -> row.add(null)
            }
        }
    }

    private fun addPlaylistRow(
        cursor: MatrixCursor,
        cols: Array<out String>,
        docId: String,
        displayName: String,
        lastModifiedMs: Long
    ) {
        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                Document.COLUMN_DOCUMENT_ID -> row.add(docId)
                Document.COLUMN_DISPLAY_NAME -> row.add(displayName)
                Document.COLUMN_MIME_TYPE -> row.add("audio/mpegurl")
                Document.COLUMN_FLAGS -> row.add(0)
                Document.COLUMN_LAST_MODIFIED -> row.add(lastModifiedMs)
                else -> row.add(null)
            }
        }
    }

    /**
     * Emits a track row whose identity and metadata remain 100% immutable across uncached <-> cached
     * <-> evicted transitions:
     *  - Never appends [Cached] to TITLE.
     *  - Never bumps COLUMN_LAST_MODIFIED when caching/evicting.
     *  - Never flips COLUMN_URL on cache (CALL_GET_URL serves cached tracks offline via 127.0.0.1).
     *  - Keeps COLUMN_SIZE, COLUMN_FLAGS, and COLUMN_TRACK_WAVE invariant across cache state.
     */
    private fun addTrackRow(
        cursor: MatrixCursor,
        cols: Array<out String>,
        config: AppConfig,
        docId: String,
        track: TrackEntity,
        includeLyrics: Boolean,
        displayNameOverride: String? = null
    ) {
        val extraPaFlags = if (track.hasLyrics || !track.lyrics.isNullOrBlank()) {
            PowerampTrackProviderConsts.FLAG_HAS_LYRICS
        } else 0

        val trackAlt = (track.discNumber.coerceAtLeast(1) * 1000) + track.trackNumber.coerceAtLeast(0)
        val displayFileName = displayNameOverride ?: PowerfinCanonicalPaths.displayFileNameFor(
            track = track,
            cleanNames = config.cleanTrackDisplayNames
        )

        var resolvedLyrics: String? = null
        if (includeLyrics) {
            resolvedLyrics = track.lyrics ?: if (cacheManager.isNetworkAvailable() && config.isConfigured) {
                api.fetchLyrics(config, track.id)?.also { db.updateTrackLyrics(track.id, it) }
            } else {
                null
            }
        }
        val lyricsAreSynced = resolvedLyrics != null && SYNCED_LRC_REGEX.containsMatchIn(resolvedLyrics)
        val projectionRequestsSynced = cols.contains(PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS_SYNCED)

        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                Document.COLUMN_DOCUMENT_ID -> row.add(docId)
                Document.COLUMN_DISPLAY_NAME -> row.add(displayFileName)
                Document.COLUMN_MIME_TYPE -> row.add(track.mimeType)
                Document.COLUMN_FLAGS -> row.add(Document.FLAG_SUPPORTS_THUMBNAIL)
                Document.COLUMN_SIZE -> row.add(track.sizeBytes.takeIf { it > 0L } ?: track.cachedSize)
                Document.COLUMN_LAST_MODIFIED -> row.add(track.modifiedMs.takeIf { it > 0L } ?: FALLBACK_EPOCH_MS)

                // Standard MediaStore & Poweramp metadata columns
                MediaStore.MediaColumns.TITLE -> row.add(track.title)
                MediaStore.Audio.AudioColumns.ARTIST -> row.add(track.artist)
                MediaStore.Audio.AudioColumns.ALBUM -> row.add(track.album)
                MediaStore.Audio.AudioColumns.ALBUM_ARTIST,
                PowerampTrackProviderConsts.COLUMN_ALBUM_ARTIST -> row.add(track.albumArtist)
                MediaStore.Audio.AudioColumns.DURATION -> row.add(track.durationMs)
                MediaStore.Audio.AudioColumns.TRACK -> row.add(track.trackNumber)
                MediaStore.Audio.AudioColumns.YEAR -> row.add(track.year)
                MediaStore.MediaColumns.BITRATE,
                MediaFormat.KEY_BIT_RATE -> row.add(track.bitrate)
                PowerampTrackProviderConsts.COLUMN_GENRE -> row.add(track.genre)

                // Official Poweramp TrackProvider custom columns
                PowerampTrackProviderConsts.COLUMN_FLAGS -> row.add(extraPaFlags)
                PowerampTrackProviderConsts.COLUMN_TRACK_ALT -> row.add(trackAlt)
                PowerampTrackProviderConsts.COLUMN_URL -> row.add(PowerampTrackProviderConsts.DYNAMIC_URL)
                PowerampTrackProviderConsts.COLUMN_TRACK_WAVE -> {
                    // Always return an empty wave so Poweramp uses its default seekbar without
                    // downloading remote audio files just to scan wave peaks.
                    row.add(ByteArray(0))
                }
                PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS -> row.add(
                    if (includeLyrics && (!lyricsAreSynced || !projectionRequestsSynced)) resolvedLyrics else null
                )
                PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS_SYNCED -> row.add(
                    if (includeLyrics && lyricsAreSynced) resolvedLyrics else null
                )
                else -> row.add(null)
            }
        }
    }

    companion object {
        private const val TAG = "PowerfinProvider"
        private const val FALLBACK_EPOCH_MS = 1700000000000L
        private val SYNCED_LRC_REGEX = Regex("""\[\d{1,2}:\d{2}(?:\.\d{1,3})?]""")

        const val ROOT_ID = "powerfin_root"
        const val DOC_ROOT = "root"
        const val DOC_LIBRARY = "dir:library"
        const val LIBRARY_DIR_NAME = "Library"
        const val DOC_CACHED_PLAYLIST = "playlist:cached_offline.m3u8"
        const val CACHED_PLAYLIST_DISPLAY_NAME = "Cached Offline.m3u8"
        const val DOC_FAVORITES_PLAYLIST = "playlist:favorites.m3u8"
        const val FAVORITES_PLAYLIST_DISPLAY_NAME = "Favorites.m3u8"

        const val PREFIX_ALBUM = "album:"
        const val PREFIX_TRACK = "track:"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_MIME_TYPES
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            MediaStore.MediaColumns.TITLE,
            MediaStore.Audio.AudioColumns.ARTIST,
            MediaStore.Audio.AudioColumns.ALBUM,
            PowerampTrackProviderConsts.COLUMN_ALBUM_ARTIST,
            MediaStore.Audio.AudioColumns.DURATION,
            MediaStore.Audio.AudioColumns.TRACK,
            MediaStore.Audio.AudioColumns.YEAR,
            MediaFormat.KEY_BIT_RATE,
            PowerampTrackProviderConsts.COLUMN_GENRE,
            PowerampTrackProviderConsts.COLUMN_FLAGS,
            PowerampTrackProviderConsts.COLUMN_TRACK_ALT,
            PowerampTrackProviderConsts.COLUMN_TRACK_WAVE,
            PowerampTrackProviderConsts.COLUMN_URL
        )
    }
}

/**
 * Pure Kotlin canonical folder & M3U8 playlist path formatter (no Android framework dependencies)
 * shared by [PowerfinDocumentsProvider] and JVM unit tests.
 */
internal object PowerfinCanonicalPaths {
    const val LIBRARY_DIR_NAME = "Library"

    fun sanitizeFolderSegment(raw: String, fallback: String): String =
        raw.replace('/', '／').replace('\\', '_').trim().ifBlank { fallback }

    fun albumDisplayNameFor(album: String): String =
        sanitizeFolderSegment(album, "Unknown Album")

    fun albumFolderDisplayNameFor(album: String, albumArtist: String): String {
        val cleanAlbum = albumDisplayNameFor(album)
        val cleanArtist = sanitizeFolderSegment(albumArtist, "")
        return if (cleanArtist.isNotBlank()) "$cleanAlbum — $cleanArtist" else cleanAlbum
    }

    private val LEADING_TRACK_NUM_REGEX = Regex("""^\s*\d{1,3}\s*[.\-_)]\s*""")
    private val TRAILING_AUDIO_EXT_REGEX = Regex("""\.[a-zA-Z0-9]{2,5}$""")

    fun displayFileNameFor(track: TrackEntity): String =
        displayFileNameFor(track, cleanNames = false)

    fun displayFileNameFor(track: TrackEntity, cleanNames: Boolean): String {
        if (cleanNames) {
            return cleanDisplayNameBaseFor(track)
        }
        val ext = track.container.ifBlank { "mp3" }
        val fallback = "${track.trackNumber.toString().padStart(2, '0')} - ${track.title}.$ext"
        return sanitizeFolderSegment(track.fileName.ifBlank { fallback }, "${track.id}.$ext")
    }

    /**
     * Clean filename without leading track numbers ("01. ") or file extensions (".mp3"),
     * using Jellyfin's parsed track title (with stripped filename fallback) so Poweramp's
     * filename-fallback bug still renders readable song titles.
     */
    fun cleanDisplayNameBaseFor(track: TrackEntity): String {
        val fromTitle = sanitizeFolderSegment(track.title, "")
        if (fromTitle.isNotBlank()) return fromTitle

        val strippedFile = track.fileName
            .trim()
            .replace(TRAILING_AUDIO_EXT_REGEX, "")
            .replace(LEADING_TRACK_NUM_REGEX, "")
            .trim()
        return sanitizeFolderSegment(strippedFile, track.id)
    }

    /**
     * Computes deterministic, collision-free `COLUMN_DISPLAY_NAME` values across all tracks
     * in an album folder. When [cleanNames] is enabled, duplicate clean titles in the same
     * album receive a minimal suffix (` (2)`, ` (3)`) so Poweramp's `(folder_id, name)` index
     * never collides.
     */
    fun computeAlbumDisplayNames(tracks: List<TrackEntity>, cleanNames: Boolean): Map<String, String> {
        val result = HashMap<String, String>(tracks.size)
        if (!cleanNames) {
            for (track in tracks) {
                result[track.id] = displayFileNameFor(track, cleanNames = false)
            }
            return result
        }

        val seenCounts = HashMap<String, Int>(tracks.size)
        for (track in tracks) {
            val base = cleanDisplayNameBaseFor(track)
            val key = base.lowercase()
            val count = (seenCounts[key] ?: 0) + 1
            seenCounts[key] = count
            result[track.id] = if (count == 1) base else "$base ($count)"
        }
        return result
    }

    /**
     * Poweramp stores every provider track under tree `root` with internal path
     * `@<authority>/root/<encoded track docId>` (e.g. `@com.powerfin.bridge.documents/root/track%3A<id>`)
     * and resolves `.m3u8` entries relative to `@<authority>/root/`.
     * Emitting the percent-encoded track documentId (`track%3A<id>`) resolves cleanly to the
     * canonical track row with full metadata, artwork, play counts, and offline playback.
     */
    fun playlistEntryPathFor(track: TrackEntity): String {
        val docId = "${PowerfinDocumentsProvider.PREFIX_TRACK}${track.id}"
        return URLEncoder.encode(docId, "UTF-8").replace("+", "%20").replace("%7E", "~")
    }

    fun buildM3u8PlaylistContent(tracks: List<TrackEntity>): String = buildString {
        appendLine("#EXTM3U")
        for (track in tracks) {
            val durationSec = (track.durationMs / 1000L).coerceAtLeast(0L)
            appendLine("#EXTINF:$durationSec,${track.artist} - ${track.title}")
            appendLine(playlistEntryPathFor(track))
        }
    }
}
