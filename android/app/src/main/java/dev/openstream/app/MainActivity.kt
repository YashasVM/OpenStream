package dev.openstream.app

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.text.TextUtils
import android.text.format.DateUtils
import dev.openstream.app.audio.microphones
import dev.openstream.app.camera.OrientationLock
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import dev.openstream.app.camera.FrameTransform
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import android.media.MediaCodec
import dev.openstream.app.audio.MicOnlyService
import dev.openstream.app.camera.Camera2Controller
import dev.openstream.app.camera.CameraLens
import dev.openstream.app.camera.CameraLiveService
import dev.openstream.app.camera.PreviewSink
import dev.openstream.app.control.CameraControlServer
import dev.openstream.app.control.Tally
import dev.openstream.app.control.MicOnlySwitchResult
import dev.openstream.app.deck.CameraParams
import dev.openstream.app.deck.ControlDeck
import dev.openstream.app.deck.DeckActions
import dev.openstream.app.deck.DeckComputer
import dev.openstream.app.deck.DeckMain
import dev.openstream.app.deck.DeckPage
import dev.openstream.app.deck.DeckSheet
import dev.openstream.app.deck.DeckState
import dev.openstream.app.deck.DeckStyle
import dev.openstream.app.deck.dress
import dev.openstream.app.deck.DeckTool
import dev.openstream.app.deck.DialScales
import dev.openstream.app.deck.Haptics
import dev.openstream.app.deck.WaveView
import dev.openstream.app.deck.deckPage
import dev.openstream.app.deck.springPress
import dev.openstream.app.discovery.DiscoveredObsDevice
import dev.openstream.app.discovery.ObsDiscoveryClient
import dev.openstream.app.discovery.PhoneDiscoveryAdvertiser
import dev.openstream.app.encoder.DynamicScaleSurface
import dev.openstream.app.encoder.portraitAwareResolutionCandidates
import dev.openstream.app.encoder.resolvePortraitOutput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import dev.openstream.app.encoder.MediaCodecAudioEncoder
import dev.openstream.app.encoder.MediaCodecVideoEncoder
import dev.openstream.app.encoder.advertisedMimeType
import dev.openstream.app.irl.IrlStreamService
import dev.openstream.app.screen.ScreenCaptureController
import dev.openstream.app.stream.AdaptiveBitrateController
import dev.openstream.app.stream.SafetyStatus
import dev.openstream.app.stream.ThermalSafety
import dev.openstream.app.stream.ThermalTier
import dev.openstream.app.stream.ConnectionTarget
import dev.openstream.app.stream.StreamConfig
import dev.openstream.app.stream.SrtStreamClient
import dev.openstream.app.stream.VideoQuality
import dev.openstream.app.update.UpdateCheck
import dev.openstream.app.stream.ReceiverCapabilities
import dev.openstream.app.network.MultiPathNetworkMonitor
import dev.openstream.app.network.LocalNetworks
import dev.openstream.app.network.UsbStreamRoute
import dev.openstream.app.network.HighQualityCapabilities
import org.json.JSONObject

class MainActivity : Activity() {

    // ── Views ──
    private lateinit var cameraPreview: TextureView
    @Volatile private var previewSurface: Surface? = null
    private var previewFrontFacing = false
    private var deviceDegrees = 0
    /** The two landscape directions differ by half a turn, which only a display listener reports. */
    private val turnListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) = followDisplay()
    }
    private lateinit var framingGrid: FramingGridView
    private lateinit var previewContainer: FrameLayout
    private lateinit var previewPaused: View
    private lateinit var micOnlyOverlay: View
    private lateinit var micOnlySubtitle: TextView
    private lateinit var gestureLayer: View
    private lateinit var scrimTop: View
    @Volatile private var previewBufferSize: Size? = null
    @Volatile private var previewTexture: SurfaceTexture? = null
    private var previewSensorOrientation = 90
    private var stableSafeLeft = 0
    private var stableSafeTop = 0
    private var stableSafeRight = 0
    private var stableSafeBottom = 0
    private lateinit var statusCapsule: View
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var liveTime: TextView
    private lateinit var liveTarget: TextView
    private lateinit var statusDetail: TextView
    private lateinit var qualityChip: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var hudToast: TextView
    private lateinit var btnTopSettings: ImageButton
    private lateinit var btnHideHud: ImageButton
    private lateinit var micOnlyLevel: TextView
    private lateinit var micOnlyWave: WaveView
    private lateinit var deck: ControlDeck
    private lateinit var tallyBorder: View
    private var tallyEnabled = true
    private lateinit var screenOffOverlay: View
    private lateinit var identifyOverlay: TextView
    private lateinit var topControls: View
    private var lastDotScale = 1f
    private var lastBackLens: CameraLens = CameraLens.Back
    @Volatile private var micOnlyMode = false
    private var hudToastHideRunnable: Runnable? = null
    private val autoHideHudRunnable = Runnable {
        val enabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(SettingsActivity.KEY_AUTO_HIDE_HUD, true)
        if (enabled && isLiveSessionActive() && controlsVisible && deck.page == DeckPage.Live && !deck.busy) {
            hidePreviewControls()
        }
    }

    // ── Core components ──
    private lateinit var camera: Camera2Controller
    private lateinit var encoder: MediaCodecVideoEncoder
    // ── Control deck ──
    private var sheet = DeckSheet.None
    private var selectedComputerId: String? = null
    /** [selectedComputerId] was chosen by the person, not by default. */
    private var computerPicked = false
    /** What the dial shows. Null stands for looking for a computer. */
    private var shownComputers: List<DiscoveredObsDevice?> = emptyList()
    private var cameraParams: CameraParams? = null
    private val cameraWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var micMuted = false
    /** Starts the clock in the top bar. Zero while nothing is live. */
    private var liveSinceMs = 0L
    /** The session has shown a picture or sound, so losing it means "reconnecting", not "ready". */
    @Volatile private var wentLive = false
    private var lostName = ""
    private var renegotiatingUntilMs = 0L
    private var shareWhenLive = false
    private var statusTone = R.color.os_accent_dim
    private var previewSaturation = 1f
    private var saturationAnimator: ValueAnimator? = null
    private val deckQueued = java.util.concurrent.atomic.AtomicBoolean()
    private val renderDeckNow = Runnable {
        deckQueued.set(false)
        renderDeck()
    }

    /** Level meter, clock and any change made from OBS. Drawing is skipped when nothing moved. */
    private val deckTicker = object : Runnable {
        private var beat = 0
        override fun run() {
            if (displayOff || !activityStarted) return
            val meter = audioEncoder.meter ?: checkedMeter()
            if (meter != null) meter.pollLevels()
            deck.level(meter?.rmsDb, meter?.peakDb ?: 0.0)
            if (micOnlyMode) {
                val next = ControlDeck.levelText(meter?.rmsDb)
                if (!TextUtils.equals(micOnlyLevel.text, next)) micOnlyLevel.text = next
                micOnlyWave.push(if (meter == null) 0f else ((60 + meter.peakDb) / 60).toFloat())
            }
            // The live mark breathes with the voice.
            val loud = if (meter == null || liveSinceMs == 0L || micMuted || !DeckStyle.motion || statusDot.visibility != View.VISIBLE) 0f else ((meter.rmsDb + 50) / 38).toFloat().coerceIn(0f, 1f)
            val dotScale = 1f + 0.35f * loud
            if (kotlin.math.abs(dotScale - lastDotScale) >= 0.01f) {
                lastDotScale = dotScale
                statusDot.animate().scaleX(dotScale).scaleY(dotScale).setDuration(WaveView.LEVEL_MS).start()
            }
            val tick = beat++
            if (tick % 12 == 0) renderDeck()
            if (tick % 3 == 0 && deck.page == DeckPage.Live) refreshCameraParams()
            mainHandler.postDelayed(this, WaveView.LEVEL_MS)
        }
    }

    private val micMonitor = dev.openstream.app.audio.MicMonitor()
    @Volatile private var monitorAllowed = false

    /** Before the stream, the meter runs on its own so the microphone can be checked. */
    private fun checkedMeter(): dev.openstream.app.audio.PcmProcessor? {
        val prefs = settings()
        val allowed = resumed && !phoneConnected && activeTargetName == null && callerConnectThread == null && !micMuted && !displayOff && !IrlStreamService.isLive &&
            prefs.getBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, true) &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (allowed == monitorAllowed && (micMonitor.meter != null) == allowed) return micMonitor.meter
        monitorAllowed = allowed
        if (!allowed) micMonitor.requestStop()
        val key = prefs.getString(SettingsActivity.KEY_AUDIO_INPUT, null)
        // The microphone can take a moment to open, which must not hold up the screen.
        runCatching {
            cameraWorker.execute {
                if (monitorAllowed) {
                    micMonitor.start(getSystemService(android.media.AudioManager::class.java)?.microphones()?.entries?.firstOrNull { it.key.key == key }?.value)
                    if (!monitorAllowed) micMonitor.stop()
                } else micMonitor.stop()
            }
        }
        return null
    }

    private var resumed = false

    private lateinit var audioEncoder: MediaCodecAudioEncoder
    private lateinit var streamClient: SrtStreamClient
    private lateinit var phoneAdvertiser: PhoneDiscoveryAdvertiser
    private lateinit var obsDiscoveryClient: ObsDiscoveryClient
    private val obsDiscoveryClientReady get() = ::obsDiscoveryClient.isInitialized
    private lateinit var controlServer: CameraControlServer

    private var streamConfig = StreamConfig.Default1080p30
    private val mainHandler = Handler(Looper.getMainLooper())
    private var reservationState = ReservationState()
    @Volatile private var activeTargetName: String? = null
    @Volatile private var phoneServerRunning = false
    @Volatile private var phoneConnected = false
        set(value) {
            field = value
            if (!value && ::controlServer.isInitialized) controlServer.resetTally()
        }
    @Volatile private var firstMediaFrameSent = false
    @Volatile private var audioSilencedBySystem = false
    @Volatile private var selectedObsHost: String? = null
    private var currentDevices: List<DiscoveredObsDevice> = emptyList()
    @Volatile private var listenerThread: Thread? = null
    @Volatile private var callerConnectThread: Thread? = null
    @Volatile private var callerGeneration = 0L
    @Volatile private var pendingListenerStart = false
    private val obsPort by lazy { ObsPort.get(this) }
    @Volatile private var listenerGeneration = 0L
    @Volatile private var activityStarted = false
    /** Live while the app is hidden. The camera then draws to [hiddenPreview] instead of the screen. */
    @Volatile private var hiddenLive = false
    @Volatile private var hiddenPreview: PreviewSink? = null
    private var showingIrlLive = false
    private val lifecycleStartGate = LifecycleStartGate()
    private var keepScreenOn = false
    private var displayOff = false
    private var originalBrightness = -1f
    private var torchOn = false
    private var currentLens: CameraLens = CameraLens.Back
    private var availableLenses: List<CameraLens> = listOf(CameraLens.Back)
    private lateinit var scaleGestureDetector: ScaleGestureDetector
    private var zoomHideRunnable: Runnable? = null
    private var controlsVisible = true
    private var currentPort: Int = ConnectionTarget.DEFAULT_PORT
    private var releaseReservationRunnable: Runnable? = null
    private var reservationGeneration = 0L
    private var lensRestartRunnable: Runnable? = null
    private var identifyHideRunnable: Runnable? = null
    private var activeStreamBitrate: Int = streamConfig.bitrate
    private val callerLifecycleLock = Any()
    private lateinit var screenCapture: ScreenCaptureController
    @Volatile private var screenCaptureActive = false
    @Volatile private var highRoute: UsbStreamRoute.Verified? = null
    private var pendingHighRoute: UsbStreamRoute.Verified? = null
    @Volatile private var highModeError: String? = null
    @Volatile private var obsStartupError: String? = null
    private var screenConsentPending = false
    private var screenConsentListenerGen = -1L
    private var screenConsentCallerGen = -1L
    private var screenConsentEncoder: MediaCodecVideoEncoder? = null
    private var adaptiveController: AdaptiveBitrateController? = null
    private var adaptiveSession = -1L
    private var adaptiveFailed = false
    @Volatile private var lastLearnedBitrate: Int? = null
    @Volatile private var lastUnifiedKeyframeNs: Long = 0L
    @Volatile private var forceAvcForPeer = false
    @Volatile private var receiverSupportsPortrait = false
    @Volatile private var activeBaseEncodeWidth = 0
    @Volatile private var activeBaseEncodeHeight = 0
    private val listenerNegotiationGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var adaptationPending = false
    @Volatile private var adaptiveFeedback = ""
    @Volatile private var adaptiveQualityWarning: String? = null
    @Volatile private var obsRouteUsesWifi: Boolean? = null
    @Volatile private var obsCanvasFps: Int? = null
    private val adaptationWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val streamLocksLock = Any()
    private var streamWakeLock: PowerManager.WakeLock? = null
    private var streamWifiLocks: List<WifiManager.WifiLock> = emptyList()
    // Feature #3: EGL/GLES surface bridge for seamless mid-stream resolution scaling.
    private var dynamicScaleSurface: DynamicScaleSurface? = null
    // Feature #4: Hot-standby Wi-Fi + 5G/LTE multi-path network monitor.
    private var multiPathMonitor: MultiPathNetworkMonitor? = null
    // Immutable MIME pinned once SRT muxer is initialized for the active session.
    @Volatile private var activeSessionMime: String? = null


    private val reservedBy: String?
        get() = reservationState.confirmedSourceInstanceId

    private val reservedSlotLabel: String?
        get() = reservationState.confirmedReservation?.slotLabel?.takeIf { it.isNotBlank() }

    private val advertisedReservationId: String?
        get() = reservationState.advertisedSourceInstanceId

    private fun isPhoneBusy(): Boolean = reservationState.isBusy(phoneConnected)

    private val abrTicker = object : Runnable {
        override fun run() {
            if (activeTargetName != null) {
                updateAdaptiveBitrate()
                mainHandler.postDelayed(this, ABR_POLL_MS)
            }
        }
    }

    private val statsTicker = object : Runnable {
        override fun run() {
            renderStreamStats()
            if (activeTargetName != null) {
                mainHandler.postDelayed(this, 1_000)
            }
        }
    }

    // ─────────────────────────── Lifecycle ───────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeUiInstance = this
        enableEdgeToEdge()
        screenCapture = ScreenCaptureController(this)
        requestRuntimePermissions()
        setContentView(R.layout.activity_main)
        bindViews()
        UpdateCheck.checkIfDue(this) { version ->
            activeUiInstance?.let { ui ->
                ui.runOnUiThread { ui.showHudToast("OpenStream $version is out. See Updates in settings") }
            }
        }
        setupGestureDetector()

        val retained = MicOnlyService.takeRetainedSession()
        if (retained != null) {
            currentPort = retained.currentPort
            streamConfig = retained.streamConfig
            activeStreamBitrate = retained.activeStreamBitrate
            streamClient = retained.streamClient
            audioEncoder = retained.audioEncoder
            phoneAdvertiser = retained.phoneAdvertiser
            controlServer = retained.controlServer
            reservationState = retained.reservationState
            listenerThread = retained.listenerThread
            listenerGeneration = retained.listenerGeneration
            phoneServerRunning = retained.phoneServerRunning
            phoneConnected = retained.phoneConnected
            activeTargetName = retained.activeTargetName
            selectedObsHost = retained.selectedObsHost
            micOnlyMode = true
            micMuted = audioEncoder.muted
            firstMediaFrameSent = phoneConnected && streamClient.stats.audioAccessUnitsSent > 0L
            encoder = createVideoEncoder(activeStreamBitrate)
            camera = createCameraController()
            obsDiscoveryClient = createObsDiscoveryClient()
            micOnlyOverlay.visibility = View.VISIBLE
            micOnlyOverlay.alpha = 1f
            updateMicOnlySubtitle()
            renderMicOnlyUi()
            renderQualityChip()
            renderDisconnectVisibility()
            if (phoneConnected) {
                val target = activeTargetName ?: "OBS"
                if (firstMediaFrameSent) {
                    showLiveState(target)
                } else {
                    statusText.text = "Waiting for audio…"
                    setStatusDotColor(R.color.os_warning)
                }
                mainHandler.removeCallbacks(statsTicker)
                mainHandler.post(statsTicker)
            }
        } else {
            currentPort = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
                .getInt(SettingsActivity.KEY_LISTENING_PORT, ConnectionTarget.DEFAULT_PORT)
                .takeIf { it in 1024..65535 }
                ?: ConnectionTarget.DEFAULT_PORT
            streamConfig = loadSavedStreamConfig()
            activeStreamBitrate = streamConfig.bitrate
            renderQualityChip()

            streamClient = SrtStreamClient()
            if (!streamClient.isNativeAvailable) {
                statusDetail.text =
                    "SRT unavailable: ${streamClient.nativeLoadError?.message ?: "missing native lib"}"
            }
            phoneAdvertiser = createPhoneAdvertiser()
            obsDiscoveryClient = createObsDiscoveryClient()
            encoder = createVideoEncoder(activeStreamBitrate)
            audioEncoder = createAudioEncoder()
            camera = createCameraController()
            renderQualityChip()
            controlServer = createControlServer()
        }
        multiPathMonitor = MultiPathNetworkMonitor(applicationContext) { backupIp ->
            streamClient.backupLocalAddress = backupIp
            streamClient.bondingMode = if (backupIp != null) "backup" else null
        }

        MicOnlyService.onDisconnectRequested = {
            activeUiInstance?.let { ui ->
                ui.runOnUiThread {
                    ui.disconnectFromMicOnlyNotification()
                }
            }
        }
        CameraLiveService.onStopRequested = {
            activeUiInstance?.let { ui -> ui.runOnUiThread { ui.stopFromLiveNotification() } }
        }
        MicOnlyService.onPromotionFailed = { reason ->
            activeUiInstance?.let { ui ->
                ui.runOnUiThread {
                    ui.rollbackMicOnlyPromotionFailure(reason)
                }
            }
        }

        cameraPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                previewTexture = texture
                previewSurface = Surface(texture)
                showLivePreviewAgain()
                initializeLenses()
                startPreviewIfAllowed()
                startPhoneServerIfAllowed()
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                // TextureView resets the producer buffer to the view dimensions on resize.
                restorePreviewBuffer(texture)
                adjustPreviewAspectRatio()
            }

            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                if (!screenCaptureActive && !screenConsentPending && !micOnlyMode && !hiddenLive) {
                    camera.stop()
                    stopPhoneServer(clearReservation = false, updateStatus = false)
                }
                previewSurface?.release()
                previewSurface = null
                previewTexture = null
                return true
            }
        }

        setupButtons()
        setupWindowInsets()
        setSystemBarsVisible(true)
        // Android repeats the last pairing link when it restarts the app. That is not a new request.
        val newLink = savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        if (newLink || obsPort.isOpen) handlePairingIntent(intent)
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(OnboardingActivity.KEY_ONBOARDING_COMPLETED, false)) {
            window.decorView.postDelayed({ startInteractiveTour() }, 360L)
        }
    }

    private fun createObsDiscoveryClient(): ObsDiscoveryClient = ObsDiscoveryClient(
        context = applicationContext,
        onDevicesChanged = { devices ->
            currentDevices = devices
            if (!reservationState.hasReservationToDisconnect) obsPort.seenWhileFree(devices)
            if (activityStarted) {
                renderObsSlots(devices)
                connectWhenFound()
            }
        },
    )

    private fun createControlServer(): CameraControlServer {
        val appContext = applicationContext
        val backgroundCameraStub by lazy {
            Camera2Controller(
                context = appContext,
                previewSurfaceProvider = { throw IllegalStateException("Camera preview unavailable in background") },
            )
        }
        val port = obsPort
        return CameraControlServer(
            openProvider = { port.isOpen },
            srtTiming = { streamClient.telemetry()?.let { it.rttMs to it.sendBufferMs } },
            cameraProvider = { activeUiInstance?.camera ?: backgroundCameraStub },
            lensListProvider = { activeUiInstance?.availableLenses ?: emptyList() },
            currentLensProvider = { activeUiInstance?.currentLens ?: CameraLens.Back },
            onSwitchLens = { lens -> activeUiInstance?.let { ui -> ui.runOnUiThread { ui.selectLens(lens) } } },
            onToggleTorch = { enabled ->
                activeUiInstance?.let { ui ->
                    ui.runOnUiThread {
                        ui.torchOn = enabled
                        ui.camera.setTorch(enabled)
                        ui.setTorchUi(enabled)
                    }
                }
            },
            reservationProvider = {
                activeUiInstance?.reservedBy
                    ?: MicOnlyService.peekRetainedSession()?.reservationState?.confirmedSourceInstanceId
            },
            onNegotiate = { capabilities, peer, localAddress, bitrate ->
                activeUiInstance?.prepareHighMode(capabilities, peer, localAddress, bitrate) ?: true
            },
            onRequestKeyframe = { activeUiInstance?.requestKeyframeThrottled() ?: false },
            onSyncPulse = { durationMs -> activeUiInstance?.triggerSyncPulse(durationMs) },
            onReservationCommitted = {
                activeUiInstance?.commitPendingHighRoute()
            },
            sessionProvider = {
                val ui = activeUiInstance
                val cfg = ui?.streamConfig
                    ?: MicOnlyService.peekRetainedSession()?.streamConfig
                    ?: StreamConfig.Default1080p30
                val codecMime = ui?.encoder?.resolvedCodecMime() ?: cfg.codecPreference.advertisedMimeType()
                ReceiverCapabilities.session(cfg, codecMime)
            },
            safetyProvider = { activeUiInstance?.safetyStatus },
            linkProvider = {
                (activeUiInstance?.streamClient ?: MicOnlyService.peekRetainedSession()?.streamClient)?.linkStatus()
            },
            onReserve = { sourceInstanceId, slotLabel, bitrateMbps ->
                val ui = activeUiInstance
                if (ui != null) {
                    ui.reserveForSource(sourceInstanceId, slotLabel, bitrateMbps).also { accepted ->
                        if (accepted) {
                            ui.runOnUiThread {
                                ui.obsStartupError = null
                                ui.statusText.text = "Connecting to ${slotLabel.ifBlank { "OBS" }}"
                                ui.setStatusDotColor(R.color.os_warning)
                                ui.statusDetail.text = "OBS acknowledged; waiting to go live"
                                ui.renderDisconnectVisibility()
                                ui.renderObsSlots(ui.currentDevices)
                            }
                        }
                    }
                } else {
                    val retained = MicOnlyService.peekRetainedSession()
                    if (retained != null && port.isOpen) {
                        val effectiveSlot = slotLabel.ifBlank {
                            retained.reservationState.confirmedReservation?.slotLabel.orEmpty()
                        }
                        retained.reservationState.confirm(sourceInstanceId, effectiveSlot, bitrateMbps).also { ok ->
                            if (ok) {
                                port.connected(sourceInstanceId)
                                retained.activeTargetName = effectiveSlot.ifBlank { "OBS" }
                                MicOnlyService.updateNotification(appContext, retained.activeTargetName)
                            }
                        }
                    } else false
                }
            },
            onRelease = { sourceInstanceId ->
                val ui = activeUiInstance
                if (ui != null) {
                    ui.releaseForSource(sourceInstanceId)
                } else {
                    val retained = MicOnlyService.peekRetainedSession()
                    if (retained != null) {
                        val released = retained.reservationState.confirmedSourceInstanceId == sourceInstanceId
                        if (released) {
                            retained.reservationState.clear()
                            retained.activeTargetName = null
                            MicOnlyService.updateNotification(appContext, null)
                        }
                        released || retained.reservationState.confirmedSourceInstanceId == null
                    } else true
                }
            },
            onTallyChanged = {
                activeUiInstance?.let { ui -> ui.runOnUiThread { ui.renderTally() } }
            },
            onIdentify = { label, subtitle ->
                activeUiInstance?.let { ui -> ui.runOnUiThread { ui.showIdentifyOverlay(label, subtitle) } }
            },
            micOnlyProvider = {
                activeUiInstance?.micOnlyMode ?: (MicOnlyService.peekRetainedSession() != null)
            },
            onSetMicOnly = { enabled ->
                val ui = activeUiInstance
                if (ui != null) {
                    ui.handleRemoteMicOnlySwitch(enabled)
                } else if (MicOnlyService.peekRetainedSession() != null) {
                    if (enabled) {
                        MicOnlySwitchResult(applied = true, micOnly = true)
                    } else {
                        MicOnlySwitchResult(
                            applied = false,
                            micOnly = true,
                            error = "Reopen OpenStream on phone to restore camera",
                            requiresForeground = true,
                        )
                    }
                } else {
                    MicOnlySwitchResult(
                        applied = false,
                        micOnly = false,
                        error = "Reopen OpenStream on phone to change stream profile",
                        requiresForeground = true,
                    )
                }
            },
            onError = { message ->
                activeUiInstance?.let { ui -> ui.runOnUiThread { ui.statusDetail.text = message } }
            },
        )
    }

    private fun commitPendingHighRoute() {
        var cancelPendingAccept = false
        synchronized(this) {
            if (reservedBy != null && streamConfig.requiresUsb) {
                pendingHighRoute?.let { route ->
                    val routeChanged = highRoute != route
                    streamClient.requiredLocalAddress = route.localAddress
                    streamClient.requiredInterfaceName = route.interfaceName
                    streamClient.requiredPeerAddress = route.targetAddress
                    highRoute = route
                    cancelPendingAccept = routeChanged && !phoneConnected && phoneServerRunning
                }
            }
            pendingHighRoute = null
        }
        if (cancelPendingAccept) {
            streamClient.disconnect()
        }
    }

    override fun onStart() {
        super.onStart()
        getSystemService(android.hardware.display.DisplayManager::class.java).registerDisplayListener(turnListener, mainHandler)
        followDisplay()
        mainHandler.removeCallbacks(deckTicker)
        activityStarted = true
        deck.setMetersPaused(displayOff)
        renderDeck()
        if (!displayOff) mainHandler.post(deckTicker)
        showLivePreviewAgain()
        if (!lifecycleStartGate.onStart()) return
        startActivityServices()
    }

    private fun startActivityServices() {
        if (screenCaptureActive || screenConsentPending) return
        if (!activityStarted || !lifecycleStartGate.canStart()) return
        if (blockedByIrlLive()) return
        obsDiscoveryClient.start()
        if (obsPort.isOpen) {
            phoneAdvertiser.start()
            controlServer.start()
            multiPathMonitor?.start()
            if (micOnlyMode && !MicOnlyService.isRunning) {
                val result = MicOnlyService.startAndConfirm(this, activeTargetName)
                if (!result.started) {
                    rollbackMicOnlyPromotionFailure(result.error ?: "Could not start background mic service")
                }
            }
        } else {
            statusText.text = getString(R.string.status_stopped)
            statusDetail.text = closedStatus()
        }
        startPreviewIfAllowed()
        startPhoneServerIfAllowed()
        finishConnect()
    }

    override fun onPause() {
        resumed = false
        monitorAllowed = false
        micMonitor.requestStop()
        runCatching { cameraWorker.execute { micMonitor.stop() } }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        mainHandler.removeCallbacks(safetyTicker)
        mainHandler.post(safetyTicker)
        // Reload listening port and video quality from settings if changed
        val settingsPrefs = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
        tallyEnabled = settingsPrefs.getBoolean(SettingsActivity.KEY_TALLY, true)
        renderTally()
        val savedPort = settingsPrefs.getInt(SettingsActivity.KEY_LISTENING_PORT, currentPort)
        if (savedPort != currentPort && savedPort in 1024..65535) {
            changePort(savedPort)
        }
        val savedConfig = loadSavedStreamConfig()
        if (savedConfig != streamConfig) {
            applyStreamConfig(savedConfig)
        }
        val savedMicOnly = settingsPrefs.getBoolean(SettingsActivity.KEY_MIC_ONLY_MODE, false)
        if (savedMicOnly != micOnlyMode) {
            setMicOnlyMode(savedMicOnly, fromObs = false)
        }
        framingGrid.configure(
            settingsPrefs.getBoolean(SettingsActivity.KEY_FRAMING_GRID, false),
            SafeZone.fromPreference(settingsPrefs.getString(SettingsActivity.KEY_SAFE_ZONE, null)),
            settingsPrefs.getBoolean(SettingsActivity.KEY_CROSSHAIR, false),
        )
        updateFramingVisibility()
        if (settingsPrefs.getBoolean(SettingsActivity.KEY_STAY_ON_DEFAULT, false) && !keepScreenOn) {
            toggleKeepScreenOn()
        }
        renderQualityChip()
        if (settingsPrefs.getBoolean(SettingsActivity.KEY_REPLAY_TOUR_PENDING, false)) {
            settingsPrefs.edit().putBoolean(SettingsActivity.KEY_REPLAY_TOUR_PENDING, false).apply()
            window.decorView.postDelayed({ startInteractiveTour() }, 260L)
        }
    }

    private fun startInteractiveTour() {
        if (isFinishing || isDestroyed) return
        openSheet(DeckSheet.None)
        showPreviewControls()
        val overlay = SpotlightTourOverlay(this)
        val steps = listOf(
            SpotlightTourOverlay.Step(
                targetView = { deck.dial },
                title = "The dial",
                description = "Your computer shows up here once OBS is open on the same Wi-Fi, a hotspot or a USB cable. While you stream, turn it to zoom, focus or set the light. Pull it away to clear the picture.",
                nextLabel = "Next",
                paddingDp = 6f,
                cornerRadiusDp = 14f,
            ),
            SpotlightTourOverlay.Step(
                targetView = { deck.toolsKey },
                title = "Tools",
                description = "Share the screen, switch cameras, or add framing guides. Adjust sets the picture up before you go live.",
                nextLabel = "Next",
                paddingDp = 6f,
                cornerRadiusDp = 14f,
            ),
            SpotlightTourOverlay.Step(
                targetView = { deck.soundKey },
                title = "Sound",
                description = "Check your level, choose a microphone or mute. It turns orange while you are muted.",
                nextLabel = "Next",
                paddingDp = 6f,
                cornerRadiusDp = 14f,
            ),
            SpotlightTourOverlay.Step(
                targetView = { btnTopSettings },
                title = "Settings",
                description = "Next, a quick look at video quality and what the phone does while you stream.",
                nextLabel = "Open settings",
                paddingDp = 6f,
                cornerRadiusDp = 14f,
            ),
        )
        overlay.start(
            activity = this,
            steps = steps,
            globalOffset = 0,
            globalTotal = 6,
            onComplete = {
                val intent = Intent(this, SettingsActivity::class.java)
                    .putExtra("cameraId", camera.selectedCameraId())
                    .putExtra(SettingsActivity.EXTRA_CONTINUE_TOUR, true)
                startActivity(intent)
                @Suppress("DEPRECATION")
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            },
            onSkip = {
                getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
                    .putBoolean(OnboardingActivity.KEY_ONBOARDING_COMPLETED, true)
                    .apply()
            },
        )
    }

    /**
     * The IRL service owns the camera and the process-global native SRT session
     * while live. Show that instead of starting OBS mode, and resume OBS mode
     * once the IRL stream ends.
     */
    private fun blockedByIrlLive(): Boolean {
        mainHandler.removeCallbacks(irlLiveRecheck)
        if (!IrlStreamService.isLive) {
            if (showingIrlLive) {
                showingIrlLive = false
                statusText.text = getString(R.string.status_ready)
                statusDetail.text = getString(R.string.status_waiting)
            }
            return false
        }
        showingIrlLive = true
        statusText.text = "IRL stream is live"
        statusDetail.text = "Stop it in IRL Live to use OBS mode"
        mainHandler.postDelayed(irlLiveRecheck, IRL_LIVE_RECHECK_MS)
        return true
    }

    private val irlLiveRecheck = Runnable { startActivityServices() }

    override fun onStop() {
        getSystemService(android.hardware.display.DisplayManager::class.java).unregisterDisplayListener(turnListener)
        mainHandler.removeCallbacks(deckTicker)
        statusDot.animate().cancel(); statusDot.scaleX = 1f; statusDot.scaleY = 1f; lastDotScale = 1f
        deck.setMetersPaused(true); micOnlyWave.pause()
        showPreviewControls()
        activityStarted = false
        mainHandler.removeCallbacks(irlLiveRecheck)
        if (obsPort.isOpen && (screenCaptureActive || screenConsentPending)) {
            super.onStop()
            return
        }
        // While disconnected nothing may keep running in the background, not even the search for computers.
        if (micOnlyMode && !isFinishing && obsPort.isOpen) {
            // Never promote a foreground service from onStop(): Android 12+/14+ restricts
            // background FGS starts. Only refresh the already-promoted notification.
            MicOnlyService.updateNotification(this, activeTargetName)
            super.onStop()
            return
        }
        if (!isFinishing && activeTargetName != null && CameraLiveService.isRunning) {
            hideLivePreview()
        } else {
            stopHiddenServices()
        }
        super.onStop()
    }

    /** Keeps streaming with no screen. A stopped TextureView would stall the camera. */
    private fun hideLivePreview() {
        hiddenLive = true
        if (hiddenPreview == null) hiddenPreview = PreviewSink(Size(1280, 720))
        refreshPreviewOutput()
    }

    private fun showLivePreviewAgain() {
        if (!hiddenLive || !activityStarted || previewSurface?.isValid != true) return
        hiddenLive = false
        val sink = hiddenPreview
        hiddenPreview = null
        refreshPreviewOutput { sink?.release() }
    }

    private fun refreshPreviewOutput(after: () -> Unit = {}) {
        val current = camera
        Thread({
            runCatching { current.refreshPreviewOutput() }.onFailure { Log.w("OpenStream", "Could not move the preview", it) }
            after()
        }, "OpenStreamPreviewOutput").apply { isDaemon = true; start() }
    }

    /** The stream ended while the app was hidden, so let go of the camera and network as usual. */
    private fun endHiddenLive() {
        if (!hiddenLive) return
        hiddenLive = false
        val sink = hiddenPreview
        mainHandler.post {
            if (activityStarted) {
                // Opened again in the meantime. Carry on with the visible preview.
                if (hiddenPreview === sink) hiddenPreview = null
                refreshPreviewOutput { sink?.release() }
            } else {
                stopHiddenServices {
                    if (hiddenPreview === sink) hiddenPreview = null
                    sink?.release()
                }
            }
        }
    }

    private fun stopFromLiveNotification() {
        CameraLiveService.stop(this)
        val visible = activityStarted
        closeObsPort()
        stopStream(updateStatus = false)
        if (visible) {
            startPreviewIfAllowed()
        }
    }

    private fun stopHiddenServices(after: () -> Unit = {}) {
        CameraLiveService.stop(this)
        if (!obsPort.isOpen) MicOnlyService.stop(this)
        lifecycleStartGate.onStop()
        cancelLensRestart()
        // Never block the UI thread on network/thread joins (AGENTS.md 6).
        // Flag flips are immediate; heavy teardown runs on a daemon thread.
        // stopPhoneServer detects a non-UI thread and runs blocking teardown inline.
        Thread({
            try {
                runCatching { camera.stop() }
                runCatching { stopPhoneServer(clearReservation = false, updateStatus = false) }
                runCatching { obsDiscoveryClient.stop() }
                runCatching { phoneAdvertiser.stop() }
                runCatching { controlServer.stop() }
                runCatching { multiPathMonitor?.stop() }
            } finally {
                after()
                if (lifecycleStartGate.finishTeardown()) {
                    mainHandler.post { startActivityServices() }
                }
            }
        }, "OpenStreamActivityStop").apply { isDaemon = true; start() }
    }

    override fun onDestroy() {
        if (activeUiInstance === this) activeUiInstance = null
        MicOnlyService.onDisconnectRequested = null
        MicOnlyService.onPromotionFailed = null
        CameraLiveService.onStopRequested = null
        CameraLiveService.stop(this)
        hiddenLive = false
        saturationAnimator?.cancel()
        monitorAllowed = false
        micMonitor.requestStop()
        cameraWorker.shutdownNow()
        screenCapture.stop()
        if (screenCaptureActive) stopStream(updateStatus = false)
        runCatching { multiPathMonitor?.stop() }
        releaseStreamLocks()
        adaptationWorker.shutdownNow()
        identifyHideRunnable?.let(mainHandler::removeCallbacks)
        identifyHideRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { obsDiscoveryClient.stop() }

        if (micOnlyMode && MicOnlyService.isRunning && !isFinishing) {
            // Retain the live Mic-Only session inside MicOnlyService so audio streaming
            // and the notification Disconnect button survive Developer Options ->
            // "Don't keep activities" and configuration changes with zero Activity leak.
            runCatching { camera.stop() }
            runCatching { encoder.stop() }
            val capturedClient = streamClient
            val capturedAudio = audioEncoder
            val capturedAdvertiser = phoneAdvertiser
            val capturedControl = controlServer
            val capturedReservation = reservationState
            val port = obsPort
            val retained = MicOnlyService.RetainedSession(
                streamConfig = streamConfig,
                currentPort = currentPort,
                streamClient = capturedClient,
                audioEncoder = capturedAudio,
                phoneAdvertiser = capturedAdvertiser,
                controlServer = capturedControl,
                reservationState = capturedReservation,
                listenerThread = listenerThread,
                listenerGeneration = listenerGeneration,
                phoneServerRunning = phoneServerRunning,
                phoneConnected = phoneConnected,
                activeTargetName = activeTargetName,
                selectedObsHost = selectedObsHost,
                activeStreamBitrate = activeStreamBitrate,
                teardownSession = {
                    runCatching { capturedClient.disconnect() }
                    runCatching { capturedAudio.stop() }
                    runCatching { capturedControl.stop() }
                    runCatching { capturedAdvertiser.stop(if (port.isOpen) null else goodbye(port.id, capturedControl)) }
                    capturedReservation.clear()
                },
            )
            MicOnlyService.storeRetainedSession(retained)
            super.onDestroy()
            return
        }

        MicOnlyService.stop(this)
        if (screenCaptureActive || micOnlyMode || phoneServerRunning || activeTargetName != null) {
            stopStream(updateStatus = false)
            stopPhoneServer(clearReservation = true, updateStatus = false)
        }
        val capturedCamera = camera
        val capturedEncoder = encoder
        val capturedAudio = audioEncoder
        val capturedAdvertiser = phoneAdvertiser
        val capturedControl = controlServer
        Thread({
            runCatching { capturedCamera.stop() }
            hiddenPreview?.release()
            runCatching { capturedEncoder.stop() }
            runCatching { capturedAudio.stop() }
            runCatching { capturedAdvertiser.stop() }
            runCatching { capturedControl.stop() }
        }, "OpenStreamActivityDestroy").apply { isDaemon = true; start() }
        clearReservation()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 100) return
        val cameraGranted = checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!cameraGranted) {
            statusText.text = "Camera permission required"
            statusDetail.text = "Grant camera access to stream; audio continues muted"
            return
        }
        if (!audioGranted) {
            statusDetail.text = "Microphone denied; streaming video without audio"
        }
        initializeLenses()
        startPreviewIfAllowed()
        startPhoneServerIfAllowed()
    }

    @Deprecated("Uses the platform Activity result API to avoid an AndroidX dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 402) {
            screenConsentPending = false
            val expectedEncoder = screenConsentEncoder
            val sessionMatches = listenerGeneration == screenConsentListenerGen &&
                callerGeneration == screenConsentCallerGen &&
                expectedEncoder != null &&
                encoder === expectedEncoder
            screenConsentEncoder = null
            if (resultCode == RESULT_OK && data != null && activeTargetName != null && sessionMatches) {
                val expectedListenerGen = listenerGeneration
                val expectedCallerGen = callerGeneration
                val densityDpi = resources.displayMetrics.densityDpi
                val microphone = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                    getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
                        .getBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, true)
                screenCaptureActive = true
                camera.onFrameSettingsChanged?.invoke()
                renderStreamSourceButton()
                statusDetail.text = "Starting screen sharing…"
                // Recreate MediaCodec after stopping Camera2 so VirtualDisplay gets a fresh
                // input Surface (never previously owned by Camera2) with repeat-frame keepalive
                // and a fresh SPS/PPS + IDR keyframe.
                Thread({
                    val surfaceResult = runCatching {
                        synchronized(callerLifecycleLock) {
                            check(screenCaptureActive &&
                                listenerGeneration == expectedListenerGen &&
                                callerGeneration == expectedCallerGen &&
                                activeTargetName != null) { "Screen sharing session ended" }
                            camera.stop()
                            releaseDynamicScalerLocked()
                            adaptiveSession = -1L
                            encoder.stop()
                            encoder.start(repeatPreviousFrameAfterUs = SCREEN_FRAME_REPEAT_US)
                            encoder.inputSurface()
                        }
                    }
                    mainHandler.post {
                        val surface = surfaceResult.getOrNull()
                        if (surface == null) {
                            if (screenCaptureActive) {
                                Log.e("OpenStream", "Screen encoder failed to start", surfaceResult.exceptionOrNull())
                                stopScreenCapture()
                                stopStream()
                                statusText.text = "Screen sharing couldn’t start"
                                statusDetail.text = "Choose a lower video quality in Settings, then try sharing again."
                                startPreviewIfAllowed()
                            }
                            return@post
                        }
                        if (!screenCaptureActive ||
                            listenerGeneration != expectedListenerGen ||
                            callerGeneration != expectedCallerGen ||
                            activeTargetName == null
                        ) {
                            return@post
                        }
                        try {
                            screenCapture.start(
                                resultCode, data, surface, streamConfig.width,
                                streamConfig.height, densityDpi, microphone,
                            ) { reason ->
                                mainHandler.post {
                                    stopScreenCapture()
                                    stopStream()
                                    statusDetail.text = reason
                                    startPreviewIfAllowed()
                                }
                            }
                            statusDetail.text = "Sharing screen · microphone or muted; app audio is not captured"
                        } catch (error: Exception) {
                            Log.e("OpenStream", "Screen capture failed to start", error)
                            stopScreenCapture()
                            stopStream()
                            statusText.text = "Screen sharing couldn’t start"
                            statusDetail.text = "Tap Share Screen again and approve the Android prompt."
                            startPreviewIfAllowed()
                        }
                    }
                }, "OpenStreamScreenCaptureStart").apply { isDaemon = true; start() }
            } else {
                if (!activityStarted) {
                    phoneServerRunning = false
                    listenerGeneration += 1
                    stopStream()
                }
                refreshDeck()
            }
            return
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePairingIntent(intent)
    }

    @Deprecated("Platform Activity back handler")
    override fun onBackPressed() {
        when {
            sheet != DeckSheet.None -> openSheet(DeckSheet.None)
            !controlsVisible -> showPreviewControls()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    // ─────────────────────────── View binding ───────────────────────────

    private fun enableEdgeToEdge() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    private fun bindViews() {
        cameraPreview = findViewById(R.id.cameraPreview)
        framingGrid = findViewById(R.id.framingGrid)
        previewContainer = findViewById(R.id.previewContainer)
        previewPaused = findViewById(R.id.previewPaused)
        micOnlyOverlay = findViewById(R.id.micOnlyOverlay)
        micOnlySubtitle = findViewById(R.id.micOnlySubtitle)
        gestureLayer = findViewById(R.id.gestureLayer)
        scrimTop = findViewById(R.id.scrimTop)
        previewContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                // A size set while the parent is still being laid out would be lost.
                previewContainer.post(::adjustPreviewAspectRatio)
            }
        }
        statusCapsule = findViewById(R.id.statusCapsule)
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        liveTime = findViewById(R.id.liveTime)
        liveTarget = findViewById(R.id.liveTarget)
        statusDetail = findViewById(R.id.statusDetail)
        qualityChip = findViewById(R.id.qualityChip)
        zoomLabel = findViewById(R.id.zoomLabel)
        hudToast = findViewById(R.id.hudToast)
        btnTopSettings = findViewById(R.id.btnTopSettings)
        btnHideHud = findViewById(R.id.btnHideHud)
        micOnlyLevel = findViewById(R.id.micOnlyLevel)
        micOnlyWave = WaveView(this, 36, 4f, getColor(R.color.os_text_primary))
        findViewById<FrameLayout>(R.id.micOnlyWaveSlot).addView(micOnlyWave)
        deck = findViewById(R.id.controlDeck)
        deck.actions = deckActions
        deck.onZoomAgain = ::nextLens
        tallyBorder = findViewById(R.id.tallyBorder)
        screenOffOverlay = findViewById(R.id.screenOffOverlay)
        identifyOverlay = findViewById(R.id.identifyOverlay)
        topControls = findViewById(R.id.topControls)
        val strong = DeckStyle.face(this, 600)
        val plain = DeckStyle.face(this, 500)
        listOf(statusText, liveTime, micOnlyLevel, identifyOverlay, zoomLabel).forEach { it.typeface = strong }
        listOf(liveTarget, qualityChip, statusDetail, micOnlySubtitle, hudToast, previewPaused as TextView,
            findViewById(R.id.screenOffText), findViewById<TextView>(R.id.safetyBadge)).forEach { it.typeface = plain }
        // Status is written from many places in the session code. The deck follows all of them.
        val follow = object : android.text.TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: android.text.Editable?) = refreshDeck()
        }
        statusText.addTextChangedListener(follow)
        statusDetail.addTextChangedListener(follow)
        refreshDeck()
    }

    private fun attachPressSpring(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.springPress(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.springPress(false)
            }
            false
        }
    }

    private fun setupButtons() {
        listOf(statusCapsule, qualityChip, btnHideHud, btnTopSettings).forEach(::attachPressSpring)

        statusCapsule.setOnClickListener { showHudToast(statusDetail.text.toString()) }
        btnHideHud.setOnClickListener {
            deck.haptics.play(Haptics.Effect.Press)
            if (controlsVisible) hidePreviewControls() else showPreviewControls()
        }
        listOf(qualityChip, btnTopSettings).forEach { view ->
            view.setOnClickListener {
                deck.haptics.play(Haptics.Effect.Press)
                openSettings()
            }
        }
        // Tap the screen-off overlay to re-enable display and restore HUD
        screenOffOverlay.setOnClickListener {
            deck.haptics.play(Haptics.Effect.Press)
            toggleDisplayOff()
            showPreviewControls()
        }
    }

    // ─────────────────────────── Control deck ───────────────────────────

    private val deckActions = object : DeckActions {
        override fun onMain(action: DeckMain) {
            when (action) {
                DeckMain.Setup -> showObsSetupHelp()
                DeckMain.Connect -> connectToObs()
                DeckMain.Cancel, DeckMain.End -> endSession()
            }
        }

        override fun onSheet(sheet: DeckSheet) = openSheet(sheet)

        override fun onSource(source: Int) {
            when (source) {
                0 -> {
                    shareWhenLive = false
                    if (micOnlyMode) setMicOnlyMode(false, fromObs = false)
                    if (screenCaptureActive) toggleScreenShare()
                    refreshDeck()
                }
                1 -> when {
                    screenCaptureActive || screenConsentPending -> Unit
                    micOnlyMode -> showHudToast("Turn the camera back on before sharing the screen", isWarn = true)
                    isLiveSessionActive() || streamConfig.requiresUsb -> toggleScreenShare()
                    else -> {
                        // Android only grants screen access for a running stream, so ask then.
                        shareWhenLive = true
                        showHudToast("You’ll choose what to share once OBS connects")
                        refreshDeck()
                    }
                }
                else -> setMicOnlyMode(true, fromObs = false)
            }
        }

        override fun onComputer(index: Int) {
            val device = shownComputers.getOrNull(index)
            if (device != null) {
                selectedComputerId = device.sourceInstanceId
                computerPicked = true
                obsPort.savePairing(null)
            }
            if (obsPort.looking) {
                // The dial passes other computers on the way, so wait until it rests.
                obsPort.lookFor(device?.sourceInstanceId, SystemClock.elapsedRealtime() + DIAL_REST_MS)
                mainHandler.postDelayed({ connectWhenFound() }, DIAL_REST_MS)
            }
            refreshDeck()
        }

        override fun onTool(tool: DeckTool) = useTool(tool)
        override fun onInput() = chooseMicrophone()

        override fun onMute(on: Boolean) {
            micMuted = on
            audioEncoder.muted = on
            refreshDeck()
        }

        override fun onRumbleCut(on: Boolean) = savePreference(SettingsActivity.KEY_HIGH_PASS, on)
        override fun onLimiter(on: Boolean) = savePreference(SettingsActivity.KEY_LIMITER, on)

        override fun onStopTrying() = endSession()
        override fun onPickAnother() = endSession()

        override fun onTuck(tucked: Boolean) {
            if (tucked) hidePreviewControls() else showPreviewControls()
        }

        override fun onTouched() = scheduleLiveAutoHideIfEligible()
    }

    private fun endSession() {
        shareWhenLive = false
        closeObsPort()
        if (micOnlyMode) {
            setMicOnlyMode(false, fromObs = false)
        }
        renegotiatingUntilMs = 0L
        startPreviewIfAllowed()
    }

    /** Ends any stream and stops answering OBS until [connectToObs]. */
    private fun closeObsPort() {
        val advertiser = phoneAdvertiser
        val control = controlServer
        val ended = obsPort.close()
        obsStartupError = null
        stopPhoneServer(clearReservation = true)
        val monitor = multiPathMonitor
        ObsPort.worker.execute {
            monitor?.stop()
            // Signed after the server stopped, as a reservation could still have been in progress.
            control.stop()
            advertiser.stop(ended?.let { goodbye(it, control) })
        }
    }

    /** Lets OBS reach this phone again, and asks the chosen computer for a connection. */
    private fun connectToObs() {
        if (obsPort.pairing == null) {
            val shown = currentDevices.firstOrNull { it.sourceInstanceId == selectedComputerId }
            obsPort.lookFor(shown?.takeIf { computerPicked || obsPort.canUse(it) }?.sourceInstanceId)
        }
        if (obsPort.open()) {
            statusText.text = getString(R.string.status_ready)
            statusDetail.text = getString(R.string.status_waiting)
        }
        refreshDeck()
        // Waits for an earlier close to finish, so it cannot stop what starts here.
        // If the app is hidden by then, the tap stays remembered until it is opened again.
        ObsPort.worker.execute { mainHandler.post { startActivityServices() } }
    }

    private fun finishConnect() {
        if (!obsPort.isOpen) return
        val pairing = obsPort.pairing ?: return connectWhenFound()
        obsPort.savePairing(null)
        usePairing(Uri.parse(pairing))
    }

    /** Finishes a tap on Connect as soon as its computer shows up. */
    private fun connectWhenFound() {
        if (!obsPort.isOpen || !activityStarted) return
        val device = obsPort.wanted(currentDevices, SystemClock.elapsedRealtime()) ?: return
        obsPort.found()
        selectedComputerId = device.sourceInstanceId
        reserveForSlot(device)
    }

    private fun openSheet(next: DeckSheet) {
        sheet = next
        if (next != DeckSheet.None) showPreviewControls()
        renderDeck()
        scheduleLiveAutoHideIfEligible()
    }

    private fun openSettings() {
        if (screenCaptureActive || screenConsentPending) {
            showHudToast("Stop sharing the screen before changing settings", isWarn = true)
            return
        }
        startActivity(Intent(this, SettingsActivity::class.java).putExtra("cameraId", camera.selectedCameraId())
            .putExtra(SettingsActivity.EXTRA_LIVE, isLiveSessionActive()))
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.deck_rise, R.anim.deck_stay)
    }

    private fun settings() = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)

    private fun savePreference(key: String, value: Boolean) {
        settings().edit().putBoolean(key, value).apply()
        refreshDeck()
    }

    private fun useTool(tool: DeckTool) {
        val prefs = settings()
        fun answer(on: Boolean) = deck.haptics.play(if (on) Haptics.Effect.On else Haptics.Effect.Off)
        fun guides(
            grid: Boolean = prefs.getBoolean(SettingsActivity.KEY_FRAMING_GRID, false),
            zone: SafeZone = SafeZone.fromPreference(prefs.getString(SettingsActivity.KEY_SAFE_ZONE, null)),
            center: Boolean = prefs.getBoolean(SettingsActivity.KEY_CROSSHAIR, false),
        ) {
            SettingsActivity.saveGuides(prefs, grid, zone, center)
            framingGrid.configure(grid, zone, center)
            updateFramingVisibility()
        }
        when (tool) {
            DeckTool.Torch ->
                if (currentLens.isFrontFacing || micOnlyMode) showHudToast("The torch is next to the back camera")
                else toggleTorch()
            DeckTool.Flip ->
                if (micOnlyMode || screenCaptureActive || availableLenses.none { it.isFrontFacing } || availableLenses.none { it.isBackFacing }) {
                    showHudToast("There is no other camera to switch to right now")
                } else {
                    flipFrontBackCamera()
                }
            DeckTool.Mirror ->
                if (!camera.setFrameSettings(mirror = !camera.frameSettings.mirror)) showHudToast("Mirror isn’t available in this video mode")
            DeckTool.Rotate -> {
                val turns = OrientationLock.entries
                val next = turns[(camera.frameSettings.orientation.ordinal + 1) % turns.size]
                if (!camera.setFrameSettings(orientation = next)) showHudToast("Rotation isn’t available in this video mode")
            }
            DeckTool.Grid -> guides(grid = !prefs.getBoolean(SettingsActivity.KEY_FRAMING_GRID, false))
            DeckTool.Center -> guides(center = !prefs.getBoolean(SettingsActivity.KEY_CROSSHAIR, false))
            DeckTool.SafeZone -> {
                val zones = SafeZone.entries
                val now = SafeZone.fromPreference(prefs.getString(SettingsActivity.KEY_SAFE_ZONE, null))
                guides(zone = zones[(now.ordinal + 1) % zones.size])
            }
            DeckTool.StayOn -> toggleKeepScreenOn()
            DeckTool.BlackOut -> {
                openSheet(DeckSheet.None)
                if (!displayOff) toggleDisplayOff()
            }
            DeckTool.AeLock -> {
                val lock = !camera.controlStateNow.aeLocked
                if (camera.setAeLock(lock)) answer(lock) else showHudToast("Set ISO and Shutter to Auto to lock exposure")
            }
            DeckTool.Reset -> {
                camera.resetControls()
                showHudToast("Camera back to automatic")
            }
            DeckTool.Adjust -> openSheet(DeckSheet.Adjust)
        }
        refreshDeck()
    }

    private fun chooseMicrophone() {
        val manager = getSystemService(android.media.AudioManager::class.java) ?: return
        val devices = manager.microphones().keys.toList()
        val prefs = settings()
        val key = prefs.getString(SettingsActivity.KEY_AUDIO_INPUT, null)
        val names = listOf("Auto") + devices.map { it.name } + "No sound"
        val selected = if (!prefs.getBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, true)) names.lastIndex
        else devices.indexOfFirst { it.key == key } + 1
        android.app.AlertDialog.Builder(this)
            .setTitle("Microphone")
            .setSingleChoiceItems(names.toTypedArray(), selected) { dialog, index ->
                deck.haptics.play(Haptics.Effect.Press)
                val silent = index == names.lastIndex
                val changed = silent == prefs.getBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, true)
                prefs.edit().apply {
                    putBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, !silent)
                    if (!silent) putString(SettingsActivity.KEY_AUDIO_INPUT, devices.getOrNull(index - 1)?.key)
                }.apply()
                monitorAllowed = false
                runCatching { cameraWorker.execute { micMonitor.stop() } }
                if (changed && isLiveSessionActive()) showHudToast("Applies the next time you connect")
                dialog.dismiss()
                refreshDeck()
            }
            .show().dress()
    }

    private fun microphoneLabel(): String {
        val prefs = settings()
        if (!prefs.getBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, true)) return "No sound"
        val key = prefs.getString(SettingsActivity.KEY_AUDIO_INPUT, null) ?: return "Auto"
        val devices = getSystemService(android.media.AudioManager::class.java)?.microphones()?.keys.orEmpty()
        return devices.firstOrNull { it.key == key }?.name ?: "Auto, yours is unplugged"
    }

    private fun showObsSetupHelp() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Set up OBS")
            .setMessage(
                "1. Install the OpenStream plugin on your computer and open OBS.\n\n" +
                    "2. Under Sources, add OpenStream Camera.\n\n" +
                    "3. Open Docks, then OpenStream Camera Control, and pick this phone.\n\n" +
                    "The phone and the computer need the same Wi-Fi or hotspot, or a USB cable with USB tethering on. Either one can share the hotspot. Internet isn’t needed.",
            )
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton("Use USB") { _, _ -> showUsbHelp(this) }
            .show().dress()
    }

    private fun toggleScreenShare() {
        if (micOnlyMode) {
            showHudToast("Turn the camera back on before sharing the screen", isWarn = true)
            return
        }
        if (screenCaptureActive) {
            stopScreenCapture()
            stopStream()
            renderStreamSourceButton()
            startPreviewIfAllowed()
            startPhoneServerIfAllowed()
        } else if (activeTargetName == null || streamConfig.requiresUsb) {
            showScreenShareUnavailable()
        } else {
            android.app.AlertDialog.Builder(this).setTitle("Share screen with OBS?")
                .setMessage("Everything you share is sent to the connected OBS computer. Audio uses the microphone when enabled. Other apps' playback audio is not captured. Stop from the notification or by choosing Camera.")
                .setNegativeButton("Cancel", null).setPositiveButton("Choose screen") { _, _ ->
                    screenConsentPending = true
                    screenConsentListenerGen = listenerGeneration
                    screenConsentCallerGen = callerGeneration
                    screenConsentEncoder = encoder
                    @Suppress("DEPRECATION")
                    startActivityForResult(screenCapture.consentIntent(), 402)
                }.show().dress()
        }
    }

    /** Safe from any thread. Several changes in a row draw once. */
    private fun refreshDeck() {
        if (deckQueued.compareAndSet(false, true)) mainHandler.post(renderDeckNow)
    }

    private fun renderDeck() {
        // The first status changes arrive while the activity is still being put together.
        if (!::deck.isInitialized || !::camera.isInitialized || !::audioEncoder.isInitialized || isDestroyed) return
        val now = SystemClock.elapsedRealtime()
        val connected = isLiveSessionActive() || now < renegotiatingUntilMs
        val held = reservedBy != null
        if (!connected && !held) wentLive = false
        val lost = wentLive && !connected && held
        val connecting = !connected && reservationState.hasReservationToDisconnect
        val looking = obsPort.looking
        if (lost && sheet != DeckSheet.None) sheet = DeckSheet.None
        val page = deckPage(lost, connected, connecting, micOnlyMode, currentDevices.isNotEmpty(), sheet)

        val chosen = currentDevices.indexOfFirst {
            it.sourceInstanceId == if (connecting) advertisedReservationId else selectedComputerId
        }
        // While connecting there is nothing to choose, only one name to wait for.
        // While looking, the search itself is on the dial too, so that any computer can be turned to.
        shownComputers = when {
            connecting -> listOfNotNull(currentDevices.getOrNull(chosen))
            looking -> listOf(null) + currentDevices
            else -> currentDevices
        }
        val prefs = settings()
        val frame = camera.frameSettings
        val zone = SafeZone.fromPreference(prefs.getString(SettingsActivity.KEY_SAFE_ZONE, null))
        val picked = currentDevices.getOrNull(chosen)
        val previousPage = deck.page
        deck.haptics.quiet = audioEncoder.meter != null && !micMuted
        deck.render(
            DeckState(
                page = page,
                main = mainAction(obsPort.isOpen, connected, connecting || looking, currentDevices.isNotEmpty() || obsPort.lastComputer != null),
                mainEnabled = !obsPort.isOpen || connected || connecting || looking || picked == null || obsPort.canUse(picked),
                source = if (micOnlyMode) 2 else if (screenCaptureActive || screenConsentPending || shareWhenLive) 1 else 0,
                computers = shownComputers.map {
                    if (it == null) DeckComputer("", getString(R.string.status_looking), "", true)
                    else DeckComputer(it.sourceInstanceId, it.displayLabel, computerNote(it), obsPort.canUse(it))
                },
                computer = when {
                    connecting -> 0
                    looking -> shownComputers.indexOfFirst { it != null && it.sourceInstanceId == obsPort.lookingFor }.coerceAtLeast(0)
                    else -> chosen.coerceAtLeast(0)
                },
                computerNote = when {
                    connecting && obsStartupError != null -> "Trying again"
                    connecting -> statusDetail.text.toString().ifBlank { "Connecting" }
                    looking -> getString(R.string.status_looking)
                    picked != null -> computerNote(picked)
                    else -> ""
                },
                connected = connected,
                lostName = lostName.ifBlank { "OBS" },
                torch = torchOn,
                torchAvailable = !currentLens.isFrontFacing,
                flipAvailable = !screenCaptureActive && availableLenses.any { it.isFrontFacing } && availableLenses.any { it.isBackFacing },
                frameAvailable = camera.supportsFrameTransform,
                mirror = frame.mirror,
                rotation = frame.orientation.degrees?.let { "$it°" } ?: "Rotate",
                grid = prefs.getBoolean(SettingsActivity.KEY_FRAMING_GRID, false),
                center = prefs.getBoolean(SettingsActivity.KEY_CROSSHAIR, false),
                safeZone = if (zone == SafeZone.OFF) "Safe zone" else zone.label,
                stayOn = keepScreenOn,
                aeLock = camera.controlStateNow.aeLocked,
                aeLockAvailable = camera.controlCapabilitiesNow.aeLock,
                cameraOn = !micOnlyMode && !screenCaptureActive,
                muted = micMuted,
                rumbleCut = prefs.getBoolean(SettingsActivity.KEY_HIGH_PASS, false),
                limiter = prefs.getBoolean(SettingsActivity.KEY_LIMITER, false),
                input = if (page == DeckPage.Sound) microphoneLabel() else "",
            ),
        )
        if (page == DeckPage.Lost && previousPage != DeckPage.Lost) {
            deck.haptics.play(Haptics.Effect.Warn)
            window.decorView.announceForAccessibility(getString(R.string.deck_lost, lostName))
        }
        if (page == DeckPage.Live && previousPage != DeckPage.Live) refreshCameraParams()
        fadePreview(if (page == DeckPage.Lost) 0.2f else 1f)
        renderTopBar(page, connecting)
    }

    private fun computerNote(device: DiscoveredObsDevice): String {
        val route = if (device.isUsb) "over USB" else if (device.isHotspot) "over hotspot" else "over Wi-Fi"
        val slot = device.slotLabel.takeIf { it.isNotBlank() && it != device.displayLabel }
        return when {
            !obsPort.canUse(device) && advertisedReservationId != device.sourceInstanceId -> "${slotAvailabilityLabel(device, false)}, used by another phone"
            slot != null -> "$slot, $route"
            else -> route.replaceFirstChar { it.uppercase() }
        }
    }

    private fun renderTopBar(page: DeckPage, connecting: Boolean) {
        fun TextView.show(value: String) { if (!TextUtils.equals(text, value)) text = value }
        val live = liveSinceMs > 0L && page != DeckPage.Lost
        val ready = getString(R.string.status_ready)
        val looking = getString(R.string.status_looking)
        when (statusText.text.toString()) {
            ready, looking, getString(R.string.status_stopped), getString(R.string.status_reconnecting) ->
                statusText.show(when {
                    page == DeckPage.Lost -> getString(R.string.status_reconnecting)
                    !obsPort.isOpen && !live -> getString(R.string.status_stopped)
                    connecting || !obsPort.looking && currentDevices.isNotEmpty() -> ready
                    else -> looking
                })
            else -> if (page == DeckPage.Lost) statusText.show(getString(R.string.status_reconnecting))
        }
        liveTime.visibility = if (live) View.VISIBLE else View.GONE
        if (live) liveTime.show(DateUtils.formatElapsedTime((SystemClock.elapsedRealtime() - liveSinceMs) / 1000))
        val target = if (live || page == DeckPage.Lost) lostName else ""
        liveTarget.show(target)
        liveTarget.visibility = if (target.isEmpty()) View.GONE else View.VISIBLE

        val warning = statusTone == R.color.os_warning
        val square = if (page == DeckPage.Lost || warning) R.drawable.status_square_waiting else R.drawable.status_square_live
        statusDot.visibility = if (live || warning || page == DeckPage.Lost) View.VISIBLE else View.GONE
        if (statusDot.tag != square) { statusDot.setBackgroundResource(square); statusDot.tag = square }

        val detail = statusDetail.text.toString()
        val routine = detail.isBlank() || detail == getString(R.string.status_waiting) || detail in ROUTINE_DETAILS || !live && detail.endsWith(" Mbps") ||
            !live && detail.startsWith("Audio-only") || detail.startsWith("Holding ")
        val worthSaying = when {
            page == DeckPage.Lost -> false
            live -> audioSilencedBySystem || warning
            connecting -> obsStartupError != null
            !obsPort.isOpen && !live -> true
            else -> !routine
        }
        statusDetail.visibility = if (worthSaying) View.VISIBLE else View.GONE

        // The dial already says who is being looked for or connected to.
        val said = !live && page != DeckPage.Lost && obsStartupError == null &&
            (connecting && page != DeckPage.Live || statusText.text.toString() in setOf(ready, looking) || statusText.text.startsWith("Selected "))
        statusText.visibility = if (said) View.GONE else View.VISIBLE
        qualityChip.visibility = View.GONE
        btnHideHud.visibility = if (live && page.dial) View.VISIBLE else View.GONE
    }

    /** Drains the colour from the preview while OBS is away, so it can't be mistaken for live. */
    private fun fadePreview(saturation: Float) {
        if (previewSaturation == saturation) return
        val from = previewSaturation
        previewSaturation = saturation
        saturationAnimator?.cancel()
        val matrix = ColorMatrix()
        val paint = Paint()
        fun apply(value: Float) {
            if (value >= 1f) {
                cameraPreview.setLayerPaint(null)
                return
            }
            matrix.setSaturation(value)
            val light = 0.6f + 0.4f * value
            matrix.postConcat(ColorMatrix().apply { setScale(light, light, light, 1f) })
            paint.colorFilter = ColorMatrixColorFilter(matrix)
            cameraPreview.setLayerPaint(paint)
        }
        if (!DeckStyle.motion) { apply(saturation); return }
        saturationAnimator = ValueAnimator.ofFloat(from, saturation).apply {
            duration = 500L
            addUpdateListener { apply(it.animatedValue as Float) }
            start()
        }
    }

    /** Rebuilds the dials when another camera opens, and picks up changes made from OBS. */
    private fun refreshCameraParams() {
        val current = cameraParams
        if (current == null || !current.matches(camera)) {
            cameraParams = CameraParams(camera, streamConfig.fps, cameraWorker).also { deck.setParams(it.list) }
        } else if (!current.writtenRecently) {
            deck.syncParams()
        }
    }

    // ─────────────────────────── Mic-Only Mode (Background Service + OBS Control) ───────────────────────────

    private fun <T> runOnUiThreadSync(timeoutMs: Long = 2_500L, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        val box = AtomicReference<T?>()
        mainHandler.post {
            try {
                box.set(block())
            } finally {
                latch.countDown()
            }
        }
        return if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) box.get() else null
    }

    private data class MicOnlyPrecheck(
        val readyToPromote: Boolean,
        val immediateResult: MicOnlySwitchResult? = null,
    )

    /**
     * Synchronously validates, promotes/stops MicOnlyService, and commits an OBS-initiated
     * /mic-only switch so HTTP 200 is returned only after the profile actually applied.
     */
    private fun handleRemoteMicOnlySwitch(enabled: Boolean): MicOnlySwitchResult {
        if (enabled) {
            val precheck = runOnUiThreadSync(timeoutMs = 600L) {
                when {
                    micOnlyMode && MicOnlyService.isRunning ->
                        MicOnlyPrecheck(
                            readyToPromote = false,
                            immediateResult = MicOnlySwitchResult(applied = true, micOnly = true),
                        )
                    screenCaptureActive || screenConsentPending ->
                        MicOnlyPrecheck(
                            readyToPromote = false,
                            immediateResult = MicOnlySwitchResult(
                                applied = false,
                                micOnly = false,
                                error = "Stop screen sharing on phone before switching to Audio Only",
                            ),
                        )
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                        MicOnlyPrecheck(
                            readyToPromote = false,
                            immediateResult = MicOnlySwitchResult(
                                applied = false,
                                micOnly = false,
                                error = "Grant microphone permission on phone for Audio Only",
                            ),
                        )
                    !activityStarted && !MicOnlyService.isRunning ->
                        MicOnlyPrecheck(
                            readyToPromote = false,
                            immediateResult = MicOnlySwitchResult(
                                applied = false,
                                micOnly = false,
                                error = "Reopen OpenStream on phone to start Audio Only",
                                requiresForeground = true,
                            ),
                        )
                    else -> MicOnlyPrecheck(readyToPromote = true)
                }
            } ?: return MicOnlySwitchResult(
                applied = false,
                micOnly = micOnlyMode,
                error = "Phone UI did not respond in time",
            )
            if (!precheck.readyToPromote) {
                return precheck.immediateResult ?: MicOnlySwitchResult(
                    applied = false,
                    micOnly = micOnlyMode,
                    error = "Could not switch to Audio Only",
                )
            }

            // Confirm foreground-service promotion off the UI thread within OBS's 3.5s
            // /mic-only receive timeout so OBS and phone never diverge on timeout.
            val startResult = MicOnlyService.startAndConfirm(
                applicationContext,
                activeTargetName,
                timeoutMs = 1_200L,
            )
            if (!startResult.started) {
                MicOnlyService.stop(applicationContext)
                return MicOnlySwitchResult(
                    applied = false,
                    micOnly = false,
                    error = startResult.error ?: "Could not start background microphone service",
                    requiresForeground = !activityStarted,
                )
            }

            return runOnUiThreadSync(timeoutMs = 600L) {
                if (screenCaptureActive || screenConsentPending || reservedBy == null) {
                    MicOnlyService.stop(this)
                    MicOnlySwitchResult(
                        applied = false,
                        micOnly = false,
                        error = if (reservedBy == null) {
                            "OBS reservation expired before Audio Only started"
                        } else {
                            "Stop screen sharing on phone before switching to Audio Only"
                        },
                    )
                } else {
                    commitMicOnlyMode(enabled = true, fromObs = true)
                    MicOnlySwitchResult(applied = true, micOnly = true)
                }
            } ?: run {
                MicOnlyService.stop(applicationContext)
                MicOnlySwitchResult(
                    applied = false,
                    micOnly = micOnlyMode,
                    error = "Phone UI did not confirm Audio Only switch",
                )
            }
        } else {
            return runOnUiThreadSync(timeoutMs = 600L) {
                when {
                    !micOnlyMode -> MicOnlySwitchResult(applied = true, micOnly = false)
                    !activityStarted -> MicOnlySwitchResult(
                        applied = false,
                        micOnly = true,
                        error = "Reopen OpenStream on phone to restore camera",
                        requiresForeground = true,
                    )
                    checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ->
                        MicOnlySwitchResult(
                            applied = false,
                            micOnly = true,
                            error = "Grant camera permission on phone to restore video",
                        )
                    else -> {
                        commitMicOnlyMode(enabled = false, fromObs = true)
                        MicOnlySwitchResult(applied = true, micOnly = false)
                    }
                }
            } ?: MicOnlySwitchResult(
                applied = false,
                micOnly = micOnlyMode,
                error = "Phone UI did not respond in time",
            )
        }
    }

    private fun setMicOnlyMode(enabled: Boolean, fromObs: Boolean) {
        if (enabled == micOnlyMode) return
        if (enabled && (screenCaptureActive || screenConsentPending)) {
            if (!fromObs) showHudToast("Stop screen sharing before switching to Mic-Only", isWarn = true)
            return
        }
        if (enabled && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 100)
            showHudToast("Grant microphone permission for Mic-Only mode", isWarn = true)
            getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(SettingsActivity.KEY_MIC_ONLY_MODE, false)
                .apply()
            return
        }
        if (enabled && !activityStarted && !MicOnlyService.isRunning) {
            showHudToast("Reopen OpenStream to start Mic-Only mode", isWarn = true)
            return
        }
        if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }
        if (enabled) {
            // Confirm foreground-service promotion off the UI thread BEFORE tearing down
            // camera/video transport so a rejected start never interrupts an active stream.
            val appCtx = applicationContext
            val targetSnapshot = activeTargetName
            Thread({
                val startResult = MicOnlyService.startAndConfirm(appCtx, targetSnapshot)
                mainHandler.post {
                    if (isDestroyed || isFinishing) {
                        if (startResult.started && !micOnlyMode) MicOnlyService.stop(appCtx)
                        return@post
                    }
                    if (!startResult.started) {
                        getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
                            .putBoolean(SettingsActivity.KEY_MIC_ONLY_MODE, false)
                            .apply()
                        showHudToast(
                            startResult.error ?: "Could not start background mic service",
                            isWarn = true,
                        )
                        return@post
                    }
                    if (screenCaptureActive || screenConsentPending || !activityStarted) {
                        MicOnlyService.stop(appCtx)
                        getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
                            .putBoolean(SettingsActivity.KEY_MIC_ONLY_MODE, false)
                            .apply()
                        return@post
                    }
                    if (!micOnlyMode) {
                        commitMicOnlyMode(enabled = true, fromObs = fromObs)
                    }
                }
            }, "OpenStreamMicOnlyPromote").apply { isDaemon = true; start() }
            return
        }
        commitMicOnlyMode(false, fromObs)
    }

    private fun commitMicOnlyMode(enabled: Boolean, fromObs: Boolean) {
        val wasConnected = phoneConnected
        micOnlyMode = enabled
        shareWhenLive = false
        // The stream restarts with a new layout. That is not a lost connection.
        if (wasConnected) renegotiatingUntilMs = SystemClock.elapsedRealtime() + RENEGOTIATE_MS
        audioSilencedBySystem = false
        getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(SettingsActivity.KEY_MIC_ONLY_MODE, enabled)
            .apply()
        streamClient.setAudioOnly(enabled)
        if (enabled) {
            if (torchOn) {
                torchOn = false
                setTorchUi(false)
            }
            camera.stop()
            encoder.stop()
            MicOnlyService.updateNotification(this, activeTargetName)
            micOnlyOverlay.alpha = 0f
            micOnlyOverlay.visibility = View.VISIBLE
            micOnlyOverlay.animate().alpha(1f).setDuration(220L).start()
            updateMicOnlySubtitle()
            if (wasConnected) {
                // Renegotiate the SRT program so OBS receives a clean audio-only MPEG-TS PMT
                // with PCR on the audio PID while preserving the active reservation.
                firstMediaFrameSent = false
                phoneConnected = false
                Thread({ runCatching { streamClient.disconnect() } }, "OpenStreamMicOnlyRenegotiate")
                    .apply { isDaemon = true; start() }
            } else if (!phoneServerRunning) {
                startPhoneServerIfAllowed()
            }
            // The page itself already says that sound keeps going.
            if (fromObs) showHudToast("OBS switched this phone to mic only")
        } else {
            MicOnlyService.stop(this)
            micOnlyOverlay.animate().alpha(0f).setDuration(180L)
                .withEndAction { if (!micOnlyMode) micOnlyOverlay.visibility = View.GONE }.start()
            startPreviewIfAllowed()
            if (wasConnected) {
                // Renegotiate SRT so OBS probes the restored Video + Audio program cleanly.
                firstMediaFrameSent = false
                phoneConnected = false
                Thread({ runCatching { streamClient.disconnect() } }, "OpenStreamVideoRenegotiate")
                    .apply { isDaemon = true; start() }
            } else if (!phoneServerRunning) {
                startPhoneServerIfAllowed()
            }
            showHudToast(if (fromObs) "OBS turned the camera back on" else "The camera is back on")
        }
        renderMicOnlyUi()
        renderQualityChip()
        renderDisconnectVisibility()
    }

    private fun rollbackMicOnlyPromotionFailure(reason: String) {
        if (!micOnlyMode) return
        micOnlyMode = false
        getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(SettingsActivity.KEY_MIC_ONLY_MODE, false)
            .apply()
        streamClient.setAudioOnly(false)
        micOnlyOverlay.visibility = View.GONE
        renderMicOnlyUi()
        renderQualityChip()
        renderDisconnectVisibility()
        startPreviewIfAllowed()
        showHudToast(reason, isWarn = true)
    }

    private fun disconnectFromMicOnlyNotification() {
        if (micOnlyMode) {
            micOnlyMode = false
            getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(SettingsActivity.KEY_MIC_ONLY_MODE, false)
                .apply()
            streamClient.setAudioOnly(false)
            micOnlyOverlay.visibility = View.GONE
            renderMicOnlyUi()
            renderQualityChip()
        }
        MicOnlyService.stop(this)
        closeObsPort()
        if (activityStarted) startPreviewIfAllowed() else stopHiddenServices()
    }

    private fun updateMicOnlySubtitle() {
        if (!::micOnlySubtitle.isInitialized) return
        val notificationsBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        val next = when {
            audioSilencedBySystem ->
                "Microphone silenced by Android privacy switch or another app"
            notificationsBlocked ->
                "The camera is off. Allow notifications to end the stream while the screen is locked."
            else -> getString(R.string.mic_only_note)
        }
        if (!TextUtils.equals(micOnlySubtitle.text, next)) micOnlySubtitle.text = next
    }

    private fun renderMicOnlyUi() = refreshDeck()

    private fun flipFrontBackCamera() {
        if (micOnlyMode || screenCaptureActive) return
        val target = if (currentLens.isFrontFacing) {
            lastBackLens.takeIf { it in availableLenses }
                ?: availableLenses.firstOrNull { it.isBackFacing }
        } else {
            lastBackLens = currentLens
            availableLenses.firstOrNull { it.isFrontFacing }
        } ?: return
        selectLens(target)
    }

    private fun showHudToast(message: String, isWarn: Boolean = false) {
        if (message.isBlank()) return
        hudToastHideRunnable?.let(mainHandler::removeCallbacks)
        hudToast.text = message
        hudToast.setTextColor(getColor(if (isWarn) R.color.deck_reconnect else R.color.os_text_primary))
        if (isWarn) deck.haptics.play(Haptics.Effect.Edge)
        val slideOffset = -6f * resources.displayMetrics.density
        // A status explanation may already be using the space right under the top bar.
        val rest = if (statusDetail.visibility == View.VISIBLE) statusDetail.height + 8f * resources.displayMetrics.density else 0f
        hudToast.animate().cancel()
        if (hudToast.visibility != View.VISIBLE) {
            hudToast.alpha = 0f
            hudToast.translationY = rest + slideOffset
            hudToast.visibility = View.VISIBLE
        }
        hudToast.animate()
            .alpha(1f)
            .translationY(rest)
            .setDuration(200L)
            .setInterpolator(PathInterpolator(0.16f, 1f, 0.3f, 1f))
            .start()
        val hide = Runnable {
            hudToast.animate().alpha(0f).setDuration(160L)
                .withEndAction { hudToast.visibility = View.GONE }.start()
        }
        hudToastHideRunnable = hide
        mainHandler.postDelayed(hide, if (isWarn) 5_500L else 3_500L)
    }

    private fun showScreenShareUnavailable() {
        val pending = reservationState.pendingSelection
        val confirmed = reservationState.confirmedReservation
        val message = when {
            streamConfig.requiresUsb ->
                "Screen sharing requires a standard SDR profile. Choose one in Settings, then connect from OBS."
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ->
                "Allow camera access in Android Settings so OpenStream can start an OBS session."
            IrlStreamService.isLive ->
                "Stop IRL Live before connecting to OBS."
            !obsPort.isOpen -> closedStatus()
            !controlServer.isListening ->
                "The OBS control server isn’t ready. Close any other OpenStream build running on this phone and try again."
            obsStartupError != null -> obsStartupError
            pending != null ->
                "Waiting for ${pending.slotLabel.ifBlank { "OBS" }} to respond. In OBS, open Docks → OpenStream Camera Control and select this phone."
            confirmed != null ->
                "OBS accepted ${confirmed.slotLabel.ifBlank { "the source" }}, but video hasn’t started. Check the OpenStream Camera Control dock in OBS."
            else ->
                "Connect this phone from OBS first: open Docks → OpenStream Camera Control in OBS, add an OpenStream source, and select this phone."
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Screen sharing unavailable")
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show().dress()
    }

    private val encodedMediaSink: dev.openstream.app.stream.EncodedMediaSink
        get() = streamClient

    private fun loadSavedStreamConfig(): StreamConfig {
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
        val saved = prefs.getString(SettingsActivity.KEY_VIDEO_QUALITY, null)
        val base = if (saved == null) StreamConfig.Default1080p30 else StreamConfig.forQuality(VideoQuality.fromPreference(saved))
        val savedLatency = prefs.getInt(SettingsActivity.KEY_LATENCY, ConnectionTarget.DEFAULT_LATENCY_MS)
        val hasCustomLatency = prefs.getBoolean(
            SettingsActivity.KEY_LATENCY_CUSTOM,
            savedLatency != ConnectionTarget.DEFAULT_LATENCY_MS,
        )
        val effectiveLatency = if (hasCustomLatency) {
            savedLatency.coerceIn(StreamConfig.MIN_LATENCY_MS, StreamConfig.MAX_LATENCY_MS)
        } else {
            base.latencyMs
        }
        return base.copy(latencyMs = effectiveLatency)
    }

    private val thermalSafety = ThermalSafety()
    @Volatile private var safetyStatus: SafetyStatus? = null
    private var nextHeadroomMs = 0L
    private var headroom: Float? = null
    private val safetyTicker = object : Runnable {
        override fun run() {
            if (adaptationWorker.isShutdown || (!activityStarted && !isLiveSessionActive())) return
            val now = android.os.SystemClock.elapsedRealtime()
            val power = getSystemService(PowerManager::class.java)
            val status = runCatching { power?.currentThermalStatus }.getOrNull()
            // Android rate limits headroom reads. Unsupported devices return NaN.
            if (Build.VERSION.SDK_INT >= 30 && now >= nextHeadroomMs) {
                headroom = runCatching { power?.getThermalHeadroom(0) }.getOrNull()?.takeIf { it.isFinite() }
                nextHeadroomMs = now + 12_000
            }
            val battery = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?.takeUnless { it == Int.MIN_VALUE }?.div(10.0)
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val percent = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                ?.takeIf { scale > 0 && it in 0..scale }?.let { (100L * it / scale).toInt() }
            val charging = when (battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> true
                BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
                else -> null
            }
            val tier = thermalSafety.sample(status, temp, headroom, now)
            val enabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(SettingsActivity.KEY_SAFETY, true)
            val live = enabled && isLiveSessionActive()
            // The black overlay would obscure MediaProjection's outgoing video.
            val canDim = live && !screenCaptureActive && !screenConsentPending
            if (thermalSafety.updateDim(canDim, displayOff) != displayOff) toggleDisplayOff()
            val dimmed = thermalSafety.autoDimmed
            val shared = controlServer.bitrateLimitBps?.takeIf {
                it < activeStreamBitrate && !micOnlyMode && !streamConfig.requiresUsb && isLiveSessionActive()
            }
            val cap = listOfNotNull(thermalSafety.bitrateCap(activeStreamBitrate, live && !micOnlyMode), shared).minOrNull()
            val video = encoder
            adaptationWorker.execute {
                val rejected = !video.setSafetyCap(cap)
                val snapshot = SafetyStatus(status, headroom, temp, percent, charging, tier, enabled,
                    dimmed, video.safetyCap, rejected)
                mainHandler.post {
                    if (video === encoder && !isDestroyed) {
                        safetyStatus = snapshot
                        renderSafety(snapshot)
                    }
                }
            }
            mainHandler.postDelayed(this, 2_000)
        }
    }

    private fun renderSafety(state: SafetyStatus) {
        val badge = findViewById<TextView>(R.id.safetyBadge)
        val hidden = (displayOff && !state.autoDimmed) || (state.tier == ThermalTier.NOMINAL && !state.capRejected)
        if (hidden) { if (badge.visibility != View.GONE) badge.visibility = View.GONE; return }
        if (badge.visibility != View.VISIBLE) badge.visibility = View.VISIBLE
        badge.setTextColor(when (state.tier) {
            ThermalTier.NOMINAL -> getColor(R.color.os_success)
            ThermalTier.WARM -> getColor(R.color.os_warning)
            ThermalTier.HOT -> getColor(R.color.os_live_red)
            ThermalTier.CRITICAL -> 0xffff5252.toInt()
        })
        val next = buildList {
            add(state.tier.name)
            state.batteryTemperatureC?.let { add("$it°C") }
            state.batteryPercent?.let { add("$it%") }
            state.charging?.let { add(if (it) "Charging" else "On battery") }
            if (!state.enabled) add("Automation off")
            if (state.autoDimmed) add("Dimmed · tap to wake")
            if (state.capRejected) add("Bitrate change failed")
            else state.bitrateCapBps?.let { add("Limit ${it / 1000} kbps") }
            state.warning?.let { add(it) }
        }.joinToString(" · ")
        if (!TextUtils.equals(badge.text, next)) badge.text = next
    }

    // The advertiser can outlive this activity, so it must not hold a reference to it.
    private fun createPhoneAdvertiser(
        prefs: SharedPreferences = applicationContext.getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE),
        obsPort: ObsPort = this.obsPort,
    ): PhoneDiscoveryAdvertiser = PhoneDiscoveryAdvertiser(
        context = applicationContext,
        openProvider = { obsPort.isOpen },
        portIdProvider = { obsPort.id },
        config = streamConfig,
        port = currentPort,
        busyProvider = {
            activeUiInstance?.isPhoneBusy()
                ?: MicOnlyService.peekRetainedSession()?.let { it.reservationState.isBusy(it.phoneConnected) }
                ?: false
        },
        reservedByProvider = {
            activeUiInstance?.advertisedReservationId
                ?: MicOnlyService.peekRetainedSession()?.reservationState?.advertisedSourceInstanceId
        },
        selectedObsHostProvider = {
            activeUiInstance?.selectedObsHost
                ?: MicOnlyService.peekRetainedSession()?.selectedObsHost
        },
        knownObsHostsProvider = {
            val typed = prefs.getString(SettingsActivity.KEY_COMPUTER_ADDRESS, null)
            val heard = activeUiInstance?.takeIf { it.obsDiscoveryClientReady }?.obsDiscoveryClient?.knownHosts()
            listOfNotNull(typed) + heard.orEmpty()
        },
        controlReadyProvider = {
            activeUiInstance?.controlServer?.isListening
                ?: MicOnlyService.peekRetainedSession()?.controlServer?.isListening
                ?: false
        },
    )

    private fun createAudioEncoder(): MediaCodecAudioEncoder {
        val capturedClient = streamClient
        return MediaCodecAudioEncoder(
            context = applicationContext,
            sampleRate = streamConfig.audioSampleRate,
            channelCount = streamConfig.audioChannelCount,
            bitrate = streamConfig.audioBitrate,
            onSilenceStateChanged = { silenced ->
                activeUiInstance?.let { ui ->
                    ui.audioSilencedBySystem = silenced
                    ui.mainHandler.post {
                        ui.updateMicOnlySubtitle()
                        if (silenced && ui.isLiveSessionActive()) {
                            ui.statusDetail.text = "Microphone silenced by Android privacy switch or another app"
                        }
                    }
                }
            },
            onEncodedAccessUnit = { accessUnit ->
                val result = capturedClient.sendAudioAccessUnit(accessUnit)
                if (result.sent && (accessUnit.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    activeUiInstance?.let { ui ->
                        if (ui.micOnlyMode && !ui.firstMediaFrameSent && ui.phoneConnected) {
                            ui.firstMediaFrameSent = true
                            ui.mainHandler.post {
                                if (ui.phoneConnected && ui.micOnlyMode) {
                                    ui.showLiveState(ui.activeTargetName ?: "OBS")
                                    ui.mainHandler.removeCallbacks(ui.statsTicker)
                                    ui.mainHandler.post(ui.statsTicker)
                                }
                            }
                        }
                    }
                }
                if (result.recoveryRequired &&
                    capturedClient.isCurrentSessionGeneration(result.sessionGeneration)
                ) {
                    val ui = activeUiInstance
                    if (ui != null) {
                        ui.handleMediaTransportFailure(result.sessionGeneration)
                    } else {
                        MicOnlyService.peekRetainedSession()?.phoneConnected = false
                    }
                }
            },
        ).also { it.muted = micMuted }
    }

    private fun createCameraController(): Camera2Controller = Camera2Controller(
        context = applicationContext,
        previewSurfaceProvider = { hiddenPreview?.surface ?: checkNotNull(previewSurface) },
        preparePreviewBuffer = { previewTexture?.let(::restorePreviewBuffer) },
        isScreenCaptureActive = { screenCaptureActive },
        lensProvider = { currentLens },
        targetFps = streamConfig.fps,
    ).apply {
        cameraTransformsAvailable = !streamConfig.hdr
        onFrameSettingsChanged = {
            mainHandler.post {
                adjustPreviewAspectRatio()
                refreshDeck()
            }
            syncLiveOrientationOutput()
        }
        // Feature #7: Feed hardware face detections into MediaCodec API 35+ ROI QP priority.
        onHeroFaceDetected = { face ->
            encoder.setHeroFaceRoi(face)
        }
        onStreamingStarted = {
            mainHandler.post {
                if (phoneConnected && phoneServerRunning) {
                    acquireStreamLocks()
                    if (firstMediaFrameSent) {
                        showLiveState(activeTargetName ?: "OBS")
                    } else {
                        statusText.text = "Waiting for frames…"
                        statusText.setTextColor(getColor(R.color.os_text_primary))
                        setStatusDotColor(R.color.os_warning)
                    }
                    mainHandler.removeCallbacks(statsTicker)
                    mainHandler.removeCallbacks(abrTicker)
                    mainHandler.post(statsTicker)
                    mainHandler.post(abrTicker)
                }
            }
        }
        onStreamingFailure = { message ->
            streamClient.disconnect()
            phoneConnected = false
            highRoute = null
            highModeError = message
            mainHandler.post {
                stopStream(updateStatus = false)
                statusText.text = "Camera session failed"
                statusDetail.text = "$message. Stop and select an SDR profile to retry."
            }
        }
        onPreviewFailure = { message ->
            mainHandler.post {
                if (!phoneConnected && activeTargetName == null) {
                    statusDetail.text = message
                }
            }
        }
    }

    private fun applyStreamConfig(next: StreamConfig) {
        if (next == streamConfig) return
        stopStream(updateStatus = false)
        stopPhoneServer(clearReservation = true, updateStatus = false)
        phoneAdvertiser.stop()
        camera.stop()
        encoder.stop()
        audioEncoder.stop()
        synchronized(this) {
            streamConfig = next
            activeStreamBitrate = next.bitrate
            lastLearnedBitrate = null
            highRoute = null
            pendingHighRoute = null
            highModeError = null
            streamClient.requiredLocalAddress = null
            streamClient.requiredInterfaceName = null
            streamClient.requiredPeerAddress = null
        }
        phoneAdvertiser = createPhoneAdvertiser()
        encoder = createVideoEncoder(activeStreamBitrate)
        audioEncoder = createAudioEncoder()
        camera = createCameraController()
        renderQualityChip()
        if (activityStarted && lifecycleStartGate.canStart() && !blockedByIrlLive()) {
            phoneAdvertiser.start()
            initializeLenses()
            startPreviewIfAllowed()
            startPhoneServerIfAllowed()
        }
    }

    private fun createVideoEncoder(bitrate: Int): MediaCodecVideoEncoder {
        val effectivePreference = if (forceAvcForPeer &&
            streamConfig.codecPreference == dev.openstream.app.encoder.CodecPreference.HevcSdr
        ) {
            dev.openstream.app.encoder.CodecPreference.ForceAvc
        } else {
            streamConfig.codecPreference
        }
        return MediaCodecVideoEncoder(
            preference = effectivePreference,
            width = streamConfig.width,
            height = streamConfig.height,
            fps = streamConfig.fps,
            bitrate = bitrate,
            keyframeIntervalSeconds = streamConfig.keyframeIntervalSeconds,
            onEncodedAccessUnit = { accessUnit ->
                val result = encodedMediaSink.sendVideoAccessUnit(accessUnit)
                if (result.sent && (accessUnit.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && !firstMediaFrameSent) {
                    firstMediaFrameSent = true
                    mainHandler.post {
                        if (phoneConnected && !micOnlyMode) {
                            showLiveState(activeTargetName ?: "OBS")
                            mainHandler.removeCallbacks(statsTicker)
                            mainHandler.post(statsTicker)
                        }
                    }
                }
                if (result.requestKeyframe) {
                    // Encoder delivery holds deliveryLock. Never take the
                    // lifecycle lock synchronously from this callback.
                    try {
                        adaptationWorker.execute {
                            val sample = streamClient.telemetry() ?: return@execute
                            if (sample.sessionGeneration == result.sessionGeneration && sample.needsKeyframe) {
                                requestKeyframeThrottled(result.sessionGeneration)
                            }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        // Activity teardown shut down the worker.
                    }
                }
                if (result.recoveryRequired &&
                    streamClient.isCurrentSessionGeneration(result.sessionGeneration)
                ) {
                    handleMediaTransportFailure(result.sessionGeneration)
                }
            },
        )
    }

    /** Unified IDR recovery gate shared by OBS /keyframe (PLI) and native ABR/shedding. */
    private fun requestKeyframeThrottled(sessionGeneration: Long? = null): Boolean = synchronized(callerLifecycleLock) {
        if (sessionGeneration != null && !streamClient.isCurrentSessionGeneration(sessionGeneration)) {
            return@synchronized false
        }
        if (!phoneConnected && activeTargetName == null) return@synchronized false
        val nowNs = System.nanoTime()
        if (lastUnifiedKeyframeNs != 0L && nowNs - lastUnifiedKeyframeNs < UNIFIED_KEYFRAME_COOLDOWN_NS) {
            return@synchronized true
        }
        val ok = encoder.requestKeyframe()
        if (ok) lastUnifiedKeyframeNs = nowNs
        ok
    }

    private fun handleMediaTransportFailure(sessionGeneration: Long) {
        if (!streamClient.isCurrentSessionGeneration(sessionGeneration)) return
        mainHandler.post {
            // A replacement connect/listen may win the race between the encoder
            // callback and this UI task. Never let the old failure tear it down.
            if (!streamClient.isCurrentSessionGeneration(sessionGeneration)) return@post
            phoneConnected = false
            if (phoneServerRunning) {
                if (activeTargetName != null) {
                    statusText.text = "Connection lost"
                    statusText.setTextColor(getColor(R.color.os_warning))
                    setStatusDotColor(R.color.os_warning)
                    statusDetail.text = "Waiting for OBS to reconnect"
                }
                return@post
            }
            if (activeTargetName == null && callerConnectThread == null) return@post
            stopStream(updateStatus = false)
            startPreviewIfAllowed()
            startPhoneServerIfAllowed()
            statusText.text = "Connection lost"
            statusText.setTextColor(getColor(R.color.os_warning))
            setStatusDotColor(R.color.os_warning)
            statusDetail.text = getString(R.string.status_waiting)
        }
    }

    private fun useStreamBitrate(bitrateMbps: Int?) {
        // OBS sends its default 12 Mbps in every /reserve; treat it strictly as an
        // upper ceiling so LowBandwidth (2.5 Mbps), UltraLow (1 Mbps), and DataSaver
        // (5 Mbps) profiles are NEVER inflated above their configured profile bitrate.
        val requestedBps = bitrateMbps
            ?.coerceIn(StreamConfig.MIN_BITRATE_MBPS, StreamConfig.MAX_BITRATE_MBPS)
            ?.times(1_000_000)
        val nextBitrate = if (streamConfig.requiresUsb) {
            streamConfig.bitrate
        } else {
            minOf(streamConfig.bitrate, requestedBps ?: streamConfig.bitrate)
        }
        var restartPendingListener = false
        synchronized(callerLifecycleLock) {
            if (activeStreamBitrate == nextBitrate) return
            val prevMime = encoder.resolvedCodecMime()
            activeStreamBitrate = nextBitrate
            if (activeTargetName == null) {
                encoder.stop()
                encoder = createVideoEncoder(activeStreamBitrate)
                val nextMime = encoder.resolvedCodecMime()
                restartPendingListener = phoneServerRunning && !phoneConnected && nextMime != prevMime
            } else {
                encoder.setBitrate(activeStreamBitrate)
            }
        }
        if (restartPendingListener) {
            streamClient.disconnect()
        }
    }

    private fun setupGestureDetector() {
        val focusIndicator = findViewById<View>(R.id.focusIndicator)
        var pinchHandled = false
        scaleGestureDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                pinchHandled = true
                scheduleLiveAutoHideIfEligible()
                return true
            }
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val newZoom = camera.scaleZoom(detector.scaleFactor)
                showZoomLabel(newZoom)
                deck.syncParams()
                return true
            }
        })

        val flingThresholdPxPerSec = 1_200f * resources.displayMetrics.density
        val viewfinderGestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean = true

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float,
            ): Boolean {
                if (pinchHandled || e1 == null) return false
                val dx = kotlin.math.abs(e2.x - e1.x)
                val dy = e2.y - e1.y
                if (kotlin.math.abs(dy) <= 2f * dx) return false
                if (controlsVisible && velocityY > flingThresholdPxPerSec) {
                    hidePreviewControls()
                    return true
                }
                if (!controlsVisible && velocityY < -flingThresholdPxPerSec) {
                    showPreviewControls()
                    return true
                }
                return false
            }

            override fun onSingleTapUp(event: MotionEvent): Boolean {
                if (pinchHandled) return true
                // Rule 1: If HUD is hidden, first tap ONLY shows the HUD (no refocus).
                if (!controlsVisible) {
                    showPreviewControls()
                    return true
                }
                // Rule 2: Tap in letterbox band (outside preview rect) or when focus unavailable -> hide HUD.
                val inPreview = event.x >= cameraPreview.left && event.x <= cameraPreview.right &&
                    event.y >= cameraPreview.top && event.y <= cameraPreview.bottom
                if (!inPreview || previewPaused.visibility == View.VISIBLE || screenCaptureActive || !::camera.isInitialized) {
                    hidePreviewControls()
                    return true
                }
                // Rule 3: Tap inside preview -> focus ONLY (never toggles HUD).
                val localX = event.x - cameraPreview.left
                val localY = event.y - cameraPreview.top
                val accepted = camera.focusAtPreview(
                    localX / cameraPreview.width.coerceAtLeast(1),
                    localY / cameraPreview.height.coerceAtLeast(1),
                    previewBufferSize?.let { it.width.toFloat() / it.height } ?: 16f / 9f,
                )
                if (accepted) {
                    focusIndicator.animate().cancel()
                    focusIndicator.backgroundTintList = getColorStateList(R.color.os_text_primary)
                    deck.haptics.play(Haptics.Effect.Press)
                    focusIndicator.x = event.x - focusIndicator.width / 2f
                    focusIndicator.y = event.y - focusIndicator.height / 2f
                    focusIndicator.scaleX = 1.42f
                    focusIndicator.scaleY = 1.42f
                    focusIndicator.alpha = 0f
                    focusIndicator.visibility = View.VISIBLE
                    focusIndicator.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(190L)
                        .setInterpolator(OvershootInterpolator(1.3f))
                        .withEndAction {
                            deck.haptics.play(Haptics.Effect.Step)
                            focusIndicator.animate()
                                .alpha(0f)
                                .setStartDelay(560L)
                                .setDuration(240L)
                                .setInterpolator(DecelerateInterpolator())
                                .withEndAction { focusIndicator.visibility = View.INVISIBLE }
                                .start()
                        }
                        .start()
                    scheduleLiveAutoHideIfEligible()
                } else {
                    showHudToast("This camera can’t focus by tapping")
                }
                return true
            }
        }).apply {
            setIsLongpressEnabled(false)
        }

        gestureLayer.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                pinchHandled = false
            }
            if (event.pointerCount >= 2) {
                pinchHandled = true
            }
            scaleGestureDetector.onTouchEvent(event)
            if (!scaleGestureDetector.isInProgress) {
                viewfinderGestures.onTouchEvent(event)
            }
            true
        }
    }

    private fun isLiveSessionActive(): Boolean = phoneConnected || activeTargetName != null

    private fun cancelLiveAutoHide() {
        mainHandler.removeCallbacks(autoHideHudRunnable)
    }

    private fun scheduleLiveAutoHideIfEligible() {
        cancelLiveAutoHide()
        if (!isLiveSessionActive() || !controlsVisible) return
        val a11y = getSystemService(AccessibilityManager::class.java)
        if (a11y?.isTouchExplorationEnabled == true) return
        val timeoutMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && a11y != null) {
            a11y.getRecommendedTimeoutMillis(
                LIVE_AUTO_HIDE_MS.toInt(),
                AccessibilityManager.FLAG_CONTENT_ICONS or AccessibilityManager.FLAG_CONTENT_CONTROLS,
            ).toLong().coerceAtLeast(LIVE_AUTO_HIDE_MS)
        } else {
            LIVE_AUTO_HIDE_MS
        }
        mainHandler.postDelayed(autoHideHudRunnable, timeoutMs)
    }

    private val heldSideways
        get() = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    private fun setSystemBarsVisible(visible: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = window.insetsController ?: return
            controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (visible) {
                controller.show(WindowInsets.Type.navigationBars())
                // Sideways the clock would sit on the picture and the icons on the dial.
                if (heldSideways) controller.hide(WindowInsets.Type.statusBars()) else controller.show(WindowInsets.Type.statusBars())
            } else {
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (visible) {
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    if (heldSideways) View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY else 0
            } else {
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            }
        }
    }

    private fun hidePreviewControls() {
        cancelLiveAutoHide()
        if (sheet == DeckSheet.Tools || sheet == DeckSheet.View || sheet == DeckSheet.Sound) {
            openSheet(DeckSheet.None)
            return
        }
        // Only the dial leaves something to grab. The other pages are the content themselves.
        if (!controlsVisible || !deck.page.dial) return
        controlsVisible = false
        deck.setTucked(true)
        turnHideArrow()
        setSystemBarsVisible(false)
    }

    private fun showPreviewControls() {
        cancelLiveAutoHide()
        if (!controlsVisible) {
            controlsVisible = true
            setSystemBarsVisible(true)
        }
        deck.setTucked(false)
        turnHideArrow()
        scheduleLiveAutoHideIfEligible()
    }

    private fun turnHideArrow() {
        btnHideHud.contentDescription = getString(if (controlsVisible) R.string.deck_hide else R.string.deck_show)
        btnHideHud.animate().rotation(if (controlsVisible) 0f else 180f).setDuration(DeckStyle.MOVE_MS)
            .setInterpolator(DeckStyle.ease).start()
    }

    // ─────────────────────────── Lens switching ───────────────────────────

    private fun initializeLenses() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        availableLenses = camera.availableLenses()
        if (currentLens !in availableLenses) {
            currentLens = availableLenses.firstOrNull { it.isBackFacing } ?: availableLenses.first()
        }
        buildLensButtons()
    }

    private fun buildLensButtons() {
        if (currentLens.isBackFacing) lastBackLens = currentLens
        refreshDeck()
    }

    /** Tapping Zoom again jumps to the next lens, then back to the widest. */
    private fun nextLens() {
        val lenses = availableLenses.filter { it.isBackFacing == currentLens.isBackFacing }
        if (lenses.size < 2) {
            val zoom = camera.zoomRatioNow
            cameraWorker.execute { camera.setZoom(if (zoom < 1.95f) 2f else 1f) }
            return
        }
        val zoom = camera.zoomRatioNow
        val at = lenses.indices.minByOrNull { i ->
            // Separate cameras all report their own 1×, so match those by identity.
            if (lenses[i].cameraId != currentLens.cameraId) Float.MAX_VALUE else kotlin.math.abs(lenses[i].zoomRatio - zoom)
        } ?: 0
        val next = lenses[(at + 1) % lenses.size]
        // selectLens ignores the lens it already chose, but the dial may have moved away from it.
        if (next == currentLens) cameraWorker.execute { camera.setZoom(next.zoomRatio) } else selectLens(next)
    }

    private fun selectLens(lens: CameraLens) {
        if (screenCaptureActive || screenConsentPending) return
        if (lens == currentLens) return
        // switchLens reopens the camera, which would evict a live IRL stream.
        if (IrlStreamService.isLive) return
        if (streamConfig.requiresUsb && (phoneConnected || activeTargetName != null)) {
            statusDetail.text = "Stop the USB stream before changing camera"
            return
        }
        if (camera.canSwitchLensInSession(lens)) {
            camera.switchLens(lens)
            currentLens = lens
            buildLensButtons()
            return
        }
        // Turn off torch when switching cameras
        if (torchOn) {
            torchOn = false
            setTorchUi(false)
        }
        val wasStreaming = activeTargetName != null
        // Stop the encoder before switching cameras to avoid surface conflicts
        if (wasStreaming) {
            synchronized(callerLifecycleLock) {
                camera.stopStreaming()
                releaseDynamicScalerLocked()
                encoder.stop()
            }
        }
        currentLens = lens
        configurePreviewBuffer()
        runCatching { camera.switchLens(lens) }.onFailure { error ->
            Log.e("OpenStream", "Lens switch failed", error)
            statusDetail.text = "Couldn’t open ${lens.displayName}. Try another lens."
        }
        // If we were streaming, re-create the encoder and re-attach after the camera settles.
        // MediaCodecList probing is heavy; never run encoder.start() on the UI thread.
        if (wasStreaming) {
            cancelLensRestart()
            val restart = Runnable {
                lensRestartRunnable = null
                if ((!activityStarted && !hiddenLive) || activeTargetName == null) return@Runnable
                Thread({
                    val result = runCatching {
                        // Single-flight with caller/listener paths via callerLifecycleLock.
                        synchronized(callerLifecycleLock) {
                            adaptiveSession = -1L
                            startCameraAndEncoderLocked(startAudio = false)
                        }
                    }
                    result.onFailure { e ->
                        Log.e("OpenStream", "Failed to restart encoder after lens switch", e)
                        mainHandler.post {
                            statusText.text = "Video couldn’t restart"
                            statusDetail.text = "Try another lens or choose a lower video quality in Settings."
                        }
                    }
                }, "OpenStreamLensRestart").apply { isDaemon = true; start() }
            }
            lensRestartRunnable = restart
            mainHandler.postDelayed(restart, LENS_RESTART_DELAY_MS)
        }
        buildLensButtons()
    }

    private fun cancelLensRestart() {
        lensRestartRunnable?.let(mainHandler::removeCallbacks)
        lensRestartRunnable = null
    }

    // ─────────────────────────── Keep screen on ───────────────────────────

    private fun toggleKeepScreenOn() {
        keepScreenOn = !keepScreenOn
        if (keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        refreshDeck()
    }

    // ─────────────────────────── Torch ───────────────────────────

    private fun toggleTorch() {
        // Only works on back-facing cameras
        if (currentLens.isFrontFacing) return
        torchOn = !torchOn
        camera.setTorch(torchOn)
        setTorchUi(torchOn)
    }

    private fun setTorchUi(enabled: Boolean) {
        torchOn = enabled
        refreshDeck()
    }

    // ─────────────────────────── Zoom ───────────────────────────

    private fun showZoomLabel(zoom: Float) {
        // The dial already shows the value while it is on Zoom.
        if (deck.page == DeckPage.Live && controlsVisible) return
        zoomLabel.text = DialScales.zoomLabel(zoom)
        if (zoomLabel.visibility != View.VISIBLE) {
            zoomLabel.alpha = 0f
            zoomLabel.scaleX = 0.88f
            zoomLabel.scaleY = 0.88f
            zoomLabel.visibility = View.VISIBLE
            zoomLabel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L)
                .setInterpolator(OvershootInterpolator(1.3f)).start()
        } else {
            zoomLabel.animate().cancel()
            zoomLabel.alpha = 1f
            zoomLabel.scaleX = 1f
            zoomLabel.scaleY = 1f
        }

        // Auto-hide after 1.5s
        zoomHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val hideRunnable = Runnable {
            zoomLabel.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(180L)
                .withEndAction { zoomLabel.visibility = View.GONE }.start()
        }
        zoomHideRunnable = hideRunnable
        mainHandler.postDelayed(hideRunnable, 1_500)
    }

    // ─────────────────────────── Connection ───────────────────────────

    private fun renderQualityChip() {
        if (!::qualityChip.isInitialized) return
        if (micOnlyMode) {
            qualityChip.text = getString(R.string.source_mic_only)
            return
        }
        val resLabel = when (streamConfig.height) {
            2160 -> "4K"
            else -> "${streamConfig.height}p"
        }
        val modeSuffix = buildString {
            if (streamConfig.hdr) append(" HDR")
            else if (streamConfig.requiresUsb) append(" USB")
        }
        qualityChip.text = "$resLabel${streamConfig.fps}$modeSuffix"
    }

    private fun setStatusDotColor(colorRes: Int) {
        if (statusTone == colorRes) return
        statusTone = colorRes
        refreshDeck()
    }

    private fun renderStreamSourceButton() {
        updateFramingVisibility()
        refreshDeck()
    }

    private fun renderObsSlots(devices: List<DiscoveredObsDevice>) {
        if (devices.none { it.sourceInstanceId == selectedComputerId }) {
            val usable = devices.filter(obsPort::canUse).ifEmpty { devices }
            selectedComputerId = (usable.firstOrNull { it.sourceInstanceId == obsPort.lastComputer } ?: usable.firstOrNull())
                ?.sourceInstanceId
            computerPicked = false
        }
        refreshDeck()
    }

    private fun reserveForSlot(device: DiscoveredObsDevice) {
        if (!obsPort.canUse(device) && advertisedReservationId != device.sourceInstanceId) {
            statusDetail.text = "${device.displayLabel} is in use. Choose another source or free it in OBS."
            return
        }
        if (reservedBy == device.sourceInstanceId) {
            if (!phoneConnected) {
                statusDetail.text = "OBS accepted ${device.displayLabel}. Waiting for video to start."
            }
            return
        }
        if (phoneConnected && reservedBy != device.sourceInstanceId) {
            stopStream(updateStatus = false)
        }
        if (selectForSource(device.sourceInstanceId, device.displayLabel, device.bitrateMbps, device.host)) {
            obsStartupError = null
            statusText.text = "Selected ${device.displayLabel}"
            statusDetail.text = "Waiting for OBS acknowledgement"
            renderDisconnectVisibility()
            renderObsSlots(currentDevices)
        } else {
            statusDetail.text = "Disconnect from the current OBS source before switching to ${device.displayLabel}."
        }
    }

    private fun slotAvailabilityLabel(
        device: DiscoveredObsDevice,
        reservedForThisPhone: Boolean,
    ): String {
        return when {
            reservedForThisPhone && phoneConnected -> "Live"
            reservedForThisPhone && reservedBy == device.sourceInstanceId -> "Waiting for video"
            reservedForThisPhone -> "Connecting"
            device.busy -> "Busy"
            else -> "Available"
        }
    }

    private fun handlePairingIntent(intent: Intent?) {
        val uri: Uri = intent?.data ?: return
        if (obsPort.isOpen) return usePairing(uri)
        // Only Connect opens the port again. Until then the link just chooses the computer.
        val sourceInstanceId = uri.getQueryParameter("sourceInstanceId")?.trim().orEmpty()
        if (sourceInstanceId.isBlank() && ConnectionTarget.fromPairingUri(uri) == null) return
        obsPort.savePairing(uri.toString())
        if (sourceInstanceId.isNotBlank()) selectedComputerId = sourceInstanceId
        statusDetail.text = closedStatus()
        refreshDeck()
    }

    private fun closedStatus(): String {
        val pairing = Uri.parse(obsPort.pairing ?: return getString(R.string.status_closed))
        val name = pairing.getQueryParameter("slotLabel")?.trim().orEmpty().ifBlank { "your OBS computer" }
        return getString(R.string.status_paired, name)
    }

    private fun usePairing(uri: Uri) {
        val sourceInstanceId = uri.getQueryParameter("sourceInstanceId")?.trim().orEmpty()
        if (sourceInstanceId.isNotBlank()) {
            val host = uri.getQueryParameter("host")?.trim()?.ifEmpty { null }
            val slotLabel = uri.getQueryParameter("slotLabel")?.trim().orEmpty()
            val bitrateMbps = uri.getQueryParameter("bitrateMbps")?.toIntOrNull()
                ?.coerceIn(StreamConfig.MIN_BITRATE_MBPS, StreamConfig.MAX_BITRATE_MBPS)
            if (selectForSource(sourceInstanceId, slotLabel, bitrateMbps, host)) {
                obsStartupError = null
                statusText.text = "Selected ${slotLabel.ifBlank { "OBS computer" }}"
                statusDetail.text = "Waiting for OBS acknowledgement"
                renderDisconnectVisibility()
            }
            return
        }
        val target = ConnectionTarget.fromPairingUri(uri) ?: return
        startStream(target)
    }

    private fun startStream(target: ConnectionTarget) {
        if (!obsPort.isOpen || blockedByIrlLive()) return
        if (streamConfig.requiresUsb) {
            statusDetail.text = "USB high modes require OBS discovery and reservation. Select this phone in the updated OBS dock."
            return
        }
        streamClient.requiredLocalAddress = null
        streamClient.requiredInterfaceName = null
        streamClient.requiredPeerAddress = null
        stopStream(updateStatus = false)
        // Caller mode and listener mode share one native SRT transport. Fully
        // stop the listener before opening a manual caller connection.
        stopPhoneServer(clearReservation = true, updateStatus = false)
        useStreamBitrate(target.bitrateMbps)
        statusText.text = "Connecting…"
        statusDetail.text = "${currentLens.displayName} → ${target.name}"
        val generation = callerGeneration + 1
        callerGeneration = generation
        val thread = Thread({
            var connected = false
            try {
                val networks = LocalNetworks(this)
                obsRouteUsesWifi = networks.usesWifiForHost(target.host)
                obsCanvasFps = null
                streamClient.networkHandle = networks.handleForHost(target.host)
                val resolvedMime = synchronized(callerLifecycleLock) {
                    encoder.resolvedCodecMime().also { activeSessionMime = it }
                }
                streamClient.connect(
                    url = target.toSrtCallerUrl(),
                    codecMime = resolvedMime,
                    width = streamConfig.width,
                    height = streamConfig.height,
                    fps = streamConfig.fps,
                    audioOnly = micOnlyMode,
                )
                connected = true
                synchronized(callerLifecycleLock) {
                    check(callerGeneration == generation) { "SRT caller connection was cancelled" }
                    adaptiveSession = -1L
                    firstMediaFrameSent = false
                    if (micOnlyMode) {
                        startAudioIfAllowed(requiredForMicOnly = true)
                    } else {
                        startCameraAndEncoderLocked()
                    }
                }
                mainHandler.post {
                    if (callerGeneration != generation) return@post
                    activeTargetName = target.name
                    acquireStreamLocks()
                    mainHandler.removeCallbacks(statsTicker)
                    mainHandler.removeCallbacks(abrTicker)
                    mainHandler.post(statsTicker)
                    if (!micOnlyMode) mainHandler.post(abrTicker)
                    statusText.text = if (micOnlyMode) "Waiting for audio…" else "Waiting for frames…"
                    setStatusDotColor(R.color.os_warning)
                }
            } catch (error: Throwable) {
                Log.e("OpenStream", "Could not start OBS stream", error)
                synchronized(callerLifecycleLock) {
                    if (callerGeneration == generation) {
                        streamClient.disconnect()
                        stopActiveEncoding(updateStatus = false)
                    }
                }
                mainHandler.post {
                    if (callerGeneration != generation) return@post
                    startPreviewIfAllowed()
                    startPhoneServerIfAllowed()
                    if (connected) {
                        statusText.text = "Camera stream couldn’t start"
                        statusDetail.text = "Close other apps using the camera or choose a lower video quality in Settings."
                    } else {
                        statusText.text = "Couldn’t connect to ${target.name}"
                        statusDetail.text = "Check that OBS is listening and both devices are on the same network."
                    }
                }
            } finally {
                if (callerConnectThread === Thread.currentThread()) {
                    callerConnectThread = null
                }
            }
        }, "OpenStreamPhoneSrtCaller").apply {
            isDaemon = true
        }
        callerConnectThread = thread
        thread.start()
    }

    private fun invalidateHighRoute(reason: String) {
        highRoute = null
        highModeError = reason
        phoneConnected = false
        streamClient.disconnect()
        mainHandler.post { statusDetail.text = reason }
    }

    /** Called on the HTTP worker before a reservation can authorize high-mode media. */
    @Synchronized
    private fun prepareHighMode(
        capabilities: JSONObject?,
        peer: String,
        localAddress: String,
        bitrateMbps: Int?,
    ): Boolean {
        obsCanvasFps = ReceiverCapabilities.canvasFps(capabilities)
        receiverSupportsPortrait = ReceiverCapabilities.supportsPortrait(capabilities)
        if (!streamConfig.requiresUsb) {
            streamClient.requiredLocalAddress = null
            streamClient.requiredInterfaceName = null
            streamClient.requiredPeerAddress = null
            // On a hotspot without internet, the video has to be sent over the network OBS is on.
            val networks = LocalNetworks(this)
            val networkHandle = networks.handleForLocal(localAddress)
            obsRouteUsesWifi = networks.usesWifiForLocal(localAddress)
            val peerLacksHevc = streamConfig.codecPreference == dev.openstream.app.encoder.CodecPreference.HevcSdr &&
                !ReceiverCapabilities.supportsCodec(capabilities, "video/hevc")
            synchronized(callerLifecycleLock) {
                val networkChanged = streamClient.networkHandle != networkHandle
                streamClient.networkHandle = networkHandle
                var restartPendingListener = networkChanged
                if (forceAvcForPeer != peerLacksHevc) {
                    forceAvcForPeer = peerLacksHevc
                    if (activeTargetName == null) {
                        encoder.stop()
                        encoder = createVideoEncoder(activeStreamBitrate)
                        restartPendingListener = true
                    }
                }
                // Cancel the pending accept so the replacement can bind on the selected route
                // while OBS is still attempting its first SRT handshake.
                if (restartPendingListener && phoneServerRunning && !phoneConnected) {
                    listenerNegotiationGeneration.incrementAndGet()
                    streamClient.disconnect()
                }
            }
            return true
        }
        fun reject(reason: String): Boolean {
            highModeError = reason
            mainHandler.post { statusDetail.text = reason }
            return false
        }
        pendingHighRoute = null
        if (!ReceiverCapabilities.accepts(capabilities, streamConfig))
            return reject("OBS receiver does not support the selected codec, dimensions and dynamic range. Update OBS or select SDR.")
        val requestedBitrate = (bitrateMbps ?: streamConfig.bitrateMbps) * 1_000_000
        val support = if (streamConfig.hdr) HighQualityCapabilities.hdr(this, camera.selectedCameraId(),
            streamConfig.width, streamConfig.height, streamConfig.fps, requestedBitrate)
        else HighQualityCapabilities.camera4kSdr(this, camera.selectedCameraId(), streamConfig.fps, requestedBitrate)
        if (!support.available) return reject(support.reason)
        val result = UsbStreamRoute(this).verify(peer, currentPort, localAddress)
        val route = result.route ?: return reject(result.reason)
        if (phoneConnected && highRoute != route) return reject("Stop the current session before changing USB peer")
        pendingHighRoute = route
        highModeError = null
        return true
    }

    private fun startAudioIfAllowed(requiredForMicOnly: Boolean = false) {
        // The stream needs the microphone to itself.
        monitorAllowed = false
        micMonitor.stop()
        val micEnabled = requiredForMicOnly || getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, true)
        if (!micEnabled) {
            Log.i("OpenStream", "Microphone disabled in settings; streaming video without audio")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (requiredForMicOnly) {
                throw IllegalStateException("Microphone permission not granted")
            }
            Log.i("OpenStream", "Microphone permission not granted; streaming video without audio")
            return
        }
        if (requiredForMicOnly) {
            audioEncoder.start()
        } else {
            runCatching { audioEncoder.start() }.onFailure { e ->
                Log.w("OpenStream", "Audio encoder start failed; continuing video-only", e)
            }
        }
    }

    private fun startPhoneServerIfAllowed() {
        if (!activityStarted || !lifecycleStartGate.canStart()) return
        if (!obsPort.isOpen) return
        if (IrlStreamService.isLive) return
        if (phoneServerRunning) return
        if (listenerThread?.isAlive == true) {
            pendingListenerStart = true
            Log.w("OpenStream", "Previous SRT listener is still stopping; not starting another")
            return
        }
        if (micOnlyMode) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        } else {
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
            if (previewSurface?.isValid != true) return
        }

        pendingListenerStart = false
        val generation = listenerGeneration + 1
        listenerGeneration = generation
        phoneServerRunning = true
        obsStartupError = null
        phoneConnected = false
        firstMediaFrameSent = false
        activeTargetName = null
        statusText.text = getString(R.string.status_ready)
        statusText.setTextColor(getColor(R.color.os_text_primary))
        setStatusDotColor(R.color.os_success)
        statusDetail.text = getString(R.string.status_waiting)
        renderDisconnectVisibility()

        val appCtx = applicationContext
        val capturedClient = streamClient
        val capturedAudio = audioEncoder
        val capturedPort = currentPort
        val capturedConfig = streamConfig
        val port = obsPort
        fun wanted() = port.isOpen && isListenerActiveOrRetained(generation)

        val thread = Thread({
            try {
                while (wanted()) {
                    val uiForLoop = activeUiInstance
                    val loopMicOnly = uiForLoop?.micOnlyMode ?: true
                    val loopConfig = uiForLoop?.streamConfig ?: capturedConfig
                    val loopPort = uiForLoop?.currentPort ?: capturedPort
                    if (!loopMicOnly && loopConfig.requiresUsb && (uiForLoop?.highRoute == null)) {
                        uiForLoop?.runOnUiThread {
                            if (uiForLoop.isListenerActive(generation)) {
                                uiForLoop.statusDetail.text = uiForLoop.highModeError
                                    ?: "Waiting for compatible OBS reservation over verified USB"
                            }
                        }
                        Thread.sleep(LISTENER_POLL_MS)
                        continue
                    }
                    var attemptRoute: UsbStreamRoute.Verified? = null
                    if (!loopMicOnly && loopConfig.requiresUsb && uiForLoop != null) {
                        val route = synchronized(uiForLoop) { uiForLoop.highRoute } ?: continue
                        if (!UsbStreamRoute(appCtx).isCurrent(route, loopPort)) {
                            uiForLoop.invalidateHighRoute("USB route changed. Reserve again over USB.")
                            continue
                        }
                        attemptRoute = route
                        capturedClient.requiredLocalAddress = route.localAddress
                        capturedClient.requiredInterfaceName = route.interfaceName
                        capturedClient.requiredPeerAddress = route.targetAddress
                    }
                    val listenUrl = "srt://0.0.0.0:${loopPort}?mode=listener&latency=${loopConfig.latencyMs}"
                    var negotiationGen = 0L
                    val listenResult = runCatching {
                        val resolvedMime = uiForLoop?.let { ui ->
                            synchronized(ui.callerLifecycleLock) {
                                negotiationGen = ui.listenerNegotiationGeneration.get()
                                ui.encoder.resolvedCodecMime().also { ui.activeSessionMime = it }
                            }
                        } ?: "video/avc"
                        capturedClient.listen(
                            url = listenUrl,
                            codecMime = resolvedMime,
                            width = loopConfig.width,
                            height = loopConfig.height,
                            fps = loopConfig.fps,
                            audioOnly = loopMicOnly,
                            // Asked once the new session is registered. An End stream before that is
                            // seen here, and a later one cancels the session, so none stays open.
                            shouldContinue = {
                                wanted() && (uiForLoop == null ||
                                    uiForLoop.listenerNegotiationGeneration.get() == negotiationGen)
                            },
                        )
                        if (!wanted()) {
                            capturedClient.disconnect()
                            return@runCatching
                        }
                        val uiNow = activeUiInstance
                        val currentMicOnly = uiNow?.micOnlyMode ?: true
                        if (!currentMicOnly && loopConfig.requiresUsb && uiNow != null) {
                            val currentRoute = synchronized(uiNow) { uiNow.highRoute }
                            check(uiNow.reservedBy != null && attemptRoute != null &&
                                currentRoute == attemptRoute &&
                                UsbStreamRoute(appCtx).isCurrent(attemptRoute, loopPort)) {
                                "USB reservation or route expired while awaiting OBS"
                            }
                        }
                        val liveTargetName = uiNow?.reservedSlotLabel
                            ?: MicOnlyService.peekRetainedSession()?.reservationState?.confirmedReservation?.slotLabel?.takeIf { it.isNotBlank() }
                            ?: "OBS"
                        if (uiNow != null) {
                            uiNow.phoneConnected = true
                            uiNow.firstMediaFrameSent = false
                            uiNow.cancelReservationRelease()
                            uiNow.activeTargetName = liveTargetName
                            uiNow.runOnUiThread {
                                if (!uiNow.isListenerActive(generation)) return@runOnUiThread
                                uiNow.renderTally()
                                uiNow.statusText.text = if (currentMicOnly) "Starting microphone…" else "Starting camera…"
                                uiNow.statusDetail.text = if (currentMicOnly) {
                                    "Audio-only · connecting microphone to $liveTargetName"
                                } else {
                                    "Configuring ${loopConfig.width} × ${loopConfig.height} ${loopConfig.dynamicRange}"
                                }
                            }
                            synchronized(uiNow.callerLifecycleLock) {
                                check(uiNow.isListenerActive(generation) && uiNow.phoneConnected) { "Session startup cancelled" }
                                uiNow.adaptiveSession = -1L
                                if (currentMicOnly) {
                                    capturedClient.setAudioOnly(true)
                                    uiNow.startAudioIfAllowed(requiredForMicOnly = true)
                                    MicOnlyService.updateNotification(appCtx, liveTargetName)
                                    uiNow.mainHandler.post {
                                        if (uiNow.phoneConnected && uiNow.phoneServerRunning) {
                                            uiNow.statusText.text = "Waiting for audio…"
                                            uiNow.setStatusDotColor(R.color.os_warning)
                                            uiNow.mainHandler.removeCallbacks(uiNow.statsTicker)
                                            uiNow.mainHandler.post(uiNow.statsTicker)
                                        }
                                    }
                                } else {
                                    capturedClient.setAudioOnly(false)
                                    uiNow.startCameraAndEncoderLocked()
                                }
                            }
                        } else {
                            val retained = MicOnlyService.peekRetainedSession()
                            check(retained != null) { "Background session ended" }
                            retained.phoneConnected = true
                            retained.activeTargetName = liveTargetName
                            capturedClient.setAudioOnly(true)
                            capturedAudio.start()
                            MicOnlyService.updateNotification(appCtx, liveTargetName)
                        }

                        while (wanted() && isPhoneConnectedOrRetained()) {
                            val uiLoop = activeUiInstance
                            if (uiLoop != null && !uiLoop.micOnlyMode && uiLoop.streamConfig.requiresUsb) {
                                val route = uiLoop.highRoute
                                if (route == null || !UsbStreamRoute(appCtx).isCurrent(route, uiLoop.currentPort)) {
                                    uiLoop.invalidateHighRoute("USB route lost. High mode stopped; reserve again over USB.")
                                    break
                                }
                            }
                            Thread.sleep(LISTENER_POLL_MS)
                        }
                    }

                    val renegotiating = uiForLoop != null &&
                        uiForLoop.listenerNegotiationGeneration.get() != negotiationGen
                    val startupError = listenResult.exceptionOrNull()?.takeUnless { renegotiating }
                    val uiAfter = activeUiInstance
                    if (startupError != null && wanted()) {
                        Log.w("OpenStream", "OBS listener attempt failed", startupError)
                        val mediaStartupFailed = isPhoneConnectedOrRetained()
                        if (uiAfter != null) {
                            if (uiAfter.streamConfig.requiresUsb) {
                                uiAfter.highRoute = null
                                uiAfter.highModeError = "Check USB tethering, then select this phone in OBS again. You can also switch to SDR in Settings."
                            }
                            uiAfter.runOnUiThread {
                                if (!uiAfter.isListenerActive(generation)) return@runOnUiThread
                                uiAfter.statusText.text = when {
                                    uiAfter.micOnlyMode && mediaStartupFailed -> "Microphone stream couldn’t start"
                                    mediaStartupFailed -> "Camera stream couldn’t start"
                                    else -> "Couldn’t start the OBS stream"
                                }
                                val message = uiAfter.highModeError ?: if (uiAfter.micOnlyMode && mediaStartupFailed) {
                                    startupError.message ?: "Check microphone permission or close other apps using the mic."
                                } else if (mediaStartupFailed) {
                                    "Close other apps using the camera or choose a lower video quality in Settings."
                                } else {
                                    "Retrying. If this continues, close other OpenStream builds and check the listening port in Settings."
                                }
                                uiAfter.obsStartupError = message
                                uiAfter.statusDetail.text = message
                            }
                        }
                        try {
                            Thread.sleep(LISTENER_RETRY_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    }

                    val uiClean = activeUiInstance
                    if (uiClean != null) {
                        uiClean.stopActiveEncoding(updateStatus = false)
                        // While hidden, stay ready for OBS to reconnect until the reservation ends.
                        if (uiClean.activityStarted) CameraLiveService.stop(appCtx)
                        uiClean.phoneConnected = false
                        uiClean.firstMediaFrameSent = false
                        uiClean.activeTargetName = null
                        if (uiClean.isListenerActive(generation)) {
                            uiClean.scheduleReservationRelease()
                            uiClean.runOnUiThread {
                                if (!uiClean.isListenerActive(generation)) return@runOnUiThread
                                uiClean.hideLiveState()
                                if (startupError == null) {
                                    uiClean.statusText.text = uiClean.getString(R.string.status_ready)
                                    uiClean.setStatusDotColor(R.color.os_success)
                                    uiClean.statusDetail.text = uiClean.highModeError
                                        ?: uiClean.reservedSlotLabel?.let { "Holding $it for reconnect" }
                                        ?: uiClean.getString(R.string.status_waiting)
                                }
                            }
                        }
                    } else {
                        runCatching { capturedAudio.stop() }
                        MicOnlyService.peekRetainedSession()?.let { retained ->
                            retained.phoneConnected = false
                            retained.activeTargetName = null
                            MicOnlyService.updateNotification(appCtx, null)
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                val uiEnd = activeUiInstance
                if (uiEnd != null && uiEnd.listenerThread === Thread.currentThread()) {
                    uiEnd.listenerThread = null
                    uiEnd.mainHandler.post {
                        if (uiEnd.pendingListenerStart) {
                            uiEnd.pendingListenerStart = false
                            uiEnd.startPhoneServerIfAllowed()
                        }
                    }
                } else {
                    MicOnlyService.peekRetainedSession()?.let { retained ->
                        if (retained.listenerThread === Thread.currentThread()) {
                            retained.listenerThread = null
                        }
                    }
                }
            }
        }, "OpenStreamPhoneSrtListener").apply {
            isDaemon = true
        }
        listenerThread = thread
        thread.start()
    }

    private fun isListenerActive(generation: Long): Boolean {
        return phoneServerRunning && listenerGeneration == generation
    }

    private fun stopPhoneServer(
        clearReservation: Boolean = true,
        updateStatus: Boolean = true,
    ) {
        obsRouteUsesWifi = null
        // Fast, non-blocking section: flip flags on the caller thread so new
        // connects/listens cannot start. Heavy teardown (native disconnect,
        // thread joins, encoder stop) runs off the UI thread per AGENTS.md 6.
        callerGeneration += 1
        callerConnectThread?.interrupt()
        pendingListenerStart = false
        listenerGeneration += 1
        phoneServerRunning = false
        phoneConnected = false
        if (clearReservation) clearReservation()
        activeTargetName = null
        mainHandler.removeCallbacks(statsTicker)
        mainHandler.removeCallbacks(abrTicker)
        releaseStreamLocks()
        val thread = listenerThread
        thread?.interrupt()
        hideLiveState()
        // Keep disconnect/release discoverable when Reserved but not live so the
        // stuck-reserved state always has a one-tap escape hatch. ReservationState
        // covers both pending (advertised) and confirmed selections.
        renderDisconnectVisibility()

        val blockingWork = {
            streamClient.disconnect()
            if (thread != null && thread !== Thread.currentThread()) {
                runCatching { thread.join(LISTENER_STOP_TIMEOUT_MS) }
                    .onFailure { Thread.currentThread().interrupt() }
            }
            if (thread?.isAlive == true) {
                Log.w("OpenStream", "SRT listener did not stop within ${LISTENER_STOP_TIMEOUT_MS}ms")
            } else if (listenerThread === thread) {
                listenerThread = null
            }
            synchronized(callerLifecycleLock) {
                // stopActiveEncoding touches views when updateStatus; post that part.
                val needsStatus = updateStatus
                cancelLensRestart()
                // Camera/encoder stops are safe off-UI (synchronized internally).
                stopScreenCapture()
                camera.stopStreaming()
                releaseDynamicScalerLocked()
                encoder.stop()
                audioEncoder.stop()
                if (needsStatus) {
                    mainHandler.post {
                        // A new connection may have started in the meantime.
                        if (phoneServerRunning) return@post
                        statusText.text = getString(R.string.status_stopped)
                        statusDetail.text = if (obsPort.isOpen) "Camera preview remains active" else closedStatus()
                    }
                }
            }
            mainHandler.post {
                hideLiveState()
                if (pendingListenerStart) startPhoneServerIfAllowed()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread({ blockingWork() }, "OpenStreamStopServer").apply { isDaemon = true; start() }
        } else {
            blockingWork()
        }
    }

    private fun stopStream(updateStatus: Boolean = true) {
        callerGeneration += 1
        callerConnectThread?.interrupt()
        activeTargetName = null
        mainHandler.removeCallbacks(statsTicker)
        mainHandler.removeCallbacks(abrTicker)
        releaseStreamLocks()
        phoneConnected = false
        streamClient.disconnect()
        synchronized(callerLifecycleLock) {
            stopActiveEncoding(updateStatus)
        }
        hideLiveState()
        if (activityStarted) CameraLiveService.stop(this) else endHiddenLive()
    }

    private fun stopActiveEncoding(updateStatus: Boolean = true) {
        cancelLensRestart()
        stopScreenCapture()
        camera.stopStreaming()
        releaseDynamicScalerLocked()
        encoder.stop()
        audioEncoder.stop()
        releaseStreamLocks()
        adaptiveQualityWarning = null
        if (updateStatus) {
            statusText.text = getString(R.string.status_stopped)
            statusDetail.text = "Camera preview remains active"
        }
    }

    private fun startingBitrate(enabled: Boolean): Int =
        if (enabled) lastLearnedBitrate?.coerceIn(250_000, activeStreamBitrate) ?: activeStreamBitrate
        else activeStreamBitrate

    private fun resolveDesiredOutput(
        transformsAvailable: Boolean,
        usePinnedMime: Boolean,
    ) = resolvePortraitOutput(
        captureWidth = streamConfig.width,
        captureHeight = streamConfig.height,
        fps = streamConfig.fps,
        bitrate = activeStreamBitrate,
        orientation = camera.frameSettings.orientation,
        screenCaptureActive = screenCaptureActive,
        micOnlyMode = micOnlyMode,
        hdr = streamConfig.hdr,
        transformsAvailable = transformsAvailable,
        receiverSupportsPortrait = receiverSupportsPortrait,
        supportsEncodedSize = { w, h, f, b ->
            encoder.supportsSizeAndRate(w, h, f, b, usePinnedMime = usePinnedMime)
        },
    )

    private fun syncLiveOrientationOutput() {
        if (!phoneConnected || micOnlyMode || screenCaptureActive || adaptationWorker.isShutdown) return
        try {
            adaptationWorker.execute {
                val sampleGen = streamClient.telemetry()?.sessionGeneration
                synchronized(callerLifecycleLock) {
                    if (!phoneConnected || micOnlyMode || screenCaptureActive) return@synchronized
                    val scaler = dynamicScaleSurface ?: return@synchronized
                    val decision = resolveDesiredOutput(transformsAvailable = true, usePinnedMime = true)
                    val targetW = decision.encodeWidth
                    val targetH = decision.encodeHeight
                    val previousReason = camera.portraitFallbackReason
                    if (decision.fallbackReason != null) {
                        camera.portraitFallbackReason = decision.fallbackReason
                        if (decision.fallbackReason != previousReason) {
                            mainHandler.post { showHudToast(decision.fallbackReason) }
                        }
                    }
                    if (targetW == activeBaseEncodeWidth && targetH == activeBaseEncodeHeight) {
                        camera.nativePortraitOutput = decision.nativePortrait
                        if (decision.fallbackReason == null) camera.portraitFallbackReason = null
                        return@synchronized
                    }
                    val prevW = encoder.currentWidth
                    val prevH = encoder.currentHeight
                    val targetBitrate = adaptiveController?.currentBitrate ?: activeStreamBitrate
                    if (!encoder.canReconfigureResolution(targetW, targetH, targetBitrate)) {
                        val reason = "Hardware encoder does not support ${targetW}×${targetH}@${streamConfig.fps}fps; using letterboxed output"
                        camera.portraitFallbackReason = reason
                        if (reason != previousReason) {
                            mainHandler.post { showHudToast(reason) }
                        }
                        return@synchronized
                    }
                    val detached = scaler.pauseAndDetachOutput()
                    if (!detached) {
                        if (sampleGen != null) handleMediaTransportFailure(sampleGen)
                        return@synchronized
                    }
                    var rollbackFailed = false
                    val switched = runCatching {
                        val newSurface = encoder.reconfigureResolution(targetW, targetH, targetBitrate)
                        check(scaler.swapOutputSurface(newSurface, targetW, targetH)) {
                            "EGL swapOutputSurface failed"
                        }
                        encoder.requestKeyframe()
                        true
                    }.getOrElse { err ->
                        Log.w("OpenStream", "Live orientation switch to ${targetW}×${targetH} failed; restoring ${prevW}×${prevH}", err)
                        val restored = runCatching {
                            val fallbackSurface = encoder.reconfigureResolution(prevW, prevH, targetBitrate)
                            scaler.swapOutputSurface(fallbackSurface, prevW, prevH)
                        }.getOrDefault(false)
                        if (!restored) rollbackFailed = true
                        false
                    }
                    if (switched) {
                        activeBaseEncodeWidth = targetW
                        activeBaseEncodeHeight = targetH
                        camera.encodedAspectRatio = targetW.toFloat() / targetH.coerceAtLeast(1)
                        camera.nativePortraitOutput = decision.nativePortrait
                        camera.portraitFallbackReason = decision.fallbackReason
                        lastLearnedBitrate = targetBitrate
                        adaptiveController = null
                        Log.i("OpenStream", "Live orientation output switched -> ${targetW}×${targetH}")
                        mainHandler.post {
                            if (phoneConnected && !micOnlyMode) {
                                showLiveState(activeTargetName ?: "OBS")
                            }
                        }
                    } else if (rollbackFailed) {
                        Log.e("OpenStream", "Live orientation rollback failed; recovering session")
                        if (sampleGen != null) handleMediaTransportFailure(sampleGen)
                    } else {
                        val reason = "Could not switch encoder to ${targetW}×${targetH}; using letterboxed output"
                        camera.nativePortraitOutput = prevH > prevW
                        camera.portraitFallbackReason = reason
                        mainHandler.post { showHudToast(reason) }
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Activity teardown shut down the worker.
        }
    }

    private fun startCameraAndEncoderLocked(startAudio: Boolean = true) {
        if (activityStarted && getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(SettingsActivity.KEY_STREAM_WHEN_HIDDEN, true)
        ) CameraLiveService.start(this, activeTargetName)
        releaseDynamicScalerLocked()
        encoder.pinSessionMime(activeSessionMime)
        val initialDecision = resolveDesiredOutput(
            transformsAvailable = !streamConfig.hdr && !screenCaptureActive,
            usePinnedMime = false,
        )
        var encodeW = initialDecision.encodeWidth
        var encodeH = initialDecision.encodeHeight
        if (initialDecision.nativePortrait) {
            encoder.startWithSize(encodeW, encodeH)
        } else {
            encoder.start()
        }
        activeBaseEncodeWidth = encodeW
        activeBaseEncodeHeight = encodeH
        val abrEnabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(SettingsActivity.KEY_ADAPTIVE_BITRATE, true)
        // Before Camera2 can feed the first IDR, restore the rate learned on
        // this reservation. The first ABR tick retries if the codec isn't ready.
        if (abrEnabled && !streamConfig.requiresUsb) {
            val initialRate = startingBitrate(abrEnabled)
            if (initialRate < activeStreamBitrate) encoder.setBitrate(initialRate)
        }
        camera.setDynamicFps(streamConfig.fps)
        camera.faceDetectEnabled = encoder.isRoiSupported
        camera.streamAspectRatio = streamConfig.width.toFloat() / streamConfig.height.coerceAtLeast(1)
        camera.encodedAspectRatio = encodeW.toFloat() / encodeH.coerceAtLeast(1)
        camera.nativePortraitOutput = initialDecision.nativePortrait
        camera.portraitFallbackReason = initialDecision.fallbackReason
        initialDecision.fallbackReason?.let { reason ->
            mainHandler.post { showHudToast(reason) }
        }
        if (startAudio) {
            startAudioIfAllowed()
        }
        // Keep live transforms available even with fixed bitrate. HLG10 needs the direct
        // 10-bit path because this bridge uses an 8-bit recordable EGL configuration.
        val cameraSurface = if (!streamConfig.hdr) {
            runCatching {
                DynamicScaleSurface(
                    captureWidth = streamConfig.width,
                    captureHeight = streamConfig.height,
                    sensorUsesRealtimeClock = camera.sensorUsesRealtimeClock,
                    frameTransform = { camera.frameTransform },
                ).also { scaler ->
                    scaler.onFatalOutputError = { reason ->
                        Log.e("OpenStream", "DynamicScaleSurface fatal output error: $reason")
                        val currentGen = streamClient.telemetry()?.sessionGeneration
                        if (currentGen != null) {
                            handleMediaTransportFailure(currentGen)
                        }
                    }
                    scaler.start(encoder.inputSurface(), encodeW, encodeH)
                    dynamicScaleSurface = scaler
                    camera.cameraTransformsAvailable = true
                    camera.onFrameSettingsChanged?.invoke()
                }.inputSurface()
            }.getOrElse { err ->
                if (initialDecision.nativePortrait) {
                    encodeW = streamConfig.width
                    encodeH = streamConfig.height
                    encoder.stop()
                    encoder.start()
                    activeBaseEncodeWidth = encodeW
                    activeBaseEncodeHeight = encodeH
                    camera.encodedAspectRatio = encodeW.toFloat() / encodeH.coerceAtLeast(1)
                }
                camera.resetFrameTransformSupport()
                if (initialDecision.nativePortrait) {
                    val reason = "GL frame transform unavailable; using letterboxed output"
                    camera.portraitFallbackReason = reason
                    mainHandler.post { showHudToast(reason) }
                }
                Log.w("OpenStream", "DynamicScaleSurface unavailable; binding direct encoder surface", err)
                encoder.inputSurface()
            }
        } else {
            encoder.inputSurface()
        }
        camera.startStreaming(cameraSurface, streamConfig.hdr, streamConfig.requiresUsb)
    }

    private fun releaseDynamicScalerLocked() {
        val scaler = dynamicScaleSurface
        dynamicScaleSurface = null
        runCatching { scaler?.release() }
    }

    /**
     * Feature #1: Pre-builds the static 1 kHz AudioTrack buffer FIRST, then
     * fires the in-band EGL white optical marker and AudioTrack.play() back-to-back
     * (<2 ms scheduling skew) so OBS can measure exact video vs external-mic offset.
     */
    private fun triggerSyncPulse(durationMs: Int): Long? {
        val holdMs = durationMs.coerceIn(30, 250).toLong()
        val pulseUs = android.os.SystemClock.elapsedRealtimeNanos() / 1_000L
        val scaler = dynamicScaleSurface
        if (scaler == null && !camera.isTorchAvailable) return null
        Thread({
            var track: AudioTrack? = null
            runCatching {
                val sampleRate = 48_000
                val samples = (sampleRate * 60) / 1_000
                val pcm = ShortArray(samples) { i ->
                    val env = if (i < 96) i / 96.0 else if (i > samples - 96) (samples - i) / 96.0 else 1.0
                    (kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / sampleRate) * 28_000.0 * env).toInt().toShort()
                }
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build().apply {
                        write(pcm, 0, pcm.size)
                    }
            }.onFailure { err ->
                Log.w("OpenStream", "Sync chirp prewarm skipped: ${err.message}")
            }

            // Fire optical marker and prewarmed 1 kHz chirp simultaneously!
            if (scaler != null) {
                scaler.triggerOpticalFlashFrames(3)
            } else if (camera.isTorchAvailable) {
                runOnUiThread {
                    val prevTorch = torchOn
                    camera.setTorch(true)
                    mainHandler.postDelayed({
                        if (camera.isTorchAvailable) camera.setTorch(prevTorch)
                    }, holdMs)
                }
            }
            val prepared = track
            if (prepared != null) {
                runCatching {
                    prepared.play()
                    Thread.sleep(holdMs + 60L)
                    prepared.stop()
                    prepared.release()
                }.onFailure { runCatching { prepared.release() } }
            }
        }, "OpenStreamSyncChirp").apply { isDaemon = true; start() }
        return pulseUs
    }

    // ─────────────────────────── Live state UI ───────────────────────────

    @Synchronized
    private fun selectForSource(
        sourceInstanceId: String,
        slotLabel: String,
        bitrateMbps: Int?,
        obsHost: String?,
    ): Boolean {
        val selection = ReservationSelection(
            sourceInstanceId = sourceInstanceId,
            slotLabel = slotLabel,
            bitrateMbps = bitrateMbps,
            obsHost = obsHost,
        )
        if (!reservationState.beginSelection(selection)) return false
        selectedObsHost = obsHost
        useStreamBitrate(bitrateMbps)
        reservationGeneration += 1
        renderDisconnectVisibility()
        if (phoneConnected) {
            cancelReservationRelease()
        } else if (reservationState.pendingSourceInstanceId == sourceInstanceId) {
            schedulePendingRelease(sourceInstanceId)
        }
        return true
    }

    @Synchronized
    private fun reserveForSource(
        sourceInstanceId: String,
        slotLabel: String = "",
        bitrateMbps: Int? = null,
    ): Boolean {
        if (!obsPort.isOpen) return false
        if (streamConfig.requiresUsb && pendingHighRoute == null && highRoute == null) return false
        val currentReservation = reservationState.confirmedSourceInstanceId
        if (phoneConnected && currentReservation != null && currentReservation != sourceInstanceId) return false
        val effectiveSlot = slotLabel.ifBlank {
            reservationState.confirmedReservation?.slotLabel.orEmpty()
        }
        if (!reservationState.confirm(sourceInstanceId, effectiveSlot, bitrateMbps)) return false
        obsPort.connected(sourceInstanceId)
        useStreamBitrate(bitrateMbps)
        reservationGeneration += 1
        renderDisconnectVisibility()
        if (phoneConnected) {
            cancelReservationRelease()
        } else {
            scheduleReservationRelease()
        }
        return true
    }

    @Synchronized
    private fun releaseForSource(sourceInstanceId: String): Boolean {
        val confirmed = reservationState.confirmedSourceInstanceId
        if (confirmed == sourceInstanceId) {
            clearReservation()
            return true
        }
        // Allow releasing a matching pending selection so it cannot stick forever.
        if (confirmed == null && reservationState.pendingSourceInstanceId == sourceInstanceId) {
            clearReservation()
            return true
        }
        return confirmed == null && reservationState.pendingSourceInstanceId == null
    }

    @Synchronized
    private fun clearReservation() {
        cancelReservationRelease()
        reservationState.clear()
        wentLive = false
        controlServer.resetTally()
        controlServer.clearBitrateLimit()
        obsCanvasFps = null
        endHiddenLive()
        if (streamConfig.requiresUsb) streamClient.disconnect()
        highRoute = null
        pendingHighRoute = null
        selectedObsHost = null
        lastLearnedBitrate = null
        renderDisconnectVisibility()
    }

    private fun renderDisconnectVisibility() = refreshDeck()

    @Synchronized
    private fun schedulePendingRelease(sourceInstanceId: String) {
        val generation = reservationGeneration
        cancelReservationRelease()
        releaseReservationRunnable = Runnable {
            synchronized(this) {
                if (!phoneConnected &&
                    reservationGeneration == generation &&
                    reservationState.confirmedSourceInstanceId == null
                ) {
                    reservationState.rollbackPending(sourceInstanceId)
                    renderDisconnectVisibility()
                    if (reservationState.pendingSelection == null &&
                        reservationState.confirmedReservation == null
                    ) {
                        selectedObsHost = null
                        statusText.text = "OBS didn’t respond"
                        setStatusDotColor(R.color.os_warning)
                        obsStartupError = "In OBS, open Docks → OpenStream Camera Control and select this phone."
                        statusDetail.text = obsStartupError
                    }
                }
            }
        }
        mainHandler.postDelayed(releaseReservationRunnable!!, RECONNECT_RESERVATION_MS)
    }

    @Synchronized
    private fun scheduleReservationRelease() {
        val sourceInstanceId = reservationState.confirmedSourceInstanceId ?: return
        val generation = reservationGeneration
        cancelReservationRelease()
        releaseReservationRunnable = Runnable {
            synchronized(this) {
                if (!phoneConnected &&
                    reservationState.confirmedSourceInstanceId == sourceInstanceId &&
                    reservationGeneration == generation
                ) {
                    reservationState.release(sourceInstanceId)
                    if (reservationState.confirmedReservation == null) obsCanvasFps = null
                    renderDisconnectVisibility()
                    if (reservationState.confirmedReservation == null &&
                        reservationState.pendingSelection == null
                    ) {
                        selectedObsHost = null
                        statusText.text = "OBS video connection timed out"
                        setStatusDotColor(R.color.os_warning)
                        obsStartupError = "Check Docks → OpenStream Camera Control in OBS, then select this phone again."
                        statusDetail.text = obsStartupError
                    }
                }
            }
        }
        mainHandler.postDelayed(releaseReservationRunnable!!, RECONNECT_RESERVATION_MS)
    }

    @Synchronized
    private fun cancelReservationRelease() {
        releaseReservationRunnable?.let { mainHandler.removeCallbacks(it) }
        releaseReservationRunnable = null
    }

    private fun showIdentifyOverlay(label: String, subtitle: String) {
        val text = if (subtitle.isBlank()) label else "$label\n$subtitle"
        identifyHideRunnable?.let(mainHandler::removeCallbacks)
        identifyOverlay.text = text
        identifyOverlay.visibility = View.VISIBLE
        identifyOverlay.bringToFront()
        val hide = Runnable { identifyOverlay.visibility = View.GONE }
        identifyHideRunnable = hide
        mainHandler.postDelayed(hide, IDENTIFY_OVERLAY_MS)
    }

    private fun showLiveState(targetName: String) {
        obsStartupError = null
        previewPaused.visibility = if (streamConfig.requiresUsb && !micOnlyMode) View.VISIBLE else View.GONE
        statusText.text = getString(R.string.status_live)
        statusText.setTextColor(getColor(R.color.os_text_primary))
        setStatusDotColor(R.color.os_live_red)
        lostName = targetName
        wentLive = true
        renegotiatingUntilMs = 0L
        if (liveSinceMs == 0L) {
            liveSinceMs = SystemClock.elapsedRealtime()
            deck.haptics.play(Haptics.Effect.Confirm)
            window.decorView.announceForAccessibility(getString(R.string.status_streaming, targetName))
            if (sheet == DeckSheet.Adjust) sheet = DeckSheet.None
        }
        statusDetail.text = if (micOnlyMode) {
            "Audio-only · microphone streaming to $targetName"
        } else {
            val displayW = activeBaseEncodeWidth.takeIf { it > 0 } ?: streamConfig.width
            val displayH = activeBaseEncodeHeight.takeIf { it > 0 } ?: streamConfig.height
            "${displayW}×${displayH}@${streamConfig.fps} · ${activeStreamBitrate / 1_000_000} Mbps"
        }
        if (micOnlyMode) {
            MicOnlyService.updateNotification(this, targetName)
            updateMicOnlySubtitle()
        }
        renderObsSlots(currentDevices)
        scheduleLiveAutoHideIfEligible()
        if (shareWhenLive) {
            shareWhenLive = false
            if (!micOnlyMode && !screenCaptureActive) toggleScreenShare()
        }
    }

    private fun hideLiveState() {
        cancelLiveAutoHide()
        liveSinceMs = 0L
        previewPaused.visibility = View.GONE
        setStatusDotColor(R.color.os_accent_dim)
        if (micOnlyMode) {
            MicOnlyService.updateNotification(this, null)
            updateMicOnlySubtitle()
        }
        renderObsSlots(currentDevices)
        if (!controlsVisible) showPreviewControls()
    }

    private fun stopScreenCapture() {
        if (screenCaptureActive) {
            screenCaptureActive = false
            camera.onFrameSettingsChanged?.invoke()
            screenCapture.stop()
            // A projection token cannot be reused on reconnect, and camera capture needs a visible activity.
            phoneServerRunning = false
            listenerGeneration += 1
            val updateUi = {
                renderStreamSourceButton()
                statusDetail.text = "Screen sharing ended. Reconnect and grant consent to share again."
            }
            if (Looper.myLooper() == Looper.getMainLooper()) updateUi() else mainHandler.post(updateUi)
        }
    }

    private fun sessionFps() = ReceiverCapabilities.sessionFps(streamConfig.fps, obsCanvasFps)

    private fun updateAdaptiveBitrate() {
        if (adaptationPending || adaptationWorker.isShutdown) return
        adaptationPending = true
        adaptationWorker.execute {
            try {
                val sample = streamClient.telemetry() ?: run {
                    adaptiveFeedback = "SRT telemetry unavailable"
                    adaptiveQualityWarning = null
                    return@execute
                }
                val enabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
                    .getBoolean(SettingsActivity.KEY_ADAPTIVE_BITRATE, true)
                if (adaptiveSession != sample.sessionGeneration) {
                    adaptiveSession = sample.sessionGeneration
                    adaptiveQualityWarning = null
                    if (obsRouteUsesWifi == null) {
                        obsRouteUsesWifi = LocalNetworks(this).links().any { it.isDefault && it.wifi }
                    }
                    val lowFpsThreshold = when {
                        streamConfig.width >= 1920 -> 1_100_000
                        streamConfig.width >= 1280 -> 550_000
                        else -> 380_000
                    }
                    val startBitrate = startingBitrate(enabled)
                    val sessionFps = sessionFps()
                    if (sessionFps < streamConfig.fps && !screenCaptureActive && !streamConfig.requiresUsb) {
                        camera.setDynamicFps(sessionFps)
                        dynamicScaleSurface?.maxOutputFps = sessionFps
                    }
                    val allowDynamicRes = enabled && dynamicScaleSurface != null &&
                        !streamConfig.requiresUsb && !streamConfig.hdr && !screenCaptureActive
                    val baseW = activeBaseEncodeWidth.takeIf { it > 0 } ?: streamConfig.width
                    val baseH = activeBaseEncodeHeight.takeIf { it > 0 } ?: streamConfig.height
                    val supportedTiers = if (allowDynamicRes) {
                        encoder.supportedResolutionTiers(
                            portraitAwareResolutionCandidates(baseW, baseH)
                        )
                    } else null
                    adaptiveController = AdaptiveBitrateController(
                        maxBitrate = activeStreamBitrate,
                        minBitrate = minOf(250_000, activeStreamBitrate),
                        initialBitrate = startBitrate,
                        baseFps = sessionFps,
                        lowFpsBitrateThreshold = lowFpsThreshold,
                        baseWidth = if (allowDynamicRes) baseW else 0,
                        baseHeight = if (allowDynamicRes) baseH else 0,
                        supportedResolutions = supportedTiers,
                    )
                    adaptiveFailed = false
                    if (enabled && startBitrate < activeStreamBitrate) {
                        synchronized(callerLifecycleLock) {
                            if (streamClient.isCurrentSessionGeneration(sample.sessionGeneration) &&
                                !encoder.setBitrate(startBitrate)
                            ) {
                                adaptiveFailed = true
                            }
                        }
                    }
                }
                val controller = adaptiveController ?: return@execute
                val decision = controller.evaluate(sample, android.os.SystemClock.elapsedRealtime(), encoder.safetyCap)
                // Keep IDR loss recovery active even when ABR is disabled or setBitrate failed.
                if (decision.requestKeyframe) {
                    requestKeyframeThrottled(sample.sessionGeneration)
                }
                if (!enabled || adaptiveFailed) {
                    adaptiveQualityWarning = null
                    adaptiveFeedback = if (adaptiveFailed) "Encoder rejected adaptive bitrate" else "Fixed bitrate"
                    return@execute
                }
                if (decision.bitrate != null || decision.targetFps != null || decision.targetResolution != null) {
                    synchronized(callerLifecycleLock) {
                        if (streamClient.isCurrentSessionGeneration(sample.sessionGeneration)) {
                            decision.bitrate?.let { nextBitrate ->
                                if (encoder.setBitrate(nextBitrate)) {
                                    lastLearnedBitrate = nextBitrate
                                } else {
                                    adaptiveFailed = true
                                }
                            }
                            val nextFps = decision.targetFps
                            if (nextFps != null && !screenCaptureActive && !streamConfig.requiresUsb) {
                                camera.setDynamicFps(nextFps)
                                dynamicScaleSurface?.maxOutputFps = if (nextFps < streamConfig.fps) nextFps else 0
                            }
                            // Feature #3: Preflighted, EGL-paused seamless mid-stream resolution scaling
                            // with automatic rollback if swap or reconfigure fails (never freezes video!).
                            val nextRes = decision.targetResolution
                            val scaler = dynamicScaleSurface
                            if (nextRes != null && scaler != null && !screenCaptureActive && !streamConfig.requiresUsb) {
                                val prevW = encoder.currentWidth
                                val prevH = encoder.currentHeight
                                val nowMs = android.os.SystemClock.elapsedRealtime()
                                if (encoder.canReconfigureResolution(nextRes.first, nextRes.second, controller.currentBitrate)) {
                                    if (!scaler.pauseAndDetachOutput()) {
                                        // The GL command may complete after its timeout. Continuing
                                        // here could leave audio live with video paused forever.
                                        controller.rejectResolution(nowMs)
                                        handleMediaTransportFailure(sample.sessionGeneration)
                                        return@execute
                                    } else {
                                        var rollbackFailed = false
                                        val switched = runCatching {
                                            val newSurface = encoder.reconfigureResolution(
                                                nextRes.first,
                                                nextRes.second,
                                                controller.currentBitrate,
                                            )
                                            check(scaler.swapOutputSurface(newSurface, nextRes.first, nextRes.second)) {
                                                "EGL swapOutputSurface failed"
                                            }
                                            true
                                        }.getOrElse { err ->
                                            Log.w("OpenStream", "Mid-stream resolution scale failed; restoring ${prevW}x${prevH}", err)
                                            val restored = runCatching {
                                                val fallbackSurface = encoder.reconfigureResolution(
                                                    prevW, prevH, controller.currentBitrate,
                                                )
                                                scaler.swapOutputSurface(fallbackSurface, prevW, prevH)
                                            }.getOrDefault(false)
                                            if (!restored) rollbackFailed = true
                                            false
                                        }
                                        if (switched) {
                                            controller.commitResolution(nextRes.first, nextRes.second, nowMs)
                                            Log.i("OpenStream", "Seamless live resolution scale -> ${nextRes.first}x${nextRes.second}")
                                        } else {
                                            controller.rejectResolution(nowMs)
                                            if (rollbackFailed) {
                                                Log.e("OpenStream", "Resolution rollback failed; recovering session")
                                                handleMediaTransportFailure(sample.sessionGeneration)
                                            }
                                        }
                                    }
                                } else {
                                    controller.rejectResolution(nowMs)
                                }
                            }
                        }
                    }
                }
                val resNote = controller.currentResolution?.let { (w, h) ->
                    val baseW = activeBaseEncodeWidth.takeIf { it > 0 } ?: streamConfig.width
                    val baseH = activeBaseEncodeHeight.takeIf { it > 0 } ?: streamConfig.height
                    if (w != baseW || h != baseH) " · ${minOf(w, h)}p" else ""
                }.orEmpty()
                val fpsNote = if (controller.currentTargetFps < sessionFps()) " · ${controller.currentTargetFps}fps" else ""
                val reducedMode = resNote.isNotEmpty() || fpsNote.isNotEmpty()
                adaptiveQualityWarning = if (reducedMode && !adaptiveFailed &&
                    !streamConfig.requiresUsb && !screenCaptureActive
                ) {
                    val message = getString(if (obsRouteUsesWifi == true) {
                        R.string.status_wifi_limits_quality
                    } else {
                        R.string.status_network_limits_quality
                    })
                    message + resNote + fpsNote
                } else null
                adaptiveFeedback = String.format(
                    "%.1f Mbps%s%s · RTT %.0f ms · q %.0f ms%s",
                    controller.currentBitrate / 1_000_000.0,
                    resNote,
                    fpsNote,
                    sample.rttMs,
                    sample.sendBufferMs,
                    if (adaptiveFailed) " · adaptive unavailable" else " · adaptive",
                )
            } finally { adaptationPending = false }
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireStreamLocks() = synchronized(streamLocksLock) {
        if (streamWakeLock == null) {
            streamWakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenStream:ObsLive")
                ?.apply { setReferenceCounted(false); acquire() }
        }
        if (streamWifiLocks.isEmpty()) {
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            val modes = if (Build.VERSION.SDK_INT >= 34) {
                listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY)
            } else {
                listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF)
            }
            streamWifiLocks = modes.mapNotNull { mode ->
                runCatching {
                    wifi?.createWifiLock(mode, "OpenStream:ObsLive:$mode")
                        ?.apply { setReferenceCounted(false); acquire() }
                }.getOrNull()
            }
        }
    }

    private fun releaseStreamLocks() = synchronized(streamLocksLock) {
        streamWakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        streamWakeLock = null
        streamWifiLocks.forEach { lock -> runCatching { if (lock.isHeld) lock.release() } }
        streamWifiLocks = emptyList()
    }

    private fun renderStreamStats(forceFailure: Boolean = false) {
        if (activeTargetName == null) return
        val stats = streamClient.stats
        val megabits = stats.bytesSent * 8.0 / 1_000_000.0
        val qualityWarning = adaptiveQualityWarning.takeUnless { micOnlyMode || screenCaptureActive }
        fun TextView.show(value: String) { if (!TextUtils.equals(text, value)) text = value }

        if (forceFailure || stats.sendFailures > 0) {
            statusText.show("Send issue")
            statusText.setTextColor(getColor(R.color.os_warning))
            setStatusDotColor(R.color.os_warning)
        } else if (micOnlyMode) {
            if (stats.audioAccessUnitsSent == 0L) {
                statusText.show("Waiting for audio…")
                statusText.setTextColor(getColor(R.color.os_text_primary))
                setStatusDotColor(R.color.os_warning)
            } else {
                statusText.show(getString(R.string.status_live))
                statusText.setTextColor(getColor(R.color.os_text_primary))
                setStatusDotColor(if (audioSilencedBySystem) R.color.os_warning else R.color.os_live_red)
            }
            updateMicOnlySubtitle()
        } else if (stats.accessUnitsSent == 0L) {
            statusText.show("Waiting for frames…")
            statusText.setTextColor(getColor(R.color.os_text_primary))
            setStatusDotColor(R.color.os_warning)
        } else {
            statusText.show(getString(R.string.status_live))
            statusText.setTextColor(getColor(R.color.os_text_primary))
            setStatusDotColor(if (qualityWarning != null) R.color.os_warning else R.color.os_live_red)
        }

        statusDetail.show(when {
            audioSilencedBySystem -> "Microphone silenced by Android privacy switch or another app"
            qualityWarning != null && !forceFailure && stats.sendFailures == 0L -> qualityWarning
            else -> String.format(
                "%.1f Mb sent, %d errors, %s%s",
                megabits,
                stats.sendFailures,
                when {
                    micOnlyMode -> "mic only"
                    screenCaptureActive -> "screen"
                    else -> currentLens.displayName
                },
                adaptiveFeedback.takeIf { it.isNotBlank() }?.let { ", $it" }.orEmpty(),
            )
        })
    }

    // ─────────────────────────── Utilities ───────────────────────────

    private fun startPreviewIfAllowed() {
        // Coming back to a live stream. showLivePreviewAgain already moved the preview.
        if (activeTargetName != null && CameraLiveService.isRunning) return
        if (!micOnlyMode && !screenCaptureActive && !screenConsentPending && activityStarted && lifecycleStartGate.canStart() && !IrlStreamService.isLive &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            previewSurface?.isValid == true
        ) {
            configurePreviewBuffer()
            camera.startPreview()
        }
    }

    private fun requestRuntimePermissions() {
        val missing = REQUIRED_PERMISSIONS.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 100)
        }
    }

    // ─────────────────────────── Display off (screen off while streaming) ───────────────────────────

    private fun renderTally() {
        if (!::controlServer.isInitialized || !::tallyBorder.isInitialized) return
        val state = if (tallyEnabled && phoneConnected) controlServer.tally else Tally.OFF
        if (state == Tally.OFF) {
            tallyBorder.visibility = View.GONE
            return
        }
        val program = state == Tally.PROGRAM
        tallyBorder.background = GradientDrawable().apply {
            setStroke((resources.displayMetrics.density * 5).toInt(),
                if (program) 0xFFFF3030.toInt() else 0xFF26EF76.toInt())
        }
        tallyBorder.contentDescription = if (program) "OBS Program" else "OBS Preview"
        tallyBorder.alpha = if (displayOff) 0.45f else 1f
        tallyBorder.visibility = View.VISIBLE
    }

    private fun updateFramingVisibility() {
        framingGrid.visibility = if (framingGrid.enabledGuides && !displayOff && !screenCaptureActive) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun toggleDisplayOff() {
        displayOff = !displayOff
        renderTally()
        findViewById<TextView>(R.id.safetyBadge).visibility = View.GONE
        updateFramingVisibility()
        if (displayOff) {
            mainHandler.removeCallbacks(deckTicker)
            monitorAllowed = false
            micMonitor.requestStop()
            runCatching { cameraWorker.execute { micMonitor.stop() } }
            statusDot.animate().cancel(); statusDot.scaleX = 1f; statusDot.scaleY = 1f; lastDotScale = 1f
            deck.setMetersPaused(true); micOnlyWave.pause()
            // Save current brightness and dim to minimum
            originalBrightness = window.attributes.screenBrightness
            val params = window.attributes
            params.screenBrightness = 0.001f // minimum possible brightness
            window.attributes = params
            // Show black overlay smoothly to hide all UI (saves power on OLED)
            findViewById<TextView>(R.id.screenOffText).setText(if (isLiveSessionActive()) R.string.screen_off_hint else R.string.screen_off_idle)
            screenOffOverlay.alpha = 0f
            screenOffOverlay.visibility = View.VISIBLE
            setSystemBarsVisible(false)
            screenOffOverlay.animate().alpha(1f).setDuration(220L).start()
            // Ensure screen stays on even when dimmed
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            // Restore original brightness
            val params = window.attributes
            params.screenBrightness = if (originalBrightness >= 0) originalBrightness else -1f
            window.attributes = params
            setSystemBarsVisible(controlsVisible)
            screenOffOverlay.animate().alpha(0f).setDuration(200L)
                .withEndAction { screenOffOverlay.visibility = View.GONE }.start()
            // Restore keep-screen-on to user's toggle state
            if (!keepScreenOn) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            deck.setMetersPaused(false)
            refreshDeck()
            if (activityStarted) { mainHandler.removeCallbacks(deckTicker); mainHandler.post(deckTicker) }
        }
    }

    // ─────────────────────────── Port selector ───────────────────────────

    private fun changePort(newPort: Int) {
        val clamped = newPort.coerceIn(1024, 65535)
        if (clamped == currentPort) return
        // Gate restart on prior mode: never flip an active caller-mode session
        // (manual OBS connection, phoneServerRunning == false) into a listener.
        // Caller sessions keep running; the new port applies to discovery
        // advertisements and to the next listener start.
        val wasListenerMode = phoneServerRunning
        currentPort = clamped
        if (wasListenerMode) {
            // Restart the phone server on the new port
            stopPhoneServer(clearReservation = false)
        }
        // Re-create the advertiser with new port
        phoneAdvertiser.stop()
        phoneAdvertiser = createPhoneAdvertiser()
        phoneAdvertiser.start()
        if (wasListenerMode) {
            startPhoneServerIfAllowed()
        }
    }

    // ─────────────────────────── Preview aspect ratio fix ───────────────────────────

    private fun configurePreviewBuffer() {
        val manager = getSystemService(CameraManager::class.java)
        val characteristics = runCatching { manager.getCameraCharacteristics(camera.selectedCameraId()) }
            .getOrNull() ?: return
        val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        val hwLevel = characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        // LEGACY and LIMITED devices only guarantee PREVIEW + RECORD when PREVIEW stays
        // compact (<= 720p). Capping preview on those HALs prevents dual-surface session rejections.
        val maxPreviewLong = if (hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY ||
            hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED
        ) 1280 else 1920
        val maxPreviewShort = if (maxPreviewLong == 1280) 720 else 1080
        val previewSizes = sizes.filter { maxOf(it.width, it.height) <= maxPreviewLong && minOf(it.width, it.height) <= maxPreviewShort }
        val targetArea = maxPreviewLong.toLong() * maxPreviewShort
        val size = previewSizes.ifEmpty { sizes.toList() }.minWithOrNull(
            compareBy<Size> { kotlin.math.abs(it.width.toFloat() / it.height - 16f / 9f) }
                .thenBy { kotlin.math.abs(it.width.toLong() * it.height - targetArea) },
        ) ?: return
        previewSensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        previewFrontFacing = characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        previewBufferSize = size
        previewTexture?.let(::restorePreviewBuffer)
        adjustPreviewAspectRatio()
    }

    private fun restorePreviewBuffer(texture: SurfaceTexture) {
        val size = previewBufferSize ?: return
        texture.setDefaultBufferSize(size.width, size.height)
    }

    /** Keeps the picture and the stream turned the same way as the screen. */
    private fun followDisplay() {
        @Suppress("DEPRECATION")
        val next = (360 - 90 * windowManager.defaultDisplay.rotation) % 360
        if (next == deviceDegrees) return
        deviceDegrees = next
        adjustPreviewAspectRatio()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        followDisplay()
        setSystemBarsVisible(controlsVisible && !displayOff)
        findViewById<View>(R.id.mainContent).requestApplyInsets()
    }

    private fun adjustPreviewAspectRatio() {
        if (!::camera.isInitialized) return
        val transform = if (camera.supportsFrameTransform) {
            camera.frameSettings.resolve(previewSensorOrientation, deviceDegrees, previewFrontFacing)
        } else FrameTransform(previewSensorOrientation, previewFrontFacing)
        camera.frameTransform = transform
        val w = previewContainer.width
        val h = previewContainer.height
        if (w == 0 || h == 0) return

        val density = resources.displayMetrics.density
        val topZone = (44f * density).toInt()
        val bottomZone = (32f * density).toInt()
        // Sideways the picture takes the full height. Only the dial's curve reaches over it.
        val side = w > h
        val besideDeck = if (side) stableSafeRight + (74 * density).toInt() else stableSafeRight
        val availW = (w - stableSafeLeft - besideDeck).coerceAtLeast(1)
        val availH = (if (side) h else h - stableSafeTop - stableSafeBottom).coerceAtLeast(1)

        val bufferAspect = previewBufferSize?.let { it.width.toFloat() / it.height } ?: (16f / 9f)
        val previewAspect = if (transform.swapsAxes) 1f / bufferAspect else bufferAspect

        var previewW = availW
        var previewH = (previewW / previewAspect).toInt().coerceAtLeast(1)
        if (previewH > availH) {
            previewH = availH
            previewW = (previewH * previewAspect).toInt().coerceAtLeast(1)
        }

        val free = availH - previewH
        val topMargin = if (side) free / 2 else if (free >= topZone + bottomZone) {
            stableSafeTop + topZone + (free - topZone - bottomZone) / 2
        } else {
            stableSafeTop + (free / 2).coerceAtLeast(0)
        }

        // TextureView already receives the sensor orientation and selfie reflection.
        // Map the same three sensor corners to the requested output inside the fitted view.
        val native = FrameTransform(previewSensorOrientation, previewFrontFacing)
        fun corners(frame: FrameTransform): FloatArray {
            val points = FloatArray(6)
            for (i in 0..2) {
                val (x, y) = frame.outputPoint((i % 2).toFloat(), (i / 2).toFloat())
                points[2 * i] = x * previewW
                points[2 * i + 1] = y * previewH
            }
            return points
        }
        cameraPreview.setTransform(Matrix().apply {
            setPolyToPoly(corners(native), 0, corners(transform), 0, 3)
        })
        val leftMargin = stableSafeLeft + if (side) 0 else (availW - previewW) / 2
        val lp = cameraPreview.layoutParams as FrameLayout.LayoutParams
        if (lp.width == previewW && lp.height == previewH && lp.topMargin == topMargin && lp.leftMargin == leftMargin && lp.gravity == (Gravity.TOP or Gravity.LEFT)) {
            return
        }
        lp.width = previewW
        lp.height = previewH
        lp.topMargin = topMargin
        lp.leftMargin = leftMargin
        lp.gravity = Gravity.TOP or Gravity.LEFT
        cameraPreview.layoutParams = lp
        if (::framingGrid.isInitialized) {
            val glp = framingGrid.layoutParams as FrameLayout.LayoutParams
            glp.width = previewW
            glp.height = previewH
            glp.topMargin = topMargin
            glp.leftMargin = leftMargin
            glp.gravity = Gravity.TOP or Gravity.LEFT
            framingGrid.layoutParams = glp
        }
    }

    // ─────────────────────────── System bar insets (single root listener, stable insets) ───────────────────────────

    private fun setupWindowInsets() {
        val content = findViewById<View>(R.id.mainContent)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        content.setOnApplyWindowInsetsListener { _, insets ->
            val left: Int
            var top: Int
            val right: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val s = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                left = s.left; top = s.top; right = s.right; bottom = s.bottom
            } else {
                @Suppress("DEPRECATION")
                val cutout = insets.displayCutout
                @Suppress("DEPRECATION")
                left = maxOf(insets.stableInsetLeft, cutout?.safeInsetLeft ?: 0)
                @Suppress("DEPRECATION")
                top = maxOf(insets.stableInsetTop, cutout?.safeInsetTop ?: 0)
                @Suppress("DEPRECATION")
                right = maxOf(insets.stableInsetRight, cutout?.safeInsetRight ?: 0)
                @Suppress("DEPRECATION")
                bottom = maxOf(insets.stableInsetBottom, cutout?.safeInsetBottom ?: 0)
            }

            stableSafeLeft = left
            stableSafeTop = top
            stableSafeRight = right
            stableSafeBottom = bottom

            deck.setInsets(left, right, bottom)
            val side = heldSideways
            if (side) top = minOf(top, dp(8))
            // Words over the picture stay clear of the panel at its side.
            val end = if (side) deck.sideDepth(right) else right

            (topControls.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = top
                marginStart = left + dp(20)
                marginEnd = end + dp(8)
            }.also { topControls.layoutParams = it }

            (hudToast.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = top + dp(52)
                leftMargin = dp(20)
                rightMargin = dp(20) + if (side) end - left else 0
            }.also { hudToast.layoutParams = it }

            listOf(statusDetail, findViewById<View>(R.id.safetyBadge)).forEachIndexed { i, view ->
                (view.layoutParams as FrameLayout.LayoutParams).apply {
                    topMargin = top + dp(if (i == 0) 42 else 74)
                    leftMargin = left + dp(20)
                    rightMargin = end + dp(20)
                }.also { view.layoutParams = it }
            }

            (zoomLabel.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = bottom + dp(if (side) 24 else 268)
                rightMargin = if (side) end - left else 0
            }.also { zoomLabel.layoutParams = it }

            scrimTop.layoutParams = (scrimTop.layoutParams as FrameLayout.LayoutParams).apply {
                height = top + dp(92)
            }
            micOnlyOverlay.setPadding(left + dp(24), top + dp(if (side) 60 else 128), if (side) deck.sheetDepth(right) + dp(24) else right + dp(24), 0)
            findViewById<View>(R.id.micOnlyWaveSlot).let { slot ->
                slot.layoutParams = (slot.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                    height = dp(if (side) 90 else 190)
                    topMargin = dp(if (side) 20 else 40)
                }
            }
            previewPaused.setPadding(left + dp(28), top + dp(28), right + dp(28), bottom + dp(28))

            adjustPreviewAspectRatio()
            insets
        }
        content.requestApplyInsets()
    }

    companion object {
        /** Normal progress notes. They stay out of the picture unless something needs attention. */
        private val ROUTINE_DETAILS = setOf(
            "Camera preview remains active",
            "OBS accepted the source. Waiting for video to start.",
        )

        @Volatile private var activeUiInstance: MainActivity? = null

        /** Null when no computer holds this phone, as there is nobody to tell then. */
        private fun goodbye(portId: String, control: CameraControlServer) =
            control.goodbyeProof(portId)?.let { PhoneDiscoveryAdvertiser.Goodbye(portId, it) }

        private fun isListenerActiveOrRetained(generation: Long): Boolean {
            val ui = activeUiInstance
            if (ui != null) return ui.phoneServerRunning && ui.listenerGeneration == generation
            val retained = MicOnlyService.peekRetainedSession() ?: return false
            return retained.phoneServerRunning && retained.listenerGeneration == generation
        }

        private fun isPhoneConnectedOrRetained(): Boolean {
            val ui = activeUiInstance
            if (ui != null) return ui.phoneConnected
            return MicOnlyService.peekRetainedSession()?.phoneConnected ?: false
        }

        private const val LIVE_AUTO_HIDE_MS = 6_000L
        private const val RENEGOTIATE_MS = 10_000L
        private const val RECONNECT_RESERVATION_MS = 45_000L
        private const val IDENTIFY_OVERLAY_MS = 3_000L
        private const val LENS_RESTART_DELAY_MS = 500L
        private const val IRL_LIVE_RECHECK_MS = 1_000L
        private const val ABR_POLL_MS = 250L
        private const val UNIFIED_KEYFRAME_COOLDOWN_NS = 250_000_000L
        private const val LISTENER_POLL_MS = 120L
        private const val DIAL_REST_MS = 700L
        private const val LISTENER_RETRY_MS = 350L
        private const val LISTENER_STOP_TIMEOUT_MS = 2_000L
        private const val SCREEN_FRAME_REPEAT_US = 100_000L
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
        )
    }
}
