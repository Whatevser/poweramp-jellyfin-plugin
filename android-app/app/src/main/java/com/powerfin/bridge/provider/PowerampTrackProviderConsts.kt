package com.powerfin.bridge.provider

/**
 * Exact constants from official maxmpz/powerampapi TrackProviderConsts.java.
 * Poweramp reads these extra Cursor columns and ContentProvider.call() methods
 * from any DocumentsProvider declaring <meta-data android:name="com.maxmpz.PowerampTrackProvider" android:value="true" />.
 */
object PowerampTrackProviderConsts {
    // Custom directory & track columns (exact strings from TrackProviderConsts.java)
    const val COLUMN_ALBUM_ARTIST = "album_artist"
    const val COLUMN_GENRE = "genre"
    const val COLUMN_TRACK_ALT = "track_alt"
    const val COLUMN_BITS_PER_SAMPLE = "bits_per_sample"
    const val COLUMN_URL = "url"
    const val COLUMN_TRACK_LYRICS = "lyrics"
    const val COLUMN_TRACK_LYRICS_SYNCED = "lyrics_synced"
    const val COLUMN_TRACK_WAVE = "track_wave"
    const val COLUMN_HEADERS = "headers"
    const val COLUMN_COOKIES = "cookies"
    const val COLUMN_HTTP_METHOD = "method"
    const val COLUMN_FLAGS = "__flags"

    // Custom COLUMN_FLAGS bits (exact values from TrackProviderConsts.java)
    const val FLAG_NO_SUBDIRS = 0x0001
    const val FLAG_HAS_SUBDIRS = 0x0002
    const val FLAG_HAS_LYRICS = 0x0004

    // Special COLUMN_URL marker telling Poweramp to query CALL_GET_URL at playback time
    const val DYNAMIC_URL = "__dynamic_url"

    // ContentProvider.call() method names (exact strings from TrackProviderConsts.java)
    const val CALL_GET_URL = "com.maxmpz.audioplayer:get_url"
    const val CALL_RESCAN = "com.maxmpz.audioplayer:rescan"
    const val CALL_GET_DIR_METADATA = "com.maxmpz.audioplayer:get_dir_metadata"

    // CALL_GET_DIR_METADATA Bundle extra key (String[] of ancestor document IDs)
    const val EXTRA_ANCESTORS = "ancestors"

    // Suffix appended to cached track titles in Poweramp when "Mark Cached in Poweramp" is enabled.
    // Using a suffix preserves A-Z title sorting in Poweramp's library categories.
    const val OFFLINE_TITLE_SUFFIX = " [Cached]"
    const val LEGACY_OFFLINE_TITLE_SUFFIX = " [Offline]"
}
