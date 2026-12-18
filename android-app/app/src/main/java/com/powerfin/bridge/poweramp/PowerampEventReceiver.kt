package com.powerfin.bridge.poweramp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.powerfin.bridge.data.PowerfinDatabase
import com.powerfin.bridge.network.JellyfinApiClient
import com.powerfin.bridge.workers.TrackDownloadWorker
import java.util.concurrent.Executors

/**
 * Listens to Poweramp's TRACK_CHANGED broadcasts to:
 * 1. Pre-cache the next N tracks in the current album into the forever-cache before Poweramp needs them.
 * 2. Scrobble completed plays back to Jellyfin (works with and without the Powerfin Jellyfin plugin).
 */
class PowerampEventReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_TRACK_CHANGED) return

        val trackBundle = intent.getBundleExtra("track") ?: return
        val title = trackBundle.getString("title") ?: return
        val artist = trackBundle.getString("artist")

        val pendingResult = goAsync()
        executor.execute {
            try {
                val db = PowerfinDatabase.getInstance(context)
                val config = db.loadConfig()
                if (!config.isConfigured) return@execute

                // Scrobble previously playing track if it played for at least 30 seconds
                val prevId = db.getSetting(KEY_LAST_PLAYING_ID)
                val prevStart = db.getSetting(KEY_LAST_PLAYING_TS, "0").toLongOrNull() ?: 0L
                val now = System.currentTimeMillis()
                if (prevId.isNotBlank() && (now - prevStart) >= 30_000L) {
                    JellyfinApiClient().scrobblePlayed(config, prevId)
                }

                val currentTrack = db.findTrackByTitleAndArtist(title, artist) ?: return@execute
                db.touchTrackAccess(currentTrack.id)
                db.putSetting(KEY_LAST_PLAYING_ID, currentTrack.id)
                db.putSetting(KEY_LAST_PLAYING_TS, now.toString())

                // Pre-cache the NEXT N tracks in the album (current track is already streamed & cached live)
                val lookahead = config.precacheNextCount.coerceIn(0, 5)
                if (lookahead > 0) {
                    val albumTracks = db.getTracksInAlbum(currentTrack.albumId)
                    val currentIdx = albumTracks.indexOfFirst { it.id == currentTrack.id }
                    if (currentIdx >= 0) {
                        val toCache = albumTracks
                            .drop(currentIdx + 1)
                            .take(lookahead)
                            .filter { !it.isCached }
                            .map { it.id }
                        if (toCache.isNotEmpty()) {
                            TrackDownloadWorker.enqueueTracks(context, toCache)
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val ACTION_TRACK_CHANGED = "com.maxmpz.audioplayer.TRACK_CHANGED"
        private const val KEY_LAST_PLAYING_ID = "runtime_last_playing_track_id"
        private const val KEY_LAST_PLAYING_TS = "runtime_last_playing_ts"
        private val executor = Executors.newSingleThreadExecutor()
    }
}
