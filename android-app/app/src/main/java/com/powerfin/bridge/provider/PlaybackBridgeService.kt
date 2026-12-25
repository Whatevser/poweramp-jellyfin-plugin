package com.powerfin.bridge.provider

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.powerfin.bridge.R
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure lease-timing calculator shared by [PlaybackBridgeService] and JVM unit tests.
 */
internal object PlaybackBridgeLeasePolicy {
    const val MIN_IDLE_HOLD_MS = 25_000L
    const val PAUSED_STOP_GRACE_MS = 20_000L
    const val TRACK_END_MARGIN_MS = 35_000L
    const val MAX_SINGLE_LEASE_MS = 15L * 60L * 1000L

    fun computeLeaseDurationMs(trackDurationMs: Long): Long {
        val target = if (trackDurationMs > 0L) {
            trackDurationMs + TRACK_END_MARGIN_MS
        } else {
            MIN_IDLE_HOLD_MS
        }
        return target.coerceIn(MIN_IDLE_HOLD_MS, MAX_SINGLE_LEASE_MS)
    }

    fun computeNextStopDelayMs(
        nowMs: Long,
        leaseUntilMs: Long,
        activeTransfers: Int,
        isPaused: Boolean
    ): Long? {
        if (activeTransfers > 0) return null
        if (isPaused) return PAUSED_STOP_GRACE_MS
        return (leaseUntilMs - nowMs).coerceAtLeast(MIN_IDLE_HOLD_MS)
    }
}

/**
 * Lightweight, strictly on-demand Foreground Service running inside the `:provider` process.
 *
 * Why this exists:
 * On Android 14+ (and aggressive OEM ROMs like Nubia/Redmagic/MIUI), setting Battery Optimization
 * to "Unrestricted" exempts an app from Doze mode, NOT from Android's Cached Apps Freezer
 * (`CachedAppOptimizer`). Once Poweramp's ~1 ms `CALL_GET_URL` Binder call returns, `:provider`
 * drops to cached state and is frozen ~10 seconds later — which causes Android 14+ to tear down
 * active loopback `127.0.0.1` TCP sockets (`SOCK_DESTROY`) and clip the last ~5–15 seconds of tracks.
 *
 * Lifecycle:
 * - Starts ONLY when Poweramp requests/streams a Powerfin track.
 * - Uses a silent `IMPORTANCE_MIN` `mediaPlayback` foreground notification (no 6h Android 15 limit).
 * - Automatically stops itself (~20s after Poweramp pauses, or once the track lease expires with
 *   no active transfers), so ZERO background service lingers when music is not playing.
 * - Fully crash-safe: if background FGS start is blocked (battery optimization still enabled),
 *   the exception is caught and logged to [PlaybackTraceStore] without affecting playback.
 */
class PlaybackBridgeService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var traceStore: PlaybackTraceStore? = null
    private var statusReceiverRegistered = false
    private var foregroundStarted = false

    private val stopRunnable = Runnable { evaluateAutoStop() }

    private val powerampStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_POWERAMP_STATUS_CHANGED) return
            val paused = intent.getBooleanExtra("paused", false)
            isPowerampPaused.set(paused)
            if (paused) {
                leaseUntilMs.set(System.currentTimeMillis() + PlaybackBridgeLeasePolicy.PAUSED_STOP_GRACE_MS)
            } else {
                val resumeHold = PlaybackBridgeLeasePolicy.computeLeaseDurationMs(lastTrackDurationMs.get())
                extendLease(resumeHold)
            }
            rescheduleAutoStop()
        }
    }

    override fun onCreate() {
        super.onCreate()
        traceStore = PlaybackTraceStore.forContext(this)
        activeServiceInstance = this
        ensureNotificationChannel()
        runCatching {
            ContextCompat.registerReceiver(
                this,
                powerampStatusReceiver,
                IntentFilter(ACTION_POWERAMP_STATUS_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
            statusReceiverRegistered = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always satisfy startForegroundService() contract immediately to avoid ANR / ForegroundServiceDidNotStartInTimeException.
        val trackTitle = intent?.getStringExtra(EXTRA_TRACK_TITLE).orEmpty()
        val ok = promoteToForeground(trackTitle)
        if (!ok) {
            stopSelf()
            return START_NOT_STICKY
        }

        val durationMs = intent?.getLongExtra(EXTRA_DURATION_MS, 0L) ?: 0L
        if (durationMs > 0L) {
            isPowerampPaused.set(false)
            extendLease(PlaybackBridgeLeasePolicy.computeLeaseDurationMs(durationMs))
        } else {
            extendLease(PlaybackBridgeLeasePolicy.MIN_IDLE_HOLD_MS)
        }

        rescheduleAutoStop()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(stopRunnable)
        if (statusReceiverRegistered) {
            runCatching { unregisterReceiver(powerampStatusReceiver) }
            statusReceiverRegistered = false
        }
        if (activeServiceInstance === this) {
            activeServiceInstance = null
        }
        serviceRunning.set(false)
        if (foregroundStarted) {
            traceStore?.append("FGS_STOPPED")
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground(trackTitle: String): Boolean {
        val notification = buildNotification(trackTitle)
        return try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
            if (!foregroundStarted) {
                foregroundStarted = true
                serviceRunning.set(true)
                blockedLogged.set(false)
                traceStore?.append("FGS_STARTED")
            }
            true
        } catch (th: Throwable) {
            serviceRunning.set(false)
            if (blockedLogged.compareAndSet(false, true)) {
                traceStore?.append("FGS_ERR ${th.javaClass.simpleName}: ${th.message ?: "startForeground failed"}")
            }
            false
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Local Audio Bridge",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Keeps Powerfin's local Poweramp audio bridge awake only during active playback."
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(trackTitle: String): Notification {
        val content = if (trackTitle.isNotBlank()) {
            "Serving \"$trackTitle\" to Poweramp"
        } else {
            "Serving local audio to Poweramp"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_vector)
            .setContentTitle("Powerfin Audio Bridge")
            .setContentText(content)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    internal fun rescheduleAutoStop() {
        mainHandler.removeCallbacks(stopRunnable)
        val delayMs = PlaybackBridgeLeasePolicy.computeNextStopDelayMs(
            nowMs = System.currentTimeMillis(),
            leaseUntilMs = leaseUntilMs.get(),
            activeTransfers = activeTransfers.get(),
            isPaused = isPowerampPaused.get()
        ) ?: return
        mainHandler.postDelayed(stopRunnable, delayMs)
    }

    private fun evaluateAutoStop() {
        if (activeTransfers.get() > 0) return
        val now = System.currentTimeMillis()
        if (!isPowerampPaused.get() && now < leaseUntilMs.get()) {
            val remaining = (leaseUntilMs.get() - now).coerceAtLeast(2_000L)
            mainHandler.postDelayed(stopRunnable, remaining)
            return
        }
        serviceRunning.set(false)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    companion object {
        private const val CHANNEL_ID = "powerfin_playback_bridge"
        private const val NOTIFICATION_ID = 4815
        private const val EXTRA_TRACK_TITLE = "track_title"
        private const val EXTRA_DURATION_MS = "duration_ms"
        private const val ACTION_POWERAMP_STATUS_CHANGED = "com.maxmpz.audioplayer.STATUS_CHANGED"

        private val activeTransfers = AtomicInteger(0)
        private val leaseUntilMs = AtomicLong(0L)
        private val lastTrackDurationMs = AtomicLong(0L)
        private val isPowerampPaused = AtomicBoolean(false)
        private val serviceRunning = AtomicBoolean(false)
        private val blockedLogged = AtomicBoolean(false)

        @Volatile
        private var activeServiceInstance: PlaybackBridgeService? = null

        fun isBatteryOptimizationIgnored(context: Context): Boolean {
            val pm = context.getSystemService(PowerManager::class.java) ?: return false
            return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
        }

        fun acquireTrackLease(
            context: Context,
            trackTitle: String,
            trackDurationMs: Long,
            traceStore: PlaybackTraceStore? = null
        ) {
            isPowerampPaused.set(false)
            if (trackDurationMs > 0L) {
                lastTrackDurationMs.set(trackDurationMs)
            }
            val holdMs = PlaybackBridgeLeasePolicy.computeLeaseDurationMs(
                if (trackDurationMs > 0L) trackDurationMs else lastTrackDurationMs.get()
            )
            extendLease(holdMs)

            val instance = activeServiceInstance
            if (instance != null && serviceRunning.get()) {
                instance.rescheduleAutoStop()
                return
            }

            val appCtx = context.applicationContext
            val intent = Intent(appCtx, PlaybackBridgeService::class.java).apply {
                putExtra(EXTRA_TRACK_TITLE, trackTitle.take(40))
                putExtra(EXTRA_DURATION_MS, trackDurationMs)
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (th: Throwable) {
                if (blockedLogged.compareAndSet(false, true)) {
                    val unrestricted = isBatteryOptimizationIgnored(appCtx)
                    traceStore?.append(
                        "FGS_BLOCKED ${th.javaClass.simpleName} (batteryUnrestricted=$unrestricted): ${th.message ?: "denied"}"
                    )
                }
            }
        }

        fun onTransferStarted(
            context: Context,
            trackTitle: String,
            trackDurationMs: Long,
            traceStore: PlaybackTraceStore? = null
        ) {
            activeTransfers.incrementAndGet()
            acquireTrackLease(context, trackTitle, trackDurationMs, traceStore)
        }

        fun onTransferFinished() {
            val remaining = activeTransfers.decrementAndGet()
            if (remaining < 0) {
                activeTransfers.set(0)
            }
            activeServiceInstance?.rescheduleAutoStop()
        }

        private fun extendLease(holdMs: Long) {
            val candidate = System.currentTimeMillis() + holdMs
            while (true) {
                val cur = leaseUntilMs.get()
                if (candidate <= cur) return
                if (leaseUntilMs.compareAndSet(cur, candidate)) return
            }
        }
    }
}
