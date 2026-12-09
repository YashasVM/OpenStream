package dev.openstream.app.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.openstream.app.MainActivity
import dev.openstream.app.R

/**
 * Foreground service that keeps OpenStream's microphone stream alive when the app
 * is backgrounded in Mic-Only mode, displaying a persistent notification with a
 * one-tap Disconnect action.
 */
class MicOnlyService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                onDisconnectRequested?.invoke()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        val targetName = intent?.getStringExtra(EXTRA_TARGET_NAME).orEmpty()
        ensureChannel()
        val notification = buildNotification(targetName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isRunning = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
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

    private fun buildNotification(targetName: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MicOnlyService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val body = if (targetName.isNotBlank()) {
            "Connected to $targetName · tap Disconnect to stop"
        } else {
            "Microphone active for OBS · tap Disconnect to stop"
        }
        return Notification.Builder(this, CHANNEL_ID)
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

    companion object {
        private const val CHANNEL_ID = "openstream_mic_only"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_START = "dev.openstream.app.MIC_ONLY_START"
        const val ACTION_STOP = "dev.openstream.app.MIC_ONLY_STOP"
        const val ACTION_DISCONNECT = "dev.openstream.app.MIC_ONLY_DISCONNECT"
        const val EXTRA_TARGET_NAME = "target_name"

        @Volatile var isRunning: Boolean = false
            private set

        @Volatile var onDisconnectRequested: (() -> Unit)? = null

        fun startOrUpdate(context: Context, targetName: String? = null) {
            val intent = Intent(context, MicOnlyService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TARGET_NAME, targetName.orEmpty())
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            if (!isRunning) return
            runCatching { context.stopService(Intent(context, MicOnlyService::class.java)) }
            isRunning = false
        }
    }
}
