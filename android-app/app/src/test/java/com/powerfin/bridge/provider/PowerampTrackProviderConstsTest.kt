package com.powerfin.bridge.provider

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Verifies that Poweramp Track Provider constants strictly match the official
 * maxmpz/powerampapi TrackProviderConsts.java contract.
 */
class PowerampTrackProviderConstsTest {

    @Test
    fun constantsMatchOfficialPowerampApi() {
        assertEquals("__flags", PowerampTrackProviderConsts.COLUMN_FLAGS)
        assertEquals(0x0001, PowerampTrackProviderConsts.FLAG_NO_SUBDIRS)
        assertEquals(0x0002, PowerampTrackProviderConsts.FLAG_HAS_SUBDIRS)
        assertEquals(0x0004, PowerampTrackProviderConsts.FLAG_HAS_LYRICS)
        assertEquals("url", PowerampTrackProviderConsts.COLUMN_URL)
        assertEquals("__dynamic_url", PowerampTrackProviderConsts.DYNAMIC_URL)
        assertEquals("track_wave", PowerampTrackProviderConsts.COLUMN_TRACK_WAVE)
        assertEquals("lyrics", PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS)
        assertEquals("lyrics_synced", PowerampTrackProviderConsts.COLUMN_TRACK_LYRICS_SYNCED)
        assertEquals("track_alt", PowerampTrackProviderConsts.COLUMN_TRACK_ALT)
        assertEquals("album_artist", PowerampTrackProviderConsts.COLUMN_ALBUM_ARTIST)
        assertEquals("genre", PowerampTrackProviderConsts.COLUMN_GENRE)
        assertEquals("headers", PowerampTrackProviderConsts.COLUMN_HEADERS)
        assertEquals("com.maxmpz.audioplayer:get_url", PowerampTrackProviderConsts.CALL_GET_URL)
        assertEquals("com.maxmpz.audioplayer:rescan", PowerampTrackProviderConsts.CALL_RESCAN)
        assertEquals("com.maxmpz.audioplayer:get_dir_metadata", PowerampTrackProviderConsts.CALL_GET_DIR_METADATA)
        assertEquals("ancestors", PowerampTrackProviderConsts.EXTRA_ANCESTORS)
        assertEquals(" [Cached]", PowerampTrackProviderConsts.OFFLINE_TITLE_SUFFIX)
    }
}
