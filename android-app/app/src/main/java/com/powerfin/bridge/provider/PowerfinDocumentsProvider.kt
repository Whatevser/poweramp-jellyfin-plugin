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
import com.powerfin.bridge.data.PlaybackStrategy
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.TrackEntity
import com.powerfin.bridge.network.JellyfinApiClient
import com.powerfin.bridge.workers.TrackDownloadWorker
import java.io.File
import java.io.FileNotFoundException

/**
 * Android DocumentsProvider + Official Poweramp Track Provider running in an isolated :provider process.
 *
 * Virtual folder layout exposed to Poweramp:
 *   root
 *   ├── Cached Offline.m3u8        (dynamic playlist ordered by most recently cached/played)
 *   ├── Artists/<AlbumArtist>/<AlbumId>/<TrackId>
 *   ├── Albums/<AlbumId>/<TrackId>
 *   ├── Cached Offline/<TrackId>   (ordered by most recent; plays 100% offline!)
 *   └── Favorites/<TrackId>
 */
class PowerfinDocumentsProvider : DocumentsProvider() {

    private lateinit var db: PowerfinDatabase
    private lateinit var cacheManager: TrackCacheManager
    private lateinit var localAudioServer: LocalCachedAudioServer
    private val api = JellyfinApiClient()

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        db = PowerfinDatabase.getInstance(ctx)
        cacheManager = TrackCacheManager(ctx)
        localAudioServer = LocalCachedAudioServer(db, cacheManager)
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
                documentId == DOC_ARTISTS -> addDirectoryRow(
                    cursor, cols, DOC_ARTISTS, "Artists",
                    hasSubdirs = true, hasThumb = false, lastModifiedMs = cacheTs
                )
                documentId == DOC_ALBUMS -> addDirectoryRow(
                    cursor, cols, DOC_ALBUMS, "Albums",
                    hasSubdirs = true, hasThumb = false, lastModifiedMs = cacheTs
                )
                documentId == DOC_CACHED -> addDirectoryRow(
                    cursor, cols, DOC_CACHED, "Cached Offline",
                    hasSubdirs = false, hasThumb = false, lastModifiedMs = cacheTs
                )
                documentId == DOC_FAVORITES -> addDirectoryRow(
                    cursor, cols, DOC_FAVORITES, "Favorites",
                    hasSubdirs = false, hasThumb = false, lastModifiedMs = cacheTs
                )
                documentId == DOC_CACHED_PLAYLIST -> addPlaylistRow(
                    cursor, cols, DOC_CACHED_PLAYLIST, CACHED_PLAYLIST_DISPLAY_NAME, cacheTs
                )
                documentId.startsWith(PREFIX_ARTIST) -> {
                    val artist = Uri.decode(documentId.removePrefix(PREFIX_ARTIST))
                    val artistTs = maxOf(db.getArtistLastModifiedMs(artist), catalogTs)
                    addDirectoryRow(
                        cursor, cols, documentId, artist,
                        hasSubdirs = true, hasThumb = false, lastModifiedMs = artistTs
                    )
                }
                documentId.startsWith(PREFIX_ALBUM) -> {
                    val albumId = documentId.removePrefix(PREFIX_ALBUM)
                    val firstTrack = db.getTracksInAlbum(albumId).firstOrNull()
                    val hasThumb = firstTrack?.hasCover == true || cacheManager.hasLocalCover(albumId, firstTrack?.id)
                    val albumTs = maxOf(db.getAlbumLastModifiedMs(albumId), catalogTs)
                    addDirectoryRow(
                        cursor, cols, documentId, firstTrack?.album ?: "Album",
                        hasSubdirs = false, hasThumb = hasThumb, lastModifiedMs = albumTs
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
                        addTrackRow(
                            cursor = cursor,
                            cols = cols,
                            config = config,
                            docId = documentId,
                            track = track,
                            includeLyrics = wantsLyrics,
                            trackAltOverride = null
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
                    addDirectoryRow(cursor, cols, DOC_ARTISTS, "Artists", hasSubdirs = true, hasThumb = false, lastModifiedMs = cacheTs)
                    addDirectoryRow(cursor, cols, DOC_ALBUMS, "Albums", hasSubdirs = true, hasThumb = false, lastModifiedMs = cacheTs)
                    addDirectoryRow(cursor, cols, DOC_CACHED, "Cached Offline", hasSubdirs = false, hasThumb = false, lastModifiedMs = cacheTs)
                    addDirectoryRow(cursor, cols, DOC_FAVORITES, "Favorites", hasSubdirs = false, hasThumb = false, lastModifiedMs = cacheTs)
                    if (db.getCachedTracks(CachedTracksSort.MOST_RECENT).isNotEmpty()) {
                        addPlaylistRow(cursor, cols, DOC_CACHED_PLAYLIST, CACHED_PLAYLIST_DISPLAY_NAME, cacheTs)
                    }
                }
                parentDocumentId == DOC_ARTISTS -> {
                    for (artist in db.getDistinctArtists()) {
                        val docId = PREFIX_ARTIST + Uri.encode(artist)
                        val artistTs = maxOf(db.getArtistLastModifiedMs(artist), catalogTs)
                        addDirectoryRow(cursor, cols, docId, artist, hasSubdirs = true, hasThumb = false, lastModifiedMs = artistTs)
                    }
                }
                parentDocumentId.startsWith(PREFIX_ARTIST) -> {
                    val artist = Uri.decode(parentDocumentId.removePrefix(PREFIX_ARTIST))
                    for ((albumId, albumName) in db.getAlbumsForArtist(artist)) {
                        val albumTs = maxOf(db.getAlbumLastModifiedMs(albumId), catalogTs)
                        addDirectoryRow(
                            cursor, cols, PREFIX_ALBUM + albumId, albumName,
                            hasSubdirs = false, hasThumb = true, lastModifiedMs = albumTs
                        )
                    }
                }
                parentDocumentId == DOC_ALBUMS -> {
                    for ((albumId, albumName, albumArtist) in db.getAllAlbums()) {
                        val display = if (albumArtist.isNotBlank()) "$albumName — $albumArtist" else albumName
                        val albumTs = maxOf(db.getAlbumLastModifiedMs(albumId), catalogTs)
                        addDirectoryRow(
                            cursor, cols, PREFIX_ALBUM + albumId, display,
                            hasSubdirs = false, hasThumb = true, lastModifiedMs = albumTs
                        )
                    }
                }
                parentDocumentId.startsWith(PREFIX_ALBUM) -> {
                    val albumId = parentDocumentId.removePrefix(PREFIX_ALBUM)
                    for (track in db.getTracksInAlbum(albumId)) {
                        addTrackRow(cursor, cols, config, PREFIX_TRACK + track.id, track, includeLyrics = false, trackAltOverride = null)
                    }
                }
                parentDocumentId == DOC_CACHED -> {
                    // Ordered by Most Recently Played / Cached so Poweramp shows newest offline tracks first
                    val cached = db.getCachedTracks(CachedTracksSort.MOST_RECENT)
                    cached.forEachIndexed { idx, track ->
                        addTrackRow(cursor, cols, config, PREFIX_TRACK + track.id, track, includeLyrics = false, trackAltOverride = idx + 1)
                    }
                }
                parentDocumentId == DOC_FAVORITES -> {
                    for (track in db.getFavoriteTracks()) {
                        addTrackRow(cursor, cols, config, PREFIX_TRACK + track.id, track, includeLyrics = false, trackAltOverride = null)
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
        if (parentDocumentId == DOC_ARTISTS &&
            (documentId.startsWith(PREFIX_ARTIST) || documentId.startsWith(PREFIX_ALBUM) || documentId.startsWith(PREFIX_TRACK))
        ) return true
        if (parentDocumentId == DOC_ALBUMS &&
            (documentId.startsWith(PREFIX_ALBUM) || documentId.startsWith(PREFIX_TRACK))
        ) return true
        if ((parentDocumentId == DOC_CACHED || parentDocumentId == DOC_FAVORITES) &&
            documentId.startsWith(PREFIX_TRACK)
        ) return true
        if (parentDocumentId.startsWith(PREFIX_ARTIST) &&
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
            return openCachedOfflinePlaylist()
        }

        if (!documentId.startsWith(PREFIX_TRACK)) {
            throw FileNotFoundException("Not a playable track: $documentId")
        }
        val trackId = documentId.removePrefix(PREFIX_TRACK)
        val track = db.getTrackById(trackId)
            ?: throw FileNotFoundException("Track not found in Powerfin catalog: $trackId")

        return try {
            cacheManager.openTrackForPoweramp(track)
        } catch (ex: Throwable) {
            Log.w(TAG, "openDocument($documentId) failed: ${ex.message}")
            throw FileNotFoundException("Unable to open track $trackId: ${ex.message}")
        }
    }

    private fun openCachedOfflinePlaylist(): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val cachedTracks = db.getCachedTracks(CachedTracksSort.MOST_RECENT)
        val content = buildString {
            appendLine("#EXTM3U")
            for (track in cachedTracks) {
                val durationSec = (track.durationMs / 1000L).coerceAtLeast(0L)
                appendLine("#EXTINF:$durationSec,${track.artist} - ${track.title}")
                // Poweramp resolves provider playlist lines via "parent_folder/file_name.ext"
                appendLine("Cached Offline/${displayFileNameFor(track)}")
            }
        }
        val playlistFile = File(ctx.filesDir, "cached_offline.m3u8")
        playlistFile.writeText(content, Charsets.UTF_8)
        return ParcelFileDescriptor.open(playlistFile, ParcelFileDescriptor.MODE_READ_ONLY)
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
     *     If the track is cached locally -> returns 127.0.0.1 loopback URL (plays 100% OFFLINE!).
     *     If uncached & online -> triggers background caching and returns direct Jellyfin stream URL.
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
        val docId = extractDocumentId(arg) ?: extras?.getString(Document.COLUMN_DOCUMENT_ID) ?: return null
        if (!docId.startsWith(PREFIX_TRACK)) return null

        val trackId = docId.removePrefix(PREFIX_TRACK)
        val track = db.getTrackById(trackId) ?: return null

        // Offline-first! If cached on disk, serve over loopback 127.0.0.1 so Dynamic URL mode plays 100% offline.
        if (cacheManager.getCachedAudioFile(track) != null) {
            db.touchTrackAccess(track.id)
            val localUrl = localAudioServer.buildCachedTrackUrl(track.id)
            return Bundle().apply {
                putString(PowerampTrackProviderConsts.COLUMN_URL, localUrl)
                putString(PowerampTrackProviderConsts.COLUMN_HTTP_METHOD, "GET")
            }
        }

        if (!cacheManager.isNetworkAvailable()) {
            return null
        }

        val config = db.loadConfig()
        if (!config.isConfigured) return null

        // Trigger permanent background download so subsequent plays are 100% offline
        context?.let { TrackDownloadWorker.enqueueTracks(it, listOf(track.id)) }

        val streamUrl = api.buildAudioUrl(config, track, includeTokenQuery = true)
        return Bundle().apply {
            putString(PowerampTrackProviderConsts.COLUMN_URL, streamUrl)
            putString(
                PowerampTrackProviderConsts.COLUMN_HEADERS,
                "Authorization: ${api.buildJellyfinAuthValue(config.deviceId, config.accessToken)}\r\n"
            )
            putString(PowerampTrackProviderConsts.COLUMN_HTTP_METHOD, "GET")
        }
    }

    private fun handleGetDirMetadata(arg: String?): Bundle {
        val docId = extractDocumentId(arg) ?: return Bundle.EMPTY
        val ancestors: Array<String> = when {
            docId == DOC_ROOT -> emptyArray()
            docId == DOC_ARTISTS || docId == DOC_ALBUMS || docId == DOC_CACHED || docId == DOC_FAVORITES ->
                arrayOf(DOC_ROOT)
            docId.startsWith(PREFIX_ARTIST) -> arrayOf(DOC_ROOT, DOC_ARTISTS)
            docId.startsWith(PREFIX_ALBUM) -> {
                val albumId = docId.removePrefix(PREFIX_ALBUM)
                val first = db.getTracksInAlbum(albumId).firstOrNull()
                if (first != null && first.albumArtist.isNotBlank()) {
                    arrayOf(DOC_ROOT, DOC_ARTISTS, PREFIX_ARTIST + Uri.encode(first.albumArtist))
                } else {
                    arrayOf(DOC_ROOT, DOC_ALBUMS)
                }
            }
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
        config.lastSyncEpochMs.takeIf { it > 0L } ?: FALLBACK_EPOCH_MS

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
                Document.COLUMN_SIZE -> row.add(0L)
                Document.COLUMN_LAST_MODIFIED -> row.add(lastModifiedMs)
                else -> row.add(null)
            }
        }
    }

    private fun addTrackRow(
        cursor: MatrixCursor,
        cols: Array<out String>,
        config: AppConfig,
        docId: String,
        track: TrackEntity,
        includeLyrics: Boolean,
        trackAltOverride: Int?
    ) {
        val isCached = cacheManager.getCachedAudioFile(track) != null
        val useDynamicUrl = !isCached &&
            !config.requiresPowerfinNetworkProxy &&
            config.playbackStrategy == PlaybackStrategy.DIRECT_STREAM_PLUS_CACHE

        val hasThumb = track.hasCover || isCached || cacheManager.hasLocalCover(track.albumId, track.id)
        val docFlags = if (hasThumb) Document.FLAG_SUPPORTS_THUMBNAIL else 0
        val extraPaFlags = if (track.hasLyrics || !track.lyrics.isNullOrBlank()) {
            PowerampTrackProviderConsts.FLAG_HAS_LYRICS
        } else 0

        val trackAlt = trackAltOverride ?: ((track.discNumber.coerceAtLeast(1) * 1000) + track.trackNumber.coerceAtLeast(0))
        val displayFileName = displayFileNameFor(track)
        val displayTitle = if (isCached && config.markCachedInPoweramp) {
            "${track.title}${PowerampTrackProviderConsts.OFFLINE_TITLE_SUFFIX}"
        } else {
            track.title
        }

        var resolvedLyrics: String? = null
        if (includeLyrics && (track.hasLyrics || !track.lyrics.isNullOrBlank())) {
            resolvedLyrics = track.lyrics ?: if (cacheManager.isNetworkAvailable() && config.isConfigured) {
                api.fetchLyrics(config, track.id)?.also { db.updateTrackLyrics(track.id, it) }
            } else {
                null
            }
        }
        val lyricsAreSynced = resolvedLyrics != null && SYNCED_LRC_REGEX.containsMatchIn(resolvedLyrics)

        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                Document.COLUMN_DOCUMENT_ID -> row.add(docId)
                Document.COLUMN_DISPLAY_NAME -> row.add(displayFileName)
                Document.COLUMN_MIME_TYPE -> row.add(track.mimeType)
                Document.COLUMN_FLAGS -> row.add(docFlags)
                Document.COLUMN_SIZE -> row.add(if (isCached && track.cachedSize > 0L) track.cachedSize else track.sizeBytes)
                Document.COLUMN_LAST_MODIFIED -> row.add(track.modifiedMs.takeIf { it > 0L } ?: FALLBACK_EPOCH_MS)

                // Standard MediaStore & Poweramp metadata columns
                MediaStore.MediaColumns.TITLE -> row.add(displayTitle)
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
                PowerampTrackProviderConsts.COLUMN_URL -> row.add(
                    if (useDynamicUrl) PowerampTrackProviderConsts.DYNAMIC_URL else null
                )
                PowerampTrackProviderConsts.COLUMN_TRACK_WAVE -> {
                    // Precomputed 100-bar waveform from Jellyfin plugin, or empty ByteArray(0)
                    // (for uncached tracks) so Poweramp doesn't download remote audio just to scan waves.
                    if (track.waveform != null && track.waveform.isNotEmpty()) {
                        row.add(track.waveform)
                    } else if (!isCached) {
                        row.add(ByteArray(0))
                    } else {
                        row.add(null)
                    }
                }
                PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS -> row.add(
                    if (includeLyrics && !lyricsAreSynced) resolvedLyrics else null
                )
                PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS_SYNCED -> row.add(
                    if (includeLyrics && lyricsAreSynced) resolvedLyrics else null
                )
                else -> row.add(null)
            }
        }
    }

    private fun displayFileNameFor(track: TrackEntity): String =
        track.fileName.ifBlank {
            "${track.trackNumber.toString().padStart(2, '0')} - ${track.title}.${track.container.ifBlank { "mp3" }}"
        }

    companion object {
        private const val TAG = "PowerfinProvider"
        private const val FALLBACK_EPOCH_MS = 1700000000000L
        private val SYNCED_LRC_REGEX = Regex("""\[\d{1,2}:\d{2}(?:\.\d{1,3})?]""")

        const val ROOT_ID = "powerfin_root"
        const val DOC_ROOT = "root"
        const val DOC_ARTISTS = "dir:artists"
        const val DOC_ALBUMS = "dir:albums"
        const val DOC_CACHED = "dir:cached"
        const val DOC_FAVORITES = "dir:favorites"
        const val DOC_CACHED_PLAYLIST = "playlist:cached_offline.m3u8"
        const val CACHED_PLAYLIST_DISPLAY_NAME = "Cached Offline.m3u8"

        const val PREFIX_ARTIST = "artist:"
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
