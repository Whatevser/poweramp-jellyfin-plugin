package com.powerfin.bridge.provider

/**
 * Constants matching maxmpz/powerampapi TrackProviderConsts contract.
 * Poweramp reads these extra Cursor columns and ContentProvider.call() methods
 * from any DocumentsProvider declaring <meta-data android:name="com.maxmpz.PowerampTrackProvider" android:value="true" />.
 */
object PowerampTrackProviderConsts {
    // Custom directory & track columns
    const val COLUMN_FLAGS = "pa_flags"
    const val COLUMN_URL = "pa_url"
    const val COLUMN_TRACK_WAVE = "pa_track_wave"
    const val COLUMN_TRACK_LYRICS = "pa_track_lyrics"
    const val COLUMN_TRACK_ALT = "pa_track_alt"
    const val COLUMN_ALBUM_ARTIST = "album_artist"
    const val COLUMN_GENRE = "genre"

    // Custom COLUMN_FLAGS bits for folder hierarchy optimization
    const val FLAG_HAS_SUBDIRS = 1
    const val FLAG_HAS_NO_SUBDIRS = 2

    // Dynamic URL & deep hierarchy ContentProvider.call() methods
    const val CALL_GET_URL = "com.maxmpz.poweramp:get_url"
    const val CALL_GET_DIR_METADATA = "com.maxmpz.poweramp:get_dir_metadata"

    // Extra keys for call() Bundle responses
    const val EXTRA_URL = "url"
    const val EXTRA_HEADERS = "headers"
    const val EXTRA_DIR_PATH = "path"
}
