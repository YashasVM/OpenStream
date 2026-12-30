package dev.openstream.app.audio

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.util.Log
import dev.openstream.app.MainActivity
import dev.openstream.app.ObsPort
import dev.openstream.app.R
import dev.openstream.app.ReservationState
import dev.openstream.app.SettingsActivity
import dev.openstream.app.control.CameraControlServer
import dev.openstream.app.discovery.PhoneDiscoveryAdvertiser
import dev.openstream.app.encoder.MediaCodecAudioEncoder
import dev.openstream.app.stream.SrtStreamClient
import dev.openstream.app.stream.StreamConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Foreground service that owns OpenStream's background Mic-Only lifecycle,
 * displays the persistent notification with a one-tap Disconnect action, and
 * retains the active audio + SRT + control session across Activity teardown
 * (e.g., Android's "Don't keep activities" Developer Option).
 */
class MicOnlyService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                handleDisconnectAction()
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                isRunning = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                clearRetainedSession(teardown = false)
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                isRunning = false
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val targetName = intent?.getStringExtra(EXTRA_TARGET_NAME).orEmpty()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val message = "Microphone permission is required for background Mic-Only mode"
            Log.w(TAG, message)
            signalPromotionResult(false, message)
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel(this)
        val notification = buildNotification(this, targetName)
        val promoted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (error: Throwable) {
            val reason = describeFgsFailure(error)
            Log.e(TAG, "Failed to promote MicOnlyService to foreground: $reason", error)
            signalPromotionResult(false, reason)
            false
        }

        if (!promoted) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        lastTargetName = targetName
        signalPromotionResult(true, null)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        signalPromotionResult(false, "Mic-Only service stopped before promotion completed")
        // If Android kills the service while a retained session is still attached,
        // stop capture and transport so the microphone and sockets are never leaked.
        clearRetainedSession(teardown = true)
        super.onDestroy()
    }

    private fun handleDisconnectAction() {
        getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(SettingsActivity.KEY_MIC_ONLY_MODE, false)
            .apply()
        val uiHandler = onDisconnectRequested
        if (uiHandler != null) {
            uiHandler.invoke()
            return
        }
        // The app is gone, so remember that the person ended the stream.
        getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(ObsPort.KEY, false)
            .apply()
        clearRetainedSession(teardown = true)
    }

    data class StartResult(
        val started: Boolean,
        val error: String? = null,
    )

    /**
     * Application-lifetime holder for an active Mic-Only session so audio
     * streaming, SRT listener/reconnect, discovery, and OBS control survive
     * Activity destruction (such as Developer Options -> "Don't keep activities").
     * Never holds an Activity or View reference.
     */
    internal class RetainedSession(
        val streamConfig: StreamConfig,
        val currentPort: Int,
        val streamClient: SrtStreamClient,
        val audioEncoder: MediaCodecAudioEncoder,
        val phoneAdvertiser: PhoneDiscoveryAdvertiser,
        val controlServer: CameraControlServer,
        val reservationState: ReservationState,
        @Volatile var listenerThread: Thread?,
        @Volatile var listenerGeneration: Long,
        @Volatile var phoneServerRunning: Boolean,
        @Volatile var phoneConnected: Boolean,
        @Volatile var activeTargetName: String?,
        @Volatile var selectedObsHost: String?,
        @Volatile var activeStreamBitrate: Int,
        val teardownSession: () -> Unit,
    )

    companion object {
        private const val TAG = "OpenStreamMicOnlyService"
        private const val CHANNEL_ID = "openstream_mic_only"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_START = "dev.openstream.app.MIC_ONLY_START"
        const val ACTION_STOP = "dev.openstream.app.MIC_ONLY_STOP"
        const val ACTION_DISCONNECT = "dev.openstream.app.MIC_ONLY_DISCONNECT"
        const val EXTRA_TARGET_NAME = "target_name"

        private val promotionLock = Any()
        private var pendingPromotionLatch: CountDownLatch? = null
        private var lastPromotionSucceeded: Boolean = false
        private var lastPromotionError: String? = null

        @Volatile var isRunning: Boolean = false
            private set

        @Volatile var lastTargetName: String = ""
            private set

        @Volatile var onDisconnectRequested: (() -> Unit)? = null
        @Volatile var onPromotionFailed: ((String) -> Unit)? = null

        private val sessionLock = Any()
        @Volatile private var retainedSession: RetainedSession? = null

        fun hasRetainedSession(): Boolean = synchronized(sessionLock) { retainedSession != null }

        internal fun storeRetainedSession(session: RetainedSession) {
            synchronized(sessionLock) {
                retainedSession = session
            }
        }

        internal fun takeRetainedSession(): RetainedSession? = synchronized(sessionLock) {
            val existing = retainedSession
            retainedSession = null
            existing
        }

        internal fun peekRetainedSession(): RetainedSession? = synchronized(sessionLock) { retainedSession }

        fun clearRetainedSession(teardown: Boolean) {
            val session = synchronized(sessionLock) {
                val existing = retainedSession
                retainedSession = null
                existing
            } ?: return
            if (teardown) {
                session.phoneServerRunning = false
                session.phoneConnected = false
                session.listenerGeneration += 1L
                session.listenerThread?.interrupt()
                Thread({
                    runCatching { session.teardownSession() }
                }, "OpenStreamMicServiceTeardown").apply { isDaemon = true; start() }
            }
        }

        /**
         * Starts MicOnlyService while the Activity is visible and (when called off
         * the main thread) waits for foreground promotion confirmation before returning.
         * Never throws on Android 12+/14+/15 FGS restrictions.
         */
        fun startAndConfirm(
            context: Context,
            targetName: String? = null,
            timeoutMs: Long = 2_000L,
        ): StartResult {
            val appContext = context.applicationContext
            if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return StartResult(false, "Grant microphone permission for Mic-Only mode")
            }
            if (isRunning) {
                updateNotification(appContext, targetName)
                return StartResult(true, null)
            }

            val latch = CountDownLatch(1)
            synchronized(promotionLock) {
                pendingPromotionLatch = latch
                lastPromotionSucceeded = false
                lastPromotionError = null
            }

            val intent = Intent(appContext, MicOnlyService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TARGET_NAME, targetName.orEmpty())
            }
            try {
                appContext.startForegroundService(intent)
            } catch (error: Throwable) {
                val reason = describeFgsFailure(error)
                Log.e(TAG, "startForegroundService rejected: $reason", error)
                signalPromotionResult(false, reason)
                return StartResult(false, reason)
            }

            // On the main thread, onStartCommand runs on the next looper turn so we cannot
            // block here; return optimistically and rely on onPromotionFailed if promotion fails.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                return StartResult(true, null)
            }

            val completed = try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            return synchronized(promotionLock) {
                if (completed && lastPromotionSucceeded) {
                    StartResult(true, null)
                } else {
                    val err = lastPromotionError
                        ?: "Reopen OpenStream on phone to start background Mic-Only mode"
                    StartResult(false, err)
                }
            }
        }

        /**
         * Updates the existing foreground notification safely from any lifecycle state
         * (including onStop/background) without calling startForegroundService() again.
         */
        fun updateNotification(context: Context, targetName: String? = null) {
            if (!isRunning) return
            val appContext = context.applicationContext
            val target = targetName.orEmpty()
            lastTargetName = target
            runCatching {
                ensureChannel(appContext)
                val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
                manager.notify(NOTIFICATION_ID, buildNotification(appContext, target))
            }.onFailure { error ->
                Log.w(TAG, "Failed to update Mic-Only notification", error)
            }
        }

        fun stop(context: Context) {
            clearRetainedSession(teardown = false)
            if (!isRunning) return
            runCatching {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, MicOnlyService::class.java),
                )
            }
            isRunning = false
        }

        private fun signalPromotionResult(succeeded: Boolean, error: String?) {
            val callback = synchronized(promotionLock) {
                lastPromotionSucceeded = succeeded
                lastPromotionError = error
                pendingPromotionLatch?.countDown()
                pendingPromotionLatch = null
                if (!succeeded && error != null) onPromotionFailed else null
            }
            if (!succeeded && error != null) {
                callback?.invoke(error)
            }
        }

        private fun describeFgsFailure(error: Throwable): String {
            return when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    error is ForegroundServiceStartNotAllowedException ->
                    "Reopen OpenStream on phone to start background Mic-Only mode"
                error is SecurityException ->
                    "Android blocked background microphone access; reopen OpenStream and grant microphone permission"
                else -> error.message?.takeIf { it.isNotBlank() }
                    ?: "Could not start background microphone service"
            }
        }

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Mic-Only Background Stream",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows when OpenStream is using your microphone in the background"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        private fun buildNotification(context: Context, targetName: String): Notification {
            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val disconnectIntent = PendingIntent.getService(
                context,
                1,
                Intent(context, MicOnlyService::class.java).setAction(ACTION_DISCONNECT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val body = if (targetName.isNotBlank()) {
                "Connected to $targetName · tap Disconnect to stop"
            } else {
                "Microphone active for OBS · tap Disconnect to stop"
            }
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Mic is in use in the background")
                .setContentText(body)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(openIntent)
                .addAction(
                    Notification.Action.Builder(null, "Disconnect", disconnectIntent).build(),
                )
                .build()
        }
    }
}
