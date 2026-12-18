package com.powerfin.bridge.provider

import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.provider.MediaStore
import com.powerfin.bridge.R
import com.powerfin.bridge.cache.TrackCacheManager
import com.powerfin.bridge.data.PlaybackStrategy
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.data.TrackEntity
import com.powerfin.bridge.network.JellyfinApiClient
import com.powerfin.bridge.workers.TrackDownloadWorker
import java.io.FileNotFoundException

/**
 * Android DocumentsProvider + Poweramp Track Provider running in an isolated :provider process.
 *
 * Virtual folder layout exposed to Poweramp:
 *   root
 *   ├── artists/<AlbumArtist>/<AlbumId>/<TrackId>
 *   ├── albums/<AlbumId>/<TrackId>
 *   ├── cached/<TrackId>
 *   └── favorites/<TrackId>
 */
class PowerfinDocumentsProvider : DocumentsProvider() {

    private lateinit var db: PowerfinDatabase
    private lateinit var cacheManager: TrackCacheManager
    private val api = JellyfinApiClient()

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        db = PowerfinDatabase.getInstance(ctx)
        cacheManager = TrackCacheManager(ctx)
        return true
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cols = projection ?: DEFAULT_ROOT_PROJECTION
        val cursor = MatrixCursor(cols)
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
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val cols = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val cursor = MatrixCursor(cols)

        when {
            documentId == DOC_ROOT -> addDirectoryRow(cursor, cols, DOC_ROOT, "Powerfin Library", hasSubdirs = true)
            documentId == DOC_ARTISTS -> addDirectoryRow(cursor, cols, DOC_ARTISTS, "Artists", hasSubdirs = true)
            documentId == DOC_ALBUMS -> addDirectoryRow(cursor, cols, DOC_ALBUMS, "Albums", hasSubdirs = true)
            documentId == DOC_CACHED -> addDirectoryRow(cursor, cols, DOC_CACHED, "Cached Offline", hasSubdirs = false)
            documentId == DOC_FAVORITES -> addDirectoryRow(cursor, cols, DOC_FAVORITES, "Favorites", hasSubdirs = false)
            documentId.startsWith(PREFIX_ARTIST) -> {
                val artist = Uri.decode(documentId.removePrefix(PREFIX_ARTIST))
                addDirectoryRow(cursor, cols, documentId, artist, hasSubdirs = true)
            }
            documentId.startsWith(PREFIX_ALBUM) -> {
                val albumId = documentId.removePrefix(PREFIX_ALBUM)
                val firstTrack = db.getTracksInAlbum(albumId).firstOrNull()
                addDirectoryRow(cursor, cols, documentId, firstTrack?.album ?: "Album", hasSubdirs = false)
            }
            documentId.startsWith(PREFIX_TRACK) -> {
                val trackId = documentId.removePrefix(PREFIX_TRACK)
                val track = db.getTrackById(trackId)
                if (track != null) {
                    addTrackRow(cursor, cols, documentId, track, includeHeavyColumns = true)
                }
            }
        }
        return cursor
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val cols = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val cursor = MatrixCursor(cols)

        when {
            parentDocumentId == DOC_ROOT -> {
                addDirectoryRow(cursor, cols, DOC_ARTISTS, "Artists", hasSubdirs = true)
                addDirectoryRow(cursor, cols, DOC_ALBUMS, "Albums", hasSubdirs = true)
                addDirectoryRow(cursor, cols, DOC_CACHED, "Cached Offline", hasSubdirs = false)
                addDirectoryRow(cursor, cols, DOC_FAVORITES, "Favorites", hasSubdirs = false)
            }
            parentDocumentId == DOC_ARTISTS -> {
                for (artist in db.getDistinctArtists()) {
                    val docId = PREFIX_ARTIST + Uri.encode(artist)
                    addDirectoryRow(cursor, cols, docId, artist, hasSubdirs = true)
                }
            }
            parentDocumentId.startsWith(PREFIX_ARTIST) -> {
                val artist = Uri.decode(parentDocumentId.removePrefix(PREFIX_ARTIST))
                for ((albumId, albumName) in db.getAlbumsForArtist(artist)) {
                    addDirectoryRow(cursor, cols, PREFIX_ALBUM + albumId, albumName, hasSubdirs = false)
                }
            }
            parentDocumentId == DOC_ALBUMS -> {
                for ((albumId, albumName, albumArtist) in db.getAllAlbums()) {
                    val display = if (albumArtist.isNotBlank()) "$albumName — $albumArtist" else albumName
                    addDirectoryRow(cursor, cols, PREFIX_ALBUM + albumId, display, hasSubdirs = false)
                }
            }
            parentDocumentId.startsWith(PREFIX_ALBUM) -> {
                val albumId = parentDocumentId.removePrefix(PREFIX_ALBUM)
                for (track in db.getTracksInAlbum(albumId)) {
                    addTrackRow(cursor, cols, PREFIX_TRACK + track.id, track, includeHeavyColumns = false)
                }
            }
            parentDocumentId == DOC_CACHED -> {
                for (track in db.getCachedTracks()) {
                    addTrackRow(cursor, cols, PREFIX_TRACK + track.id, track, includeHeavyColumns = false)
                }
            }
            parentDocumentId == DOC_FAVORITES -> {
                for (track in db.getFavoriteTracks()) {
                    addTrackRow(cursor, cols, PREFIX_TRACK + track.id, track, includeHeavyColumns = false)
                }
            }
        }
        return cursor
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
        if (!documentId.startsWith(PREFIX_TRACK)) {
            throw FileNotFoundException("Not a playable track: $documentId")
        }
        val trackId = documentId.removePrefix(PREFIX_TRACK)
        val track = db.getTrackById(trackId)
            ?: throw FileNotFoundException("Track not found in Powerfin catalog: $trackId")

        return try {
            cacheManager.openTrackForPoweramp(track)
        } catch (ex: Exception) {
            throw FileNotFoundException("Unable to open track $trackId: ${ex.message}")
        }
    }

    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point?,
        signal: CancellationSignal?
    ): AssetFileDescriptor {
        val albumId = when {
            documentId.startsWith(PREFIX_ALBUM) -> documentId.removePrefix(PREFIX_ALBUM)
            documentId.startsWith(PREFIX_TRACK) -> {
                val trackId = documentId.removePrefix(PREFIX_TRACK)
                db.getTrackById(trackId)?.albumId
            }
            else -> null
        } ?: throw FileNotFoundException("No cover for $documentId")

        val config = db.loadConfig()
        val coverFile = cacheManager.getOrFetchCoverFile(config, albumId)
            ?: throw FileNotFoundException("Cover unavailable for album $albumId")

        val pfd = ParcelFileDescriptor.open(coverFile, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    /**
     * Handles Poweramp custom provider calls:
     * - CALL_GET_URL: Used when Direct Stream + Background Cache strategy is active for uncached tracks.
     *   Poweramp streams directly via HTTPS (immune to provider background kill) while Powerfin caches
     *   the track permanently in parallel via WorkManager.
     * - CALL_GET_DIR_METADATA: Preserves full folder hierarchy paths when users select deep subfolders.
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        when (method) {
            PowerampTrackProviderConsts.CALL_GET_URL -> {
                val docId = arg ?: extras?.getString(Document.COLUMN_DOCUMENT_ID) ?: return null
                if (!docId.startsWith(PREFIX_TRACK)) return null
                val trackId = docId.removePrefix(PREFIX_TRACK)
                val track = db.getTrackById(trackId) ?: return null
                val config = db.loadConfig()

                // If already cached on disk OR a forward/reverse proxy requires Powerfin's OkHttp client,
                // tell Poweramp to open via Powerfin's local/proxy ParcelFileDescriptor instead.
                if (cacheManager.getCachedAudioFile(track) != null || config.requiresPowerfinNetworkProxy) {
                    return null
                }

                // Trigger permanent background download so the next play is 100% offline/local FD
                context?.let { TrackDownloadWorker.enqueueTracks(it, listOf(track.id)) }

                val streamUrl = api.buildAudioUrl(config, track, includeTokenQuery = true)
                return Bundle().apply {
                    putString(PowerampTrackProviderConsts.EXTRA_URL, streamUrl)
                    putString(
                        PowerampTrackProviderConsts.EXTRA_HEADERS,
                        "Authorization: ${api.buildJellyfinAuthValue(config.deviceId, config.accessToken)}"
                    )
                }
            }

            PowerampTrackProviderConsts.CALL_GET_DIR_METADATA -> {
                val docId = arg ?: return null
                val path = when {
                    docId == DOC_ROOT -> "Powerfin"
                    docId == DOC_ARTISTS -> "Powerfin/Artists"
                    docId == DOC_ALBUMS -> "Powerfin/Albums"
                    docId == DOC_CACHED -> "Powerfin/Cached Offline"
                    docId == DOC_FAVORITES -> "Powerfin/Favorites"
                    docId.startsWith(PREFIX_ARTIST) ->
                        "Powerfin/Artists/${Uri.decode(docId.removePrefix(PREFIX_ARTIST))}"
                    docId.startsWith(PREFIX_ALBUM) -> {
                        val albumId = docId.removePrefix(PREFIX_ALBUM)
                        val t = db.getTracksInAlbum(albumId).firstOrNull()
                        if (t != null) "Powerfin/Artists/${t.albumArtist}/${t.album}" else "Powerfin/Albums/$albumId"
                    }
                    else -> "Powerfin"
                }
                return Bundle().apply {
                    putString(PowerampTrackProviderConsts.EXTRA_DIR_PATH, path)
                }
            }
        }
        return super.call(method, arg, extras)
    }

    private fun addDirectoryRow(
        cursor: MatrixCursor,
        cols: Array<out String>,
        docId: String,
        displayName: String,
        hasSubdirs: Boolean
    ) {
        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                Document.COLUMN_DOCUMENT_ID -> row.add(docId)
                Document.COLUMN_DISPLAY_NAME -> row.add(displayName)
                Document.COLUMN_MIME_TYPE -> row.add(Document.MIME_TYPE_DIR)
                Document.COLUMN_FLAGS -> row.add(0)
                Document.COLUMN_SIZE -> row.add(0L)
                Document.COLUMN_LAST_MODIFIED -> row.add(System.currentTimeMillis())
                PowerampTrackProviderConsts.COLUMN_FLAGS -> row.add(
                    if (hasSubdirs) PowerampTrackProviderConsts.FLAG_HAS_SUBDIRS
                    else PowerampTrackProviderConsts.FLAG_HAS_NO_SUBDIRS
                )
                else -> row.add(null)
            }
        }
    }

    private fun addTrackRow(
        cursor: MatrixCursor,
        cols: Array<out String>,
        docId: String,
        track: TrackEntity,
        includeHeavyColumns: Boolean
    ) {
        val config = db.loadConfig()
        val isCached = cacheManager.getCachedAudioFile(track) != null
        val useDynamicUrl = !isCached &&
            !config.requiresPowerfinNetworkProxy &&
            config.playbackStrategy == PlaybackStrategy.DIRECT_STREAM_PLUS_CACHE

        val docFlags = if (track.hasCover) Document.FLAG_SUPPORTS_THUMBNAIL else 0
        val trackAlt = (track.discNumber.coerceAtLeast(1) * 1000) + track.trackNumber.coerceAtLeast(0)
        val displayFileName = track.fileName.ifBlank {
            "${track.trackNumber.toString().padStart(2, '0')} - ${track.title}.${track.container.ifBlank { "mp3" }}"
        }

        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                Document.COLUMN_DOCUMENT_ID -> row.add(docId)
                Document.COLUMN_DISPLAY_NAME -> row.add(displayFileName)
                Document.COLUMN_MIME_TYPE -> row.add(track.mimeType)
                Document.COLUMN_FLAGS -> row.add(docFlags)
                Document.COLUMN_SIZE -> row.add(if (isCached && track.cachedSize > 0L) track.cachedSize else track.sizeBytes)
                Document.COLUMN_LAST_MODIFIED -> row.add(track.modifiedMs)

                // Standard MediaStore columns read directly by Poweramp during Phase-2 metadata scan
                MediaStore.MediaColumns.TITLE -> row.add(track.title)
                MediaStore.Audio.AudioColumns.ARTIST -> row.add(track.artist)
                MediaStore.Audio.AudioColumns.ALBUM -> row.add(track.album)
                MediaStore.Audio.AudioColumns.ALBUM_ARTIST -> row.add(track.albumArtist)
                MediaStore.Audio.AudioColumns.DURATION -> row.add(track.durationMs)
                MediaStore.Audio.AudioColumns.TRACK -> row.add(trackAlt)
                MediaStore.Audio.AudioColumns.YEAR -> row.add(track.year)
                MediaStore.MediaColumns.BITRATE -> row.add(track.bitrate)
                PowerampTrackProviderConsts.COLUMN_GENRE -> row.add(track.genre)

                // Poweramp TrackProvider custom columns
                PowerampTrackProviderConsts.COLUMN_TRACK_ALT -> row.add(trackAlt)
                PowerampTrackProviderConsts.COLUMN_URL -> row.add(
                    if (useDynamicUrl) "" else null // Empty string signals Dynamic URL -> triggers CALL_GET_URL
                )
                PowerampTrackProviderConsts.COLUMN_TRACK_WAVE -> {
                    // Return precomputed 100-bar waveform from Jellyfin plugin (or empty byte array to prevent remote pre-scan traffic)
                    row.add(track.waveform ?: ByteArray(0))
                }
                PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS -> {
                    if (includeHeavyColumns && track.hasLyrics) {
                        val cachedLyrics = track.lyrics ?: api.fetchLyrics(config, track.id)?.also {
                            db.updateTrackLyrics(track.id, it)
                        }
                        row.add(cachedLyrics)
                    } else {
                        row.add(track.lyrics)
                    }
                }
                else -> row.add(null)
            }
        }
    }

    companion object {
        const val ROOT_ID = "powerfin_root"
        const val DOC_ROOT = "root"
        const val DOC_ARTISTS = "dir:artists"
        const val DOC_ALBUMS = "dir:albums"
        const val DOC_CACHED = "dir:cached"
        const val DOC_FAVORITES = "dir:favorites"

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
            MediaStore.Audio.AudioColumns.ALBUM_ARTIST,
            MediaStore.Audio.AudioColumns.DURATION,
            MediaStore.Audio.AudioColumns.TRACK,
            MediaStore.Audio.AudioColumns.YEAR,
            MediaStore.MediaColumns.BITRATE,
            PowerampTrackProviderConsts.COLUMN_GENRE,
            PowerampTrackProviderConsts.COLUMN_FLAGS,
            PowerampTrackProviderConsts.COLUMN_TRACK_ALT,
            PowerampTrackProviderConsts.COLUMN_TRACK_WAVE,
            PowerampTrackProviderConsts.COLUMN_URL
        )
    }
}
