package dev.openstream.app.camera

import android.Manifest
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
import android.util.Log
import dev.openstream.app.MainActivity
import dev.openstream.app.R

/**
 * Lets the camera and microphone keep streaming to OBS while the app is hidden or
 * the phone is locked. Android only allows it to start while the app is visible, so
 * it starts when a stream goes live. The session itself stays in [MainActivity].
 */
class CameraLiveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val stop = onStopRequested
            if (stop != null) stop() else stop(this)
            return START_NOT_STICKY
        }
        // Android requires startForeground after every start, even if it is no longer needed.
        val promoted = runCatching { enterForeground(intent?.getStringExtra(EXTRA_TARGET).orEmpty()) }
            .onFailure { Log.w(TAG, "Streaming will stop when the app is hidden", it) }.isSuccess
        isRunning = promoted && wanted
        if (!isRunning) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    private fun enterForeground(target: String) {
        val notification = notification(target)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            startForeground(NOTIFICATION_ID, notification)
            return
        }
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(NOTIFICATION_ID, notification, types)
    }

    private fun notification(target: String): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.camera_live_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, CameraLiveService::class.java).setAction(ACTION_STOP), flags)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_openstream)
            .setContentTitle(getString(R.string.camera_live_title))
            .setContentText(getString(R.string.camera_live_text, target.ifBlank { "OBS" }))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.camera_live_stop), stop).build())
            .build()
    }

    companion object {
        private const val TAG = "OpenStreamCameraLive"
        private const val CHANNEL_ID = "openstream_camera_live"
        private const val NOTIFICATION_ID = 4103
        private const val ACTION_STOP = "dev.openstream.app.CAMERA_LIVE_STOP"
        private const val EXTRA_TARGET = "target"

        /** Cleared by [stop], so a start still on its way ends itself safely. */
        @Volatile private var wanted = false

        @Volatile var isRunning = false
            private set

        /** The notification's Stop button. */
        @Volatile var onStopRequested: (() -> Unit)? = null

        /** Call only while the app is visible. */
        fun start(context: Context, target: String?) {
            wanted = true
            runCatching {
                context.applicationContext.startForegroundService(
                    Intent(context.applicationContext, CameraLiveService::class.java).putExtra(EXTRA_TARGET, target),
                )
            }.onFailure { Log.w(TAG, "Streaming will stop when the app is hidden", it) }
        }

        fun stop(context: Context) {
            wanted = false
            if (!isRunning) return
            isRunning = false
            context.applicationContext.stopService(Intent(context.applicationContext, CameraLiveService::class.java))
        }
    }
}
