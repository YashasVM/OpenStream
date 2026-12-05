package dev.openstream.studio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaCodecInfo
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import dev.openstream.studio.encoder.CodecPreference
import dev.openstream.studio.encoder.EncodedAccessUnit
import dev.openstream.studio.encoder.MediaCodecAudioEncoder
import dev.openstream.studio.encoder.MediaCodecVideoEncoder
import dev.openstream.studio.irl.ExecutorSessionScheduler
import dev.openstream.studio.irl.IrlMediaPipeline
import dev.openstream.studio.irl.IrlSession
import dev.openstream.studio.irl.LiveAudioParams
import dev.openstream.studio.irl.LiveSettings
import dev.openstream.studio.irl.LiveStatus
import dev.openstream.studio.irl.LiveTransports
import dev.openstream.studio.irl.LiveVideoParams
import dev.openstream.studio.irl.MediaClockSample
import dev.openstream.studio.irl.NetworkMonitor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class StudioService : Service(), AudioPipelineHook {
    inner class LocalBinder : Binder() { val studio get() = this@StudioService }

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val audioControls = AtomicReference(AudioControls())
    private lateinit var canvas: StudioCanvas
    private lateinit var session: IrlSession
    private lateinit var network: NetworkMonitor
    private lateinit var power: PowerManager
    private val thermal = PowerManager.OnThermalStatusChangedListener { canvas.thermal(it) }
    private var run = 0L
    private var status: LiveStatus = LiveStatus.Idle
    private var warning = ""
    private var listener: ((LiveStatus, String) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        canvas = StudioCanvas(this) { message ->
            mainExecutor.execute {
                warning = message
                listener?.invoke(status, warning)
            }
        }
        session = IrlSession(LiveTransports::forSettings, Pipeline(), ExecutorSessionScheduler(executor),
            SystemClock::elapsedRealtime,
            { MediaClockSample(System.nanoTime() / 1000, SystemClock.elapsedRealtimeNanos() / 1000) },
            { hud ->
                mainExecutor.execute {
                    status = hud.status
                    listener?.invoke(status, warning)
                }
            },
            { ended ->
                mainExecutor.execute {
                    if (run == ended) {
                        run = 0
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            })
        network = NetworkMonitor(this, session::onNetworkChanged).also { it.start() }
        power = getSystemService(PowerManager::class.java)
        power.addThermalStatusListener(mainExecutor, thermal)
        thermal.onThermalStatusChanged(power.currentThermalStatus)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Studio streaming", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) stopStream()
        return START_NOT_STICKY
    }

    fun observe(callback: ((LiveStatus, String) -> Unit)?) {
        listener = callback
        callback?.invoke(status, warning)
    }

    fun startStream(settings: LiveSettings) {
        if (run != 0L) return
        check(checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) { "Allow camera access first." }
        settings.publishUrl()
        val microphone = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
            (if (microphone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        startService(Intent(this, StudioService::class.java))
        try {
            startForeground(NOTIFICATION, notification(), serviceType)
            run = session.start(settings)
        } catch (error: Exception) {
            stopSelf()
            throw error
        }
    }

    fun stopStream() {
        if (run != 0L) session.stop() else stopSelf()
    }

    fun preview(surface: Surface?, rotation: Int) = canvas.preview(surface, rotation)
    fun mirror(enabled: Boolean) = canvas.mirror(enabled)
    fun select(scene: Scene, effect: Effect, stinger: Stinger?) = canvas.select(scene, effect, stinger)
    fun sources(): List<Source> = canvas.editable
    fun edit(id: SourceId, rect: SourceRect) = canvas.edit(id, rect)
    fun swapPip() = canvas.swapPip()
    fun setChatOverlay(renderer: ChatOverlayRenderer?) = canvas.chat(renderer)

    override fun setMuted(muted: Boolean) { audioControls.updateAndGet { it.copy(muted = muted) } }
    override fun setGain(gain: Float) {
        require(gain.isFinite() && gain in 0f..4f)
        audioControls.updateAndGet { it.copy(gain = gain) }
    }
    override fun controls(): AudioControls = audioControls.get()

    override fun onDestroy() {
        listener = null
        power.removeThermalStatusListener(thermal)
        network.stop()
        session.stop()
        executor.execute { canvas.close() }
        executor.shutdown()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val pendingFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, StudioActivity::class.java), pendingFlags)
        val stop = PendingIntent.getService(this, 1, Intent(this, StudioService::class.java).setAction(STOP), pendingFlags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("OpenStream Studio")
            .setContentText("Live publishing session")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop stream", stop).build())
            .build()
    }

    private inner class Pipeline : IrlMediaPipeline {
        private var videoEncoder: MediaCodecVideoEncoder? = null
        private var audioEncoder: MediaCodecAudioEncoder? = null

        override fun start(
            video: LiveVideoParams, audio: LiveAudioParams,
            onVideo: (EncodedAccessUnit) -> Unit, onAudio: (EncodedAccessUnit) -> Unit,
        ): LiveAudioParams? {
            val encoder = MediaCodecVideoEncoder(
                preference = CodecPreference.ForceAvc, width = video.width, height = video.height,
                fps = video.fps, bitrate = video.bitrate, keyframeIntervalSeconds = video.keyframeIntervalSeconds,
                avcProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileMain, onEncodedAccessUnit = onVideo,
            )
            videoEncoder = encoder
            encoder.start()
            canvas.encoder(encoder.inputSurface())
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
            for (channels in listOf(audio.channelCount, 1).distinct()) {
                val params = audio.copy(channelCount = channels)
                val mic = MediaCodecAudioEncoder(this@StudioService, params.sampleRate, channels, params.bitrate, onAudio)
                mic.processPcm = { data, size -> controls().applyToPcm16(data, size) }
                if (runCatching { mic.start() }.isSuccess) {
                    audioEncoder = mic
                    return params
                }
                runCatching { mic.stop() }
            }
            return null
        }

        override fun stop() {
            try { canvas.encoder(null) } finally {
                try { videoEncoder?.stop() } finally {
                    videoEncoder = null
                    val mic = audioEncoder
                    audioEncoder = null
                    mic?.stop()
                }
            }
        }
        override fun setVideoBitrate(bitrate: Int) { videoEncoder?.setBitrate(bitrate) }
        override fun requestKeyframe() { videoEncoder?.requestKeyframe() }
        override fun setMuted(muted: Boolean) = this@StudioService.setMuted(muted)
    }

    companion object {
        private const val CHANNEL = "studio_live"
        private const val NOTIFICATION = 7116
        private const val STOP = "dev.openstream.studio.STOP"
    }
}
