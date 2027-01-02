package dev.openstream.app.screen

import android.annotation.TargetApi
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Surface
import dev.openstream.app.MainActivity
import dev.openstream.app.R

/**
 * Guarantees screen-share teardown signals all capture workers first, then waits with one
 * shared short deadline before stopping MediaProjection, at most once across all exit paths.
 */
internal class ScreenCaptureTeardown(
    private val clockNs: () -> Long = System::nanoTime,
) {
    private var finished = false

    fun runOnce(
        totalDeadlineMs: Long = DEFAULT_TEARDOWN_DEADLINE_MS,
        releaseDisplay: () -> Unit,
        signalSurface: () -> Unit,
        signalAudio: () -> Unit,
        awaitSurface: (remainingMs: Long) -> Unit,
        finishAudio: (remainingMs: Long) -> Unit,
        stopProjection: () -> Unit,
        stopForegroundService: () -> Unit,
        notifyStopped: () -> Unit,
    ): Boolean {
        if (finished) return false
        finished = true
        val deadlineNs = clockNs() + totalDeadlineMs.coerceAtLeast(1L) * 1_000_000L
        fun remainingMs(): Long = ((deadlineNs - clockNs()) / 1_000_000L).coerceAtLeast(0L)

        // Phase 1: signal/interrupt every producer concurrently without waiting.
        runCatching { releaseDisplay() }
        runCatching { signalSurface() }
        runCatching { signalAudio() }

        // Phase 2: wait against one shared short deadline so the main thread cannot freeze.
        runCatching { awaitSurface(remainingMs()) }
        runCatching { finishAudio(remainingMs()) }

        // Phase 3: end the projection and foreground service after capture has stopped.
        runCatching { stopProjection() }
        runCatching { stopForegroundService() }
        notifyStopped()
        return true
    }

    companion object {
        const val DEFAULT_TEARDOWN_DEADLINE_MS = 250L
    }
}

/** Keeps consented capture alive while another app is visible. Tokens are never persisted. */
class ScreenCaptureService : Service() {
    inner class LocalBinder : Binder() {
        fun capture(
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
            check(projection == null) { "Screen capture is already active" }
            require(width > 0 && height > 0 && densityDpi > 0)
            teardown = ScreenCaptureTeardown()
            stopped = onStopped
            signalAudioStopHook = onSignalAudioStop
            finishAudioStopHook = onFinishAudioStop
            contentVisibilityListener = onContentVisibilityChanged
            outputWidth = width
            outputHeight = height
            currentDensityDpi = densityDpi
            contentVisible = true
            currentFit = ScreenCaptureGeometry.fit(width, height, width, height)
            val initialNotificationText = notificationText ?: defaultNotificationText(microphone)
            try {
                promote(microphone, initialNotificationText)
                val manager = getSystemService(MediaProjectionManager::class.java)
                val capture = checkNotNull(manager.getMediaProjection(resultCode, data))
                projection = capture
                capture.registerCallback(createProjectionCallback(), Handler(Looper.getMainLooper()))

                val virtualDisplaySurface = runCatching {
                    ScreenCaptureSurface(width, height).also { bridge ->
                        captureSurface = bridge
                    }.start(surface)
                }.getOrElse { err ->
                    Log.w("OpenStreamScreen", "ScreenCaptureSurface unavailable; binding encoder surface directly", err)
                    captureSurface?.release()
                    captureSurface = null
                    surface
                }

                val initialWidth = currentFit?.virtualWidth ?: width
                val initialHeight = currentFit?.virtualHeight ?: height
                display = checkNotNull(capture.createVirtualDisplay(
                    "OpenStream screen", initialWidth, initialHeight, densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, virtualDisplaySurface, null, null,
                )) { "Could not create virtual display" }

                onProjectionReady?.invoke(capture)
            } catch (error: Exception) {
                Log.e("OpenStreamScreen", "Screen capture start failed", error)
                finishCapture("Screen sharing failed: ${error.message}")
            }
        }

        fun updateNotification(text: String, includeMicrophone: Boolean) {
            if (projection == null) return
            runCatching {
                promote(includeMicrophone, text)
            }.onFailure { error ->
                Log.w("OpenStreamScreen", "Could not update screen capture notification", error)
            }
        }

        fun stop() { finishCapture(null) }
    }

    private var teardown = ScreenCaptureTeardown()
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var captureSurface: ScreenCaptureSurface? = null
    private var stopped: ((String) -> Unit)? = null
    private var signalAudioStopHook: (() -> Unit)? = null
    private var finishAudioStopHook: ((Long) -> Unit)? = null
    private var contentVisibilityListener: ((Boolean) -> Unit)? = null
    private var outputWidth: Int = 0
    private var outputHeight: Int = 0
    private var currentDensityDpi: Int = 0
    private var currentFit: ScreenCaptureFit? = null
    private var contentVisible: Boolean = true

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            finishCapture("Screen sharing stopped")
        } else {
            val microphone = intent?.getBooleanExtra(EXTRA_MICROPHONE, false) == true
            val text = intent?.getStringExtra(EXTRA_NOTIFICATION_TEXT) ?: defaultNotificationText(microphone)
            try {
                promote(microphone, text)
            } catch (error: Exception) {
                Log.e("OpenStreamScreen", "Screen capture foreground promotion failed", error)
                finishCapture("Screen sharing failed: ${error.message}")
            }
        }
        return START_NOT_STICKY
    }

    private fun createProjectionCallback(): MediaProjection.Callback =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            createProjectionCallbackApi34()
        } else {
            object : MediaProjection.Callback() {
                override fun onStop() { finishCapture("Screen sharing permission ended") }
            }
        }

    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun createProjectionCallbackApi34(): MediaProjection.Callback =
        object : MediaProjection.Callback() {
            override fun onStop() { finishCapture("Screen sharing permission ended") }

            override fun onCapturedContentResize(width: Int, height: Int) {
                handleContentResize(width, height)
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                handleContentVisibilityChanged(isVisible)
            }
        }

    private fun handleContentResize(contentWidth: Int, contentHeight: Int) {
        val activeDisplay = display ?: return
        val outW = outputWidth
        val outH = outputHeight
        if (outW < 2 || outH < 2 || currentDensityDpi <= 0) return
        val fit = ScreenCaptureGeometry.fit(contentWidth, contentHeight, outW, outH) ?: return
        if (fit == currentFit) return
        currentFit = fit
        captureSurface?.resizeInput(fit)
        runCatching {
            activeDisplay.resize(fit.virtualWidth, fit.virtualHeight, currentDensityDpi)
        }.onFailure { err ->
            Log.w("OpenStreamScreen", "VirtualDisplay resize failed (${fit.virtualWidth}x${fit.virtualHeight})", err)
        }
    }

    private fun handleContentVisibilityChanged(isVisible: Boolean) {
        if (contentVisible == isVisible) return
        contentVisible = isVisible
        captureSurface?.setContentVisible(isVisible)
        contentVisibilityListener?.invoke(isVisible)
    }

    private fun defaultNotificationText(microphone: Boolean): String =
        if (microphone) "Screen and microphone are live" else "Screen is live, audio is off"

    private fun promote(microphone: Boolean, text: String = defaultNotificationText(microphone)) {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW),
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_openstream)
            .setContentTitle("OpenStream is sharing your screen")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop sharing", stop).build())
            .build()
        val baseType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        val types = ScreenCaptureSdk.foregroundServiceTypes(includeMicrophone = microphone)
        try {
            startForeground(101, notification, types)
        } catch (error: SecurityException) {
            // Android 14+ may reject microphone FGS promotion while switching to a single captured app;
            // keep mediaProjection alive rather than crashing the service.
            if (types != baseType) {
                Log.w("OpenStreamScreen", "Microphone foreground type rejected; falling back to mediaProjection only", error)
                startForeground(101, notification, baseType)
            } else {
                throw error
            }
        }
    }

    private fun finishCapture(reason: String?) {
        val callback = stopped
        stopped = null
        val signalAudioHook = signalAudioStopHook
        signalAudioStopHook = null
        val finishAudioHook = finishAudioStopHook
        finishAudioStopHook = null
        contentVisibilityListener = null
        val surface = captureSurface
        captureSurface = null
        teardown.runOnce(
            releaseDisplay = {
                display?.release()
                display = null
            },
            signalSurface = {
                surface?.beginRelease()
            },
            signalAudio = {
                signalAudioHook?.invoke()
            },
            awaitSurface = { remainingMs ->
                surface?.awaitRelease(remainingMs)
            },
            finishAudio = { remainingMs ->
                finishAudioHook?.invoke(remainingMs)
            },
            stopProjection = {
                val capture = projection
                projection = null
                capture?.stop()
            },
            stopForegroundService = {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            },
            notifyStopped = {
                if (reason != null) callback?.invoke(reason)
            },
        )
    }

    override fun onDestroy() {
        finishCapture("Screen sharing service ended")
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "openstream_screen"
        private const val ACTION_STOP = "dev.openstream.app.STOP_SCREEN_CAPTURE"
        const val EXTRA_MICROPHONE = "microphone"
        const val EXTRA_NOTIFICATION_TEXT = "notification_text"
    }
}
