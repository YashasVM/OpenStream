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
import dev.openstream.studio.audio.AudioMixerSettingsStore
import dev.openstream.studio.audio.StudioAudioEncoder
import dev.openstream.studio.audio.StudioAudioProcessor
import dev.openstream.studio.chat.ChatBurnInRenderer
import dev.openstream.studio.chat.StudioLiveChat
import dev.openstream.studio.encoder.CodecPreference
import dev.openstream.studio.encoder.EncodedAccessUnit
import dev.openstream.studio.encoder.MediaCodecVideoEncoder
import dev.openstream.studio.irl.ExecutorSessionScheduler
import dev.openstream.studio.irl.IrlMediaPipeline
import dev.openstream.studio.irl.IrlSession
import dev.openstream.studio.irl.LiveAudioParams
import dev.openstream.studio.irl.LiveHud
import dev.openstream.studio.irl.LiveSettings
import dev.openstream.studio.irl.LiveTransports
import dev.openstream.studio.irl.LiveVideoParams
import dev.openstream.studio.irl.MediaClockSample
import dev.openstream.studio.irl.NetworkMonitor
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class StudioService : Service(), AudioPipelineHook {
    inner class LocalBinder : Binder() { val studio get() = this@StudioService }

    private val executor = Executors.newSingleThreadScheduledExecutor()
    val audioProcessor = StudioAudioProcessor()
    private lateinit var audioStore: AudioMixerSettingsStore
    val chatRenderer = ChatBurnInRenderer()
    lateinit var liveChat: StudioLiveChat
        private set
    private lateinit var canvas: StudioCanvas
    private lateinit var session: IrlSession
    private lateinit var network: NetworkMonitor
    private lateinit var power: PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val thermal = PowerManager.OnThermalStatusChangedListener {
        session.setThermalWarning(ThermalPolicy.at(it).warning)
        canvas.thermal(it)
    }
    private var run = 0L
    private var liveHud = LiveHud()
    private var warning = ""
    private var listener: ((LiveHud, String) -> Unit)? = null
    private var cachedChatVersion = Long.MIN_VALUE
    private var cachedChatSlot: BitmapOverlaySlot? = null

    override fun onCreate() {
        super.onCreate()
        audioStore = AudioMixerSettingsStore(this)
        runCatching { audioProcessor.settings = audioStore.load() }
        liveChat = StudioLiveChat(chatRenderer)
        canvas = StudioCanvas(this) { message ->
            mainExecutor.execute {
                warning = message
                listener?.invoke(liveHud, warning)
            }
        }
        canvas.chat {
            val snap = chatRenderer.snapshot()
            val bmp = snap.bitmap
            if (bmp == null) {
                cachedChatVersion = Long.MIN_VALUE
                cachedChatSlot = null
                return@chat null
            }
            if (snap.version == cachedChatVersion && cachedChatSlot?.bitmap === bmp) {
                return@chat cachedChatSlot
            }
            val widthNorm = 0.36f
            val heightNorm = (widthNorm * STUDIO_WIDTH * bmp.height / bmp.width / STUDIO_HEIGHT).coerceIn(0.12f, 0.72f)
            BitmapOverlaySlot(SourceRect(0.03f, (0.94f - heightNorm).coerceAtLeast(0.04f), widthNorm, heightNorm), bmp, snap.version).also {
                cachedChatVersion = snap.version
                cachedChatSlot = it
            }
        }
        val relayQueueDir = java.io.File(filesDir, "pc-relay-queue")
        session = IrlSession({ s -> LiveTransports.forSettings(s, relayQueueDir) }, Pipeline(), ExecutorSessionScheduler(executor),
            SystemClock::elapsedRealtime,
            { MediaClockSample(System.nanoTime() / 1000, SystemClock.elapsedRealtimeNanos() / 1000) },
            { hud ->
                mainExecutor.execute {
                    liveHud = hud
                    listener?.invoke(liveHud, warning)
                }
            },
            { ended ->
                mainExecutor.execute {
                    if (run == ended) {
                        run = 0
                        releaseWakeLock()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            },
            cameraMetrics = { canvas.drainCapturedFrames() to (canvas.activeCaptureSize()?.height ?: 0) })
        network = NetworkMonitor(this, session::onNetworkChanged).also { it.start() }
        power = getSystemService(PowerManager::class.java)
        runCatching {
            power.addThermalStatusListener(mainExecutor, thermal)
            thermal.onThermalStatusChanged(power.currentThermalStatus)
        }
        runCatching {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Studio streaming", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) stopStream()
        return START_NOT_STICKY
    }

    fun observe(callback: ((LiveHud, String) -> Unit)?) {
        listener = callback
        callback?.invoke(liveHud, warning)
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
            acquireWakeLock()
            startForeground(NOTIFICATION, notification(), serviceType)
            run = session.start(settings)
        } catch (error: Exception) {
            releaseWakeLock()
            stopSelf()
            throw error
        }
    }

    fun stopStream() {
        if (run != 0L) session.stop() else stopSelf()
    }

    fun clearCache(onResult: (Boolean) -> Unit) {
        session.clearCache { ok -> mainExecutor.execute { onResult(ok) } }
    }

    fun preview(surface: Surface?, rotation: Int) = canvas.preview(surface, rotation)
    fun rotate(rotation: Int) = canvas.rotate(rotation)
    fun mirror(enabled: Boolean) = canvas.mirror(enabled)
    fun setPreviewMuted(muted: Boolean) = canvas.setPreviewMuted(muted)
    private val stingerAudioCache = HashMap<Int, ShortArray>()

    fun select(scene: Scene, effect: Effect, stinger: Stinger?) {
        canvas.select(scene, effect, stinger)
        val audioRes = stinger?.audioResId ?: 0
        if (audioRes != 0) {
            executor.execute {
                val pcm = synchronized(stingerAudioCache) {
                    stingerAudioCache.getOrPut(audioRes) {
                        val bytes = resources.openRawResource(audioRes).use { it.readBytes() }
                        val count = bytes.size / 2
                        ShortArray(count) { i ->
                            ((bytes[i * 2 + 1].toInt() shl 8) or (bytes[i * 2].toInt() and 0xFF)).toShort()
                        }
                    }
                }
                audioProcessor.playOverlayPcm(pcm)
            }
        }
    }
    fun sources(): List<Source> = canvas.editable
    fun edit(id: SourceId, rect: SourceRect) = canvas.edit(id, rect)
    fun swapPip() = canvas.swapPip()
    fun backLenses(): List<StudioLensOption> = canvas.backLenses
    fun supportsNative1080p60(): Boolean = canvas.supportsNative1080p60
    fun zoomRange(): ClosedFloatingPointRange<Float> = canvas.zoomRange
    fun currentZoom(): Float = canvas.currentZoom
    fun selectLens(option: StudioLensOption, onApplied: ((Float) -> Unit)? = null) =
        canvas.selectLens(option) { z -> mainExecutor.execute { onApplied?.invoke(z) } }
    fun setZoom(ratio: Float, onApplied: ((Float) -> Unit)? = null) =
        canvas.setZoom(ratio) { z -> mainExecutor.execute { onApplied?.invoke(z) } }
    fun setTorch(enabled: Boolean, onApplied: ((Boolean) -> Unit)? = null) =
        canvas.setTorch(enabled) { applied -> mainExecutor.execute { onApplied?.invoke(applied) } }
    fun setChatOverlay(renderer: ChatOverlayRenderer?) = canvas.chat(renderer)

    override fun setMuted(muted: Boolean) {
        val next = audioProcessor.settings.copy(muted = muted)
        audioProcessor.settings = next
        audioStore.save(next)
    }

    override fun setGain(gain: Float) {
        require(gain.isFinite() && gain in 0f..4f)
        val next = audioProcessor.settings.copy(gainPercent = (gain * 100f).roundToInt().coerceIn(0, 200))
        audioProcessor.settings = next
        audioStore.save(next)
    }

    override fun controls(): AudioControls {
        val current = audioProcessor.settings
        return AudioControls(muted = current.muted, gain = current.gainPercent / 100f)
    }

    override fun onDestroy() {
        listener = null
        releaseWakeLock()
        power.removeThermalStatusListener(thermal)
        network.stop()
        session.stop()
        runCatching { liveChat.close() }
        runCatching { chatRenderer.close() }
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
        private var audioEncoder: StudioAudioEncoder? = null

        override fun start(
            video: LiveVideoParams, audio: LiveAudioParams,
            onVideo: (EncodedAccessUnit) -> Unit, onAudio: (EncodedAccessUnit) -> Unit,
        ): LiveAudioParams? {
            val encoder = MediaCodecVideoEncoder(
                preference = CodecPreference.ForceAvc, width = video.width, height = video.height,
                fps = video.fps, bitrate = video.bitrate, keyframeIntervalSeconds = video.keyframeIntervalSeconds,
                avcProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                highQualityMode = video.highQualityMode,
                preferVbr = video.preferVbr,
                onEncodedAccessUnit = onVideo,
            )
            videoEncoder = encoder
            encoder.start(repeatPreviousFrameAfterUs = 100_000L)
            canvas.encoder(encoder.inputSurface(), video.fps, video.height)
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
            val params = audio.copy(sampleRate = audioProcessor.sampleRate, channelCount = audioProcessor.channels)
            val mic = StudioAudioEncoder(
                context = this@StudioService,
                processor = audioProcessor,
                bitrate = params.bitrate,
                onError = { onAudio(EncodedAccessUnit(ByteArray(0), 0L, 0, encoderFailure = true)) },
                onAccessUnit = { buffer, ptsUs, flags ->
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    onAudio(EncodedAccessUnit(bytes, ptsUs, flags))
                },
            )
            if (runCatching { mic.start() }.isSuccess) {
                audioEncoder = mic
                return params
            }
            runCatching { mic.close() }
            return null
        }

        override fun stop() {
            try { canvas.encoder(null) } finally {
                try { videoEncoder?.stop() } finally {
                    videoEncoder = null
                    val mic = audioEncoder
                    audioEncoder = null
                    mic?.close()
                }
            }
        }
        override fun setVideoBitrate(bitrate: Int): Boolean = videoEncoder?.setBitrate(bitrate) == true
        override fun requestKeyframe() { videoEncoder?.requestKeyframe() }
        override fun setMuted(muted: Boolean) = this@StudioService.setMuted(muted)
    }

    private fun acquireWakeLock() {
        runCatching {
            val lock = wakeLock ?: power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenStreamStudio::LiveStream").apply {
                setReferenceCounted(false)
                wakeLock = this
            }
            if (!lock.isHeld) lock.acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    companion object {
        private const val CHANNEL = "studio_live"
        private const val NOTIFICATION = 7116
        private const val STOP = "dev.openstream.studio.STOP"
    }
}
