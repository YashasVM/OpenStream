package dev.openstream.app.screen

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.view.Surface

/** One consent result starts exactly one virtual display. Call stop before releasing the encoder. */
class ScreenCaptureController(context: Context) {
    private val context = context.applicationContext
    private var connection: ServiceConnection? = null
    private var binder: ScreenCaptureService.LocalBinder? = null

    fun consentIntent(): Intent {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        return ScreenCaptureSdk.createConsentIntent(manager)
    }

    fun start(
        resultCode: Int,
        data: Intent,
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
        microphone: Boolean,
        notificationText: String? = null,
        onProjectionReady: ((MediaProjection) -> Unit)? = null,
        onSignalAudioStop: (() -> Unit)? = null,
        onFinishAudioStop: ((Long) -> Unit)? = null,
        onContentVisibilityChanged: ((Boolean) -> Unit)? = null,
        onStopped: (String) -> Unit,
    ) {
        require(resultCode == Activity.RESULT_OK) { "Screen sharing consent is required" }
        check(connection == null) { "Screen sharing is already starting or active" }
        val intent = Intent(context, ScreenCaptureService::class.java)
            .putExtra(ScreenCaptureService.EXTRA_MICROPHONE, microphone)
            .apply {
                if (notificationText != null) {
                    putExtra(ScreenCaptureService.EXTRA_NOTIFICATION_TEXT, notificationText)
                }
            }
        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (connection !== this) return
                val local = service as ScreenCaptureService.LocalBinder
                binder = local
                local.capture(
                    resultCode = resultCode,
                    data = data,
                    surface = surface,
                    width = width,
                    height = height,
                    densityDpi = densityDpi,
                    microphone = microphone,
                    notificationText = notificationText,
                    onProjectionReady = onProjectionReady,
                    onSignalAudioStop = onSignalAudioStop,
                    onFinishAudioStop = onFinishAudioStop,
                    onContentVisibilityChanged = onContentVisibilityChanged,
                ) { reason ->
                    stop()
                    onStopped(reason)
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (connection !== this) return
                stop()
                onStopped("Screen sharing service disconnected")
            }

            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        }
        connection = serviceConnection
        try {
            context.startForegroundService(intent)
            check(context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)) {
                "Cannot bind screen sharing service"
            }
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    fun updateNotification(text: String, includeMicrophone: Boolean) {
        binder?.updateNotification(text, includeMicrophone)
    }

    fun stop() {
        val activeConnection = connection
        connection = null
        binder?.stop()
        binder = null
        if (activeConnection != null) runCatching { context.unbindService(activeConnection) }
        context.stopService(Intent(context, ScreenCaptureService::class.java))
    }
}
