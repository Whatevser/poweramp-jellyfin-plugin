package com.powerfin.bridge.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/**
 * Multi-process safe WAL-mode SQLite database shared cleanly between MainActivity,
 * WorkManager workers, and the isolated :provider DocumentsProvider process.
 */
class PowerfinDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE tracks (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                album_artist TEXT NOT NULL,
                album TEXT NOT NULL,
                album_id TEXT NOT NULL,
                genre TEXT NOT NULL,
                track_number INTEGER NOT NULL,
                disc_number INTEGER NOT NULL,
                year INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL,
                bitrate INTEGER NOT NULL,
                size_bytes INTEGER NOT NULL,
                container TEXT NOT NULL,
                mime_type TEXT NOT NULL,
                file_name TEXT NOT NULL,
                is_favorite INTEGER NOT NULL DEFAULT 0,
                play_count INTEGER NOT NULL DEFAULT 0,
                has_cover INTEGER NOT NULL DEFAULT 0,
                has_lyrics INTEGER NOT NULL DEFAULT 0,
                lyrics TEXT,
                modified_ms INTEGER NOT NULL DEFAULT 0,
                is_cached INTEGER NOT NULL DEFAULT 0,
                cached_path TEXT,
                cached_size INTEGER NOT NULL DEFAULT 0,
                cached_codec TEXT NOT NULL DEFAULT '',
                last_accessed_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )

        db.execSQL("CREATE INDEX idx_tracks_album_artist ON tracks(album_artist)")
        db.execSQL("CREATE INDEX idx_tracks_album_id ON tracks(album_id)")
        db.execSQL("CREATE INDEX idx_tracks_cached ON tracks(is_cached)")
        db.execSQL("CREATE INDEX idx_tracks_favorite ON tracks(is_favorite)")
        db.execSQL("CREATE INDEX idx_tracks_last_accessed ON tracks(last_accessed_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Reclaim any legacy v1.0 waveform BLOBs cleanly without disturbing cached tracks or settings.
            runCatching { db.execSQL("UPDATE tracks SET waveform = NULL") }
        }
        if (oldVersion < 3) {
            runCatching { db.execSQL("ALTER TABLE tracks ADD COLUMN cached_codec TEXT NOT NULL DEFAULT ''") }
        }
        if (oldVersion < 4) {
            // Reset delta cursor once so the next sync refreshes embedded has_lyrics flags across existing tracks.
            runCatching { db.execSQL("DELETE FROM settings WHERE key = 'last_sync_cursor'") }
        }
    }

    // --- Settings (driven exclusively by SettingsSchema.entries) ---

    fun getSetting(key: String, defaultValue: String = ""): String {
        readableDatabase.rawQuery("SELECT value FROM settings WHERE key = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else defaultValue
        }
    }

    private fun getAllSettingsMap(): Map<String, String> {
        val map = HashMap<String, String>()
        readableDatabase.rawQuery("SELECT key, value FROM settings", null).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = c.getString(1)
            }
        }
        return map
    }

    fun putSetting(key: String, value: String) {
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        writableDatabase.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadConfig(): AppConfig {
        val stored = getAllSettingsMap()
        var config = AppConfig()

        for (spec in SettingsSchema.entries) {
            val raw = stored[spec.dbKey]
            val decoded = when {
                raw == null -> spec.defaultValue
                spec.security == StorageSecurity.ENCRYPTED -> KeystoreCrypto.decrypt(raw)
                else -> raw
            }
            config = spec.write(config, decoded)
        }

        // Seamless migration from earlier installs that stored flat `server_url` / `cache_unlimited`.
        if (config.serverHost.isBlank()) {
            val legacyUrl = stored["server_url"].orEmpty()
            if (legacyUrl.isNotBlank()) {
                val parsed = ServerUrlHelper.parseInput(legacyUrl)
                config = config.copy(
                    serverScheme = parsed.scheme,
                    serverHost = parsed.host,
                    serverPort = parsed.port,
                    serverBasePath = parsed.basePath
                )
            }
        }
        if (!stored.containsKey("cache_policy") && stored.containsKey("cache_unlimited")) {
            val unlimited = stored["cache_unlimited"] == "true"
            config = config.copy(
                cachePolicy = if (unlimited) CachePolicy.FOREVER else CachePolicy.MAX_SIZE_MB
            )
        }
        if (!stored.containsKey("max_cache_mb") && stored.containsKey("max_cache_gb")) {
            val legacyGb = stored["max_cache_gb"]?.toIntOrNull() ?: 4
            config = config.copy(
                maxCacheMb = (legacyGb * 1024).coerceIn(1, AppConfig.MAX_CACHE_MB_LIMIT)
            )
        }
        if (!stored.containsKey("reverse_proxy_enabled")) {
            val hadReverseProxyData = config.serverBasePath.isNotBlank() ||
                config.reverseProxyBasicUsername.isNotBlank() ||
                config.reverseProxyHeaderName.isNotBlank()
            if (hadReverseProxyData) {
                config = config.copy(reverseProxyEnabled = true)
            }
        }

        if (config.deviceId.isBlank()) {
            val newId = "powerfin-" + UUID.randomUUID().toString().replace("-", "").take(16)
            putSetting("device_id", newId)
            config = config.copy(deviceId = newId)
        }

        return config
    }

    fun saveConfig(config: AppConfig) {
        val effective = if (config.deviceId.isBlank()) {
            config.copy(deviceId = "powerfin-" + UUID.randomUUID().toString().replace("-", "").take(16))
        } else {
            config
        }

        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues()
            for (spec in SettingsSchema.entries) {
                val plain = spec.read(effective)
                val toStore = if (spec.security == StorageSecurity.ENCRYPTED) {
                    KeystoreCrypto.encrypt(plain)
                } else {
                    plain
                }
                cv.clear()
                cv.put("key", spec.dbKey)
                cv.put("value", toStore)
                db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // --- Track Catalog ---

    private data class ExistingTrackSnapshot(
        val isCached: Boolean,
        val cachedPath: String?,
        val cachedSize: Long,
        val cachedCodec: String,
        val lyrics: String?,
        val lastAccessedMs: Long,
        val fingerprint: String
    )

    fun upsertTracksPreservingCache(
        tracks: List<TrackEntity>,
        replaceFullCatalog: Boolean,
        deletedIds: List<String> = emptyList()
    ): CatalogSyncDiff {
        val db = writableDatabase
        var addedCount = 0
        var updatedCount = 0
        var deletedCount = 0

        db.beginTransaction()
        try {
            val existing = HashMap<String, ExistingTrackSnapshot>()
            db.rawQuery(
                """
                SELECT id, is_cached, cached_path, cached_size, cached_codec, lyrics, last_accessed_ms,
                       title, artist, album_artist, album, album_id, track_number, disc_number,
                       duration_ms, size_bytes, is_favorite, has_lyrics, modified_ms
                FROM tracks
                """.trimIndent(),
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val fp = buildTrackFingerprint(
                        title = c.getString(7),
                        artist = c.getString(8),
                        albumArtist = c.getString(9),
                        album = c.getString(10),
                        albumId = c.getString(11),
                        trackNumber = c.getInt(12),
                        discNumber = c.getInt(13),
                        durationMs = c.getLong(14),
                        sizeBytes = c.getLong(15),
                        isFavorite = c.getInt(16) == 1,
                        hasLyrics = c.getInt(17) == 1,
                        modifiedMs = c.getLong(18)
                    )
                    existing[id] = ExistingTrackSnapshot(
                        isCached = c.getInt(1) == 1,
                        cachedPath = c.getString(2),
                        cachedSize = c.getLong(3),
                        cachedCodec = c.getString(4).orEmpty(),
                        lyrics = c.getString(5),
                        lastAccessedMs = c.getLong(6),
                        fingerprint = fp
                    )
                }
            }

            if (replaceFullCatalog) {
                val incomingIds = tracks.mapTo(HashSet()) { it.id }
                for (existingId in existing.keys) {
                    if (existingId !in incomingIds) {
                        deletedCount += db.delete("tracks", "id = ?", arrayOf(existingId))
                    }
                }
            } else {
                for (delId in deletedIds) {
                    deletedCount += db.delete("tracks", "id = ?", arrayOf(delId))
                }
            }

            val cv = ContentValues()
            for (t in tracks) {
                val prev = existing[t.id]
                val incomingFp = buildTrackFingerprint(
                    title = t.title,
                    artist = t.artist,
                    albumArtist = t.albumArtist,
                    album = t.album,
                    albumId = t.albumId,
                    trackNumber = t.trackNumber,
                    discNumber = t.discNumber,
                    durationMs = t.durationMs,
                    sizeBytes = t.sizeBytes,
                    isFavorite = t.isFavorite,
                    hasLyrics = t.hasLyrics || !prev?.lyrics.isNullOrBlank(),
                    modifiedMs = t.modifiedMs
                )
                if (prev == null) {
                    addedCount++
                } else if (prev.fingerprint != incomingFp) {
                    updatedCount++
                }

                cv.clear()
                cv.put("id", t.id)
                cv.put("title", t.title)
                cv.put("artist", t.artist)
                cv.put("album_artist", t.albumArtist)
                cv.put("album", t.album)
                cv.put("album_id", t.albumId)
                cv.put("genre", t.genre)
                cv.put("track_number", t.trackNumber)
                cv.put("disc_number", t.discNumber)
                cv.put("year", t.year)
                cv.put("duration_ms", t.durationMs)
                cv.put("bitrate", t.bitrate)
                cv.put("size_bytes", t.sizeBytes)
                cv.put("container", t.container)
                cv.put("mime_type", t.mimeType)
                cv.put("file_name", t.fileName)
                cv.put("is_favorite", if (t.isFavorite) 1 else 0)
                cv.put("play_count", t.playCount)
                cv.put("has_cover", if (t.hasCover) 1 else 0)
                cv.put("has_lyrics", if (t.hasLyrics || !prev?.lyrics.isNullOrBlank()) 1 else 0)
                val lyricsVal = t.lyrics ?: prev?.lyrics
                if (lyricsVal != null) cv.put("lyrics", lyricsVal) else cv.putNull("lyrics")
                cv.put("modified_ms", t.modifiedMs)
                cv.put("is_cached", if (prev?.isCached == true) 1 else 0)
                if (prev?.cachedPath != null) cv.put("cached_path", prev.cachedPath) else cv.putNull("cached_path")
                cv.put("cached_size", prev?.cachedSize ?: 0L)
                cv.put("cached_codec", prev?.cachedCodec.orEmpty())
                val prevAccess = prev?.lastAccessedMs ?: 0L
                cv.put("last_accessed_ms", if (prevAccess > 0L) prevAccess else System.currentTimeMillis())

                db.insertWithOnConflict("tracks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            db.setTransactionSuccessful()
            val finalTotal = (existing.size - deletedCount + addedCount).coerceAtLeast(0)
            return CatalogSyncDiff(
                added = addedCount,
                updated = updatedCount,
                deleted = deletedCount,
                total = finalTotal
            )
        } finally {
            db.endTransaction()
        }
    }

    private fun buildTrackFingerprint(
        title: String,
        artist: String,
        albumArtist: String,
        album: String,
        albumId: String,
        trackNumber: Int,
        discNumber: Int,
        durationMs: Long,
        sizeBytes: Long,
        isFavorite: Boolean,
        hasLyrics: Boolean,
        modifiedMs: Long
    ): String = "$title|$artist|$albumArtist|$album|$albumId|$trackNumber|$discNumber|$durationMs|$sizeBytes|$isFavorite|$hasLyrics|$modifiedMs"

    fun getTrackById(id: String): TrackEntity? {
        readableDatabase.rawQuery("SELECT * FROM tracks WHERE id = ? LIMIT 1", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) c.toTrackEntity() else null
        }
    }

    fun findTrackByTitleAndArtist(title: String, artist: String?): TrackEntity? {
        val cleanTitle = title
            .removeSuffix(" [Cached]")
            .removeSuffix(" [Offline]")
            .trim()
        val sql = if (!artist.isNullOrBlank()) {
            "SELECT * FROM tracks WHERE LOWER(title) = LOWER(?) AND (LOWER(artist) = LOWER(?) OR LOWER(album_artist) = LOWER(?)) LIMIT 1"
        } else {
            "SELECT * FROM tracks WHERE LOWER(title) = LOWER(?) LIMIT 1"
        }
        val args = if (!artist.isNullOrBlank()) arrayOf(cleanTitle, artist, artist) else arrayOf(cleanTitle)
        readableDatabase.rawQuery(sql, args).use { c ->
            return if (c.moveToFirst()) c.toTrackEntity() else null
        }
    }

    fun getAllAlbumsWithLastModified(): List<AlbumSummary> {
        val list = ArrayList<AlbumSummary>()
        readableDatabase.rawQuery(
            """
            SELECT album_id, album, MIN(album_artist), COALESCE(MAX(modified_ms), 0)
            FROM tracks
            GROUP BY album_id
            ORDER BY album COLLATE NOCASE ASC, album_id ASC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(AlbumSummary(c.getString(0), c.getString(1), c.getString(2), c.getLong(3)))
            }
        }
        return list
    }

    fun getAlbumSummary(albumId: String): AlbumSummary? {
        readableDatabase.rawQuery(
            """
            SELECT album_id, album, MIN(album_artist), COALESCE(MAX(modified_ms), 0)
            FROM tracks
            WHERE album_id = ?
            GROUP BY album_id
            LIMIT 1
            """.trimIndent(),
            arrayOf(albumId)
        ).use { c ->
            return if (c.moveToFirst()) {
                AlbumSummary(c.getString(0), c.getString(1), c.getString(2), c.getLong(3))
            } else null
        }
    }

    fun hasAnyCachedTracks(): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM tracks WHERE is_cached = 1 LIMIT 1", null).use { c ->
            return c.moveToFirst()
        }
    }

    fun hasAnyFavoriteTracks(): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM tracks WHERE is_favorite = 1 LIMIT 1", null).use { c ->
            return c.moveToFirst()
        }
    }

    fun getTracksInAlbum(albumId: String): List<TrackEntity> {
        val list = ArrayList<TrackEntity>()
        readableDatabase.rawQuery(
            "SELECT * FROM tracks WHERE album_id = ? ORDER BY disc_number ASC, track_number ASC, title COLLATE NOCASE ASC",
            arrayOf(albumId)
        ).use { c ->
            while (c.moveToNext()) list.add(c.toTrackEntity())
        }
        return list
    }

    fun getCachedTracks(sort: CachedTracksSort = CachedTracksSort.MOST_RECENT): List<TrackEntity> {
        val orderClause = when (sort) {
            CachedTracksSort.MOST_RECENT -> "last_accessed_ms DESC, title COLLATE NOCASE ASC"
            CachedTracksSort.LARGEST -> "cached_size DESC, last_accessed_ms DESC"
            CachedTracksSort.TITLE_AZ -> "title COLLATE NOCASE ASC, album_artist COLLATE NOCASE ASC"
        }
        val list = ArrayList<TrackEntity>()
        readableDatabase.rawQuery(
            "SELECT * FROM tracks WHERE is_cached = 1 ORDER BY $orderClause",
            null
        ).use { c ->
            while (c.moveToNext()) list.add(c.toTrackEntity())
        }
        return list
    }

    /**
     * Returns one (albumId, representativeTrackId) pair per distinct album in the catalog
     * for lightweight album cover art prefetching (never downloads MP3/audio files).
     */
    fun getAlbumsForCoverPrefetch(): List<Pair<String, String>> {
        val list = ArrayList<Pair<String, String>>()
        readableDatabase.rawQuery(
            "SELECT album_id, MIN(id) FROM tracks WHERE album_id != '' GROUP BY album_id",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.getString(0) to c.getString(1))
            }
        }
        return list
    }

    fun getCacheStateModifiedMs(): Long =
        getSetting(KEY_CACHE_STATE_MODIFIED_MS, "0").toLongOrNull() ?: 0L

    fun getOrCreateLoopbackToken(): String {
        val existing = getSetting(KEY_LOOPBACK_AUTH_TOKEN, "").trim()
        if (existing.length >= 16) return existing
        val generated = UUID.randomUUID().toString().replace("-", "")
        putSetting(KEY_LOOPBACK_AUTH_TOKEN, generated)
        return generated
    }

    fun getPreferredLoopbackPort(): Int =
        getSetting(KEY_LOOPBACK_PORT, "0").toIntOrNull() ?: 0

    fun savePreferredLoopbackPort(port: Int) {
        if (port in 1024..65535) {
            putSetting(KEY_LOOPBACK_PORT, port.toString())
        }
    }

    fun getAllTrackIds(): Set<String> {
        val ids = HashSet<String>()
        readableDatabase.rawQuery("SELECT id FROM tracks", null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0))
        }
        return ids
    }

    fun getAllAlbumIds(): Set<String> {
        val ids = HashSet<String>()
        readableDatabase.rawQuery("SELECT DISTINCT album_id FROM tracks WHERE album_id != ''", null).use { c ->
            while (c.moveToNext()) ids.add(c.getString(0))
        }
        return ids
    }

    fun getTrackToAlbumMap(): Map<String, String> {
        val map = HashMap<String, String>()
        readableDatabase.rawQuery("SELECT id, album_id FROM tracks", null).use { c ->
            while (c.moveToNext()) {
                val albumId = c.getString(1).orEmpty()
                if (albumId.isNotBlank()) {
                    map[c.getString(0)] = albumId
                }
            }
        }
        return map
    }

    fun getActiveCachedPaths(): Set<String> {
        val paths = HashSet<String>()
        readableDatabase.rawQuery(
            "SELECT cached_path FROM tracks WHERE is_cached = 1 AND cached_path IS NOT NULL AND cached_path != ''",
            null
        ).use { c ->
            while (c.moveToNext()) paths.add(c.getString(0))
        }
        return paths
    }

    fun bumpAllTrackModifiedTimestamps(nowMs: Long = System.currentTimeMillis()) {
        val cv = ContentValues().apply {
            put("modified_ms", nowMs)
        }
        writableDatabase.update("tracks", cv, null, null)
    }

    fun getUncachedTrackIds(limit: Int = 10_000): List<String> {
        val list = ArrayList<String>()
        readableDatabase.rawQuery(
            "SELECT id FROM tracks WHERE is_cached = 0 ORDER BY album_artist ASC, album ASC, disc_number ASC, track_number ASC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) list.add(c.getString(0))
        }
        return list
    }

    fun getFavoriteTracks(): List<TrackEntity> {
        val list = ArrayList<TrackEntity>()
        readableDatabase.rawQuery(
            "SELECT * FROM tracks WHERE is_favorite = 1 ORDER BY title COLLATE NOCASE ASC",
            null
        ).use { c ->
            while (c.moveToNext()) list.add(c.toTrackEntity())
        }
        return list
    }

    fun getLeastRecentlyUsedCachedTracks(): List<TrackEntity> {
        val list = ArrayList<TrackEntity>()
        readableDatabase.rawQuery(
            "SELECT * FROM tracks WHERE is_cached = 1 ORDER BY last_accessed_ms ASC, id ASC",
            null
        ).use { c ->
            while (c.moveToNext()) list.add(c.toTrackEntity())
        }
        return list
    }

    fun markTrackCached(id: String, path: String, sizeBytes: Long, cachedCodec: String = "") {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("is_cached", 1)
            put("cached_path", path)
            put("cached_size", sizeBytes)
            put("cached_codec", cachedCodec)
            put("last_accessed_ms", now)
        }
        writableDatabase.update("tracks", cv, "id = ?", arrayOf(id))
        putSetting(KEY_CACHE_STATE_MODIFIED_MS, now.toString())
    }

    fun markTrackUncached(id: String) {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("is_cached", 0)
            putNull("cached_path")
            put("cached_size", 0L)
            put("cached_codec", "")
        }
        writableDatabase.update("tracks", cv, "id = ?", arrayOf(id))
        putSetting(KEY_CACHE_STATE_MODIFIED_MS, now.toString())
    }

    fun touchTrackAccess(id: String) {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("last_accessed_ms", now)
        }
        writableDatabase.update("tracks", cv, "id = ?", arrayOf(id))
    }

    fun updateTrackLyrics(id: String, lyrics: String) {
        val cv = ContentValues().apply {
            put("lyrics", lyrics)
            put("has_lyrics", 1)
        }
        writableDatabase.update("tracks", cv, "id = ?", arrayOf(id))
    }

    fun clearAllCacheFlags() {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("is_cached", 0)
            putNull("cached_path")
            put("cached_size", 0L)
            put("cached_codec", "")
        }
        writableDatabase.update("tracks", cv, "is_cached = 1", null)
        putSetting(KEY_CACHE_STATE_MODIFIED_MS, now.toString())
    }

    fun getStats(): LibraryStats {
        var tracks = 0
        var albums = 0
        var artists = 0
        var cached = 0
        var cachedBytes = 0L

        readableDatabase.rawQuery(
            """
            SELECT
                COUNT(*),
                COUNT(DISTINCT album_id),
                COUNT(DISTINCT album_artist),
                COALESCE(SUM(CASE WHEN is_cached = 1 THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN is_cached = 1 THEN cached_size ELSE 0 END), 0)
            FROM tracks
            """.trimIndent(),
            null
        ).use { c ->
            if (c.moveToFirst()) {
                tracks = c.getInt(0)
                albums = c.getInt(1)
                artists = c.getInt(2)
                cached = c.getInt(3)
                cachedBytes = c.getLong(4)
            }
        }

        return LibraryStats(tracks, albums, artists, cached, cachedBytes)
    }

    private fun Cursor.toTrackEntity(): TrackEntity = TrackEntity(
        id = getString(getColumnIndexOrThrow("id")),
        title = getString(getColumnIndexOrThrow("title")),
        artist = getString(getColumnIndexOrThrow("artist")),
        albumArtist = getString(getColumnIndexOrThrow("album_artist")),
        album = getString(getColumnIndexOrThrow("album")),
        albumId = getString(getColumnIndexOrThrow("album_id")),
        genre = getString(getColumnIndexOrThrow("genre")),
        trackNumber = getInt(getColumnIndexOrThrow("track_number")),
        discNumber = getInt(getColumnIndexOrThrow("disc_number")),
        year = getInt(getColumnIndexOrThrow("year")),
        durationMs = getLong(getColumnIndexOrThrow("duration_ms")),
        bitrate = getInt(getColumnIndexOrThrow("bitrate")),
        sizeBytes = getLong(getColumnIndexOrThrow("size_bytes")),
        container = getString(getColumnIndexOrThrow("container")),
        mimeType = getString(getColumnIndexOrThrow("mime_type")),
        fileName = getString(getColumnIndexOrThrow("file_name")),
        isFavorite = getInt(getColumnIndexOrThrow("is_favorite")) == 1,
        playCount = getInt(getColumnIndexOrThrow("play_count")),
        hasCover = getInt(getColumnIndexOrThrow("has_cover")) == 1,
        hasLyrics = getInt(getColumnIndexOrThrow("has_lyrics")) == 1,
        lyrics = getString(getColumnIndexOrThrow("lyrics")),
        modifiedMs = getLong(getColumnIndexOrThrow("modified_ms")),
        isCached = getInt(getColumnIndexOrThrow("is_cached")) == 1,
        cachedPath = getString(getColumnIndexOrThrow("cached_path")),
        cachedSize = getLong(getColumnIndexOrThrow("cached_size")),
        cachedCodec = getColumnIndex("cached_codec").let { if (it >= 0) getString(it).orEmpty() else "" },
        lastAccessedMs = getLong(getColumnIndexOrThrow("last_accessed_ms"))
    )

    companion object {
        private const val DB_NAME = "powerfin_catalog.db"
        private const val DB_VERSION = 4
        private const val KEY_CACHE_STATE_MODIFIED_MS = "runtime_cache_state_modified_ms"
        private const val KEY_LOOPBACK_AUTH_TOKEN = "runtime_loopback_auth_token"
        private const val KEY_LOOPBACK_PORT = "runtime_loopback_port"

        @Volatile
        private var instance: PowerfinDatabase? = null

        fun getInstance(context: Context): PowerfinDatabase =
            instance ?: synchronized(this) {
                instance ?: PowerfinDatabase(context).also { instance = it }
            }
    }
}
