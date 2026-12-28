package dev.openstream.app

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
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
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import dev.openstream.app.camera.FrameTransform
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.hardware.camera2.CaptureRequest
import java.util.Locale
import android.media.MediaCodec
import dev.openstream.app.audio.MicOnlyService
import dev.openstream.app.camera.Camera2Controller
import dev.openstream.app.camera.CameraLens
import dev.openstream.app.control.CameraControlServer
import dev.openstream.app.control.Tally
import dev.openstream.app.control.MicOnlySwitchResult
import dev.openstream.app.discovery.DiscoveredObsDevice
import dev.openstream.app.discovery.ObsDiscoveryClient
import dev.openstream.app.discovery.PhoneDiscoveryAdvertiser
import dev.openstream.app.encoder.DynamicScaleSurface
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
import dev.openstream.app.stream.ReceiverCapabilities
import dev.openstream.app.network.MultiPathNetworkMonitor
import dev.openstream.app.network.UsbStreamRoute
import dev.openstream.app.network.HighQualityCapabilities
import org.json.JSONObject

class MainActivity : Activity() {

    // ── Views ──
    private lateinit var cameraPreview: TextureView
    @Volatile private var previewSurface: Surface? = null
    private var previewFrontFacing = false
    private var deviceDegrees = 0
    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val next = ((orientation + 45) / 90 * 90) % 360
                // Ignore jitter near the boundary between two mount positions.
                if (next == deviceDegrees || kotlin.math.abs((orientation - next + 540) % 360 - 180) > 35) return
                deviceDegrees = next
                if (camera.frameSettings.orientation.degrees == null) adjustPreviewAspectRatio()
            }
        }
    }
    private lateinit var framingGrid: FramingGridView
    private lateinit var previewContainer: FrameLayout
    private lateinit var previewPaused: View
    private lateinit var micOnlyOverlay: View
    private lateinit var micOnlySubtitle: TextView
    private lateinit var gestureLayer: View
    private lateinit var scrimTop: View
    private lateinit var scrimBottom: View
    @Volatile private var previewBufferSize: Size? = null
    @Volatile private var previewTexture: SurfaceTexture? = null
    private var previewSensorOrientation = 90
    private var stableSafeLeft = 0
    private var stableSafeTop = 0
    private var stableSafeRight = 0
    private var stableSafeBottom = 0
    private lateinit var statusCapsule: View
    private lateinit var statusTallyRing: View
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var connectedBanner: TextView
    private lateinit var statusDetail: TextView
    private lateinit var obsSlotScroll: View
    private lateinit var obsSlotList: LinearLayout
    private lateinit var qualityChip: TextView
    private lateinit var lensTrayScroll: View
    private lateinit var lensSelectorRow: LinearLayout
    private lateinit var btnStopSharingInline: TextView
    private lateinit var btnFlipCamera: ImageButton
    private lateinit var streamInfoChip: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var hudToast: TextView
    private lateinit var cleanTally: View
    private lateinit var btnProControls: TextView
    private lateinit var btnHideHud: ImageButton
    private lateinit var btnStreamSource: TextView
    private lateinit var btnKeepScreenOn: TextView
    private lateinit var btnScreenOff: TextView
    private lateinit var btnTorch: ImageButton
    private lateinit var btnSettings: ImageButton
    private lateinit var btnStop: TextView
    private lateinit var proControlsBar: LinearLayout
    private lateinit var proTabEv: TextView
    private lateinit var proTabFocus: TextView
    private lateinit var proTabWb: TextView
    private lateinit var proTabIso: TextView
    private lateinit var proTabStabilization: TextView
    private lateinit var proTabShutter: TextView
    private lateinit var proBtnReset: TextView
    private lateinit var proBtnDone: TextView
    private lateinit var proSliderRow: View
    private lateinit var proValueReadout: TextView
    private lateinit var proSeekBar: SeekBar
    private lateinit var proLockPill: TextView
    private lateinit var proWbScroll: View
    private lateinit var proWbRow: LinearLayout
    private lateinit var tallyBorder: View
    private var tallyEnabled = true
    private lateinit var screenOffOverlay: View
    private lateinit var identifyOverlay: TextView
    private lateinit var bottomControls: View
    private lateinit var topControls: View
    private var proBarOpen = false
    private var proActiveTab = ProTab.Ev
    private var lastBackLens: CameraLens = CameraLens.Back
    @Volatile private var micOnlyMode = false
    private var hudToastHideRunnable: Runnable? = null
    private val autoHideHudRunnable = Runnable {
        val enabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(SettingsActivity.KEY_AUTO_HIDE_HUD, true)
        if (enabled && isLiveSessionActive() && controlsVisible && !proBarOpen) {
            hidePreviewControls()
        }
    }

    private enum class ProTab { Ev, Focus, Wb, Iso, Shutter, Stabilization }

    // ── Core components ──
    private lateinit var camera: Camera2Controller
    private lateinit var encoder: MediaCodecVideoEncoder
    private lateinit var audioMeter: View
    private lateinit var audioLevels: android.widget.ProgressBar
    private lateinit var audioLevelText: TextView
    private val refreshAudioMeter = object : Runnable {
        override fun run() {
            val meter = audioEncoder.meter
            audioMeter.visibility = if (meter == null) View.GONE else View.VISIBLE
            if (meter != null && audioMeter.isShown) {
                meter.pollLevels()
                val rms = Math.round(meter.rmsDb).toInt()
                val peak = Math.round(meter.peakDb).toInt()
                audioLevels.progress = (60 + rms).coerceAtLeast(0)
                audioLevels.secondaryProgress = (60 + peak).coerceAtLeast(0)
                audioLevelText.text = "RMS $rms  PK $peak dBFS"
            }
            mainHandler.postDelayed(this, if (meter == null) 500L else 80L)
        }
    }

    private lateinit var audioEncoder: MediaCodecAudioEncoder
    private lateinit var streamClient: SrtStreamClient
    private lateinit var phoneAdvertiser: PhoneDiscoveryAdvertiser
    private lateinit var obsDiscoveryClient: ObsDiscoveryClient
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
    private var lastObsSlotRenderKeys: List<String>? = null
    @Volatile private var listenerThread: Thread? = null
    @Volatile private var callerConnectThread: Thread? = null
    @Volatile private var callerGeneration = 0L
    @Volatile private var pendingListenerStart = false
    @Volatile private var listenerGeneration = 0L
    @Volatile private var activityStarted = false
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
    private var liveDotAnimator: AnimatorSet? = null
    private var statusDotAnimator: ObjectAnimator? = null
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
    private val codecNegotiationGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var adaptationPending = false
    @Volatile private var adaptiveFeedback = ""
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
                if (!screenCaptureActive && !screenConsentPending && !micOnlyMode) {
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
        handlePairingIntent(intent)
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(OnboardingActivity.KEY_ONBOARDING_COMPLETED, false)) {
            window.decorView.postDelayed({ startInteractiveTour() }, 360L)
        }
    }

    private fun createObsDiscoveryClient(): ObsDiscoveryClient = ObsDiscoveryClient(
        context = applicationContext,
        onDevicesChanged = { devices ->
            currentDevices = devices
            if (activityStarted) renderObsSlots(devices)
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
        return CameraControlServer(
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
                    if (retained != null) {
                        val effectiveSlot = slotLabel.ifBlank {
                            retained.reservationState.confirmedReservation?.slotLabel.orEmpty()
                        }
                        retained.reservationState.confirm(sourceInstanceId, effectiveSlot, bitrateMbps).also { ok ->
                            if (ok) {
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
        orientationListener.enable()
        mainHandler.post(refreshAudioMeter)
        activityStarted = true
        if (!lifecycleStartGate.onStart()) return
        startActivityServices()
    }

    private fun startActivityServices() {
        if (screenCaptureActive || screenConsentPending) return
        if (!activityStarted || !lifecycleStartGate.canStart()) return
        if (blockedByIrlLive()) return
        phoneAdvertiser.start()
        obsDiscoveryClient.start()
        controlServer.start()
        multiPathMonitor?.start()
        if (micOnlyMode && !MicOnlyService.isRunning) {
            val result = MicOnlyService.startAndConfirm(this, activeTargetName)
            if (!result.started) {
                rollbackMicOnlyPromotionFailure(result.error ?: "Could not start background mic service")
            }
        }
        startPreviewIfAllowed()
        startPhoneServerIfAllowed()
    }

    override fun onResume() {
        super.onResume()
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
        showPreviewControls()
        closeProBar()
        val overlay = SpotlightTourOverlay(this)
        val steps = listOf(
            SpotlightTourOverlay.Step(
                targetView = { statusCapsule },
                title = "Connect to OBS",
                description = "Open OBS Studio, add an OpenStream source, and pick this phone over Wi‑Fi or USB. Your live status and connected OBS source appear right here.",
                nextLabel = "Next →",
                paddingDp = 6f,
                cornerRadiusDp = 22f,
            ),
            SpotlightTourOverlay.Step(
                targetView = { qualityChip },
                title = "Live Stream Profile",
                description = "Shows your active resolution, FPS, or Mic-Only mode at a glance. Tap anytime to switch profiles in Settings.",
                nextLabel = "Next →",
                paddingDp = 6f,
                cornerRadiusDp = 22f,
            ),
            SpotlightTourOverlay.Step(
                targetView = { lensTrayScroll },
                title = "Switch Lenses & Flip",
                description = "Jump between ultrawide, wide, and telephoto lenses in one tap, or use the Flip button right beside it for the front camera.",
                nextLabel = "Next →",
                paddingDp = 6f,
                cornerRadiusDp = 22f,
            ),
            SpotlightTourOverlay.Step(
                targetView = { btnProControls },
                title = "Live Pro Controls",
                description = "Adjust EV, manual focus, white balance, ISO, and shutter right over the live preview without leaving the camera.",
                nextLabel = "Next →",
                paddingDp = 6f,
                cornerRadiusDp = 16f,
            ),
            SpotlightTourOverlay.Step(
                targetView = { findViewById(R.id.bottomActionRow) },
                title = "Stream Tools",
                description = "Share your phone screen, turn the display black (Screen Off) to save OLED battery, or keep the screen awake (Stay On) while streaming.",
                nextLabel = "Next →",
                paddingDp = 6f,
                cornerRadiusDp = 16f,
            ),
            SpotlightTourOverlay.Step(
                targetView = { btnSettings },
                title = "Settings & Mic Only",
                description = "Let's open Settings to show you Stream Profiles, Mic-Only background mode, and viewfinder options.",
                nextLabel = "Open Settings →",
                paddingDp = 6f,
                cornerRadiusDp = 22f,
            ),
        )
        overlay.start(
            activity = this,
            steps = steps,
            globalOffset = 0,
            globalTotal = 8,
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
        orientationListener.disable()
        mainHandler.removeCallbacks(refreshAudioMeter)
        showPreviewControls()
        activityStarted = false
        mainHandler.removeCallbacks(irlLiveRecheck)
        if (screenCaptureActive || screenConsentPending) {
            super.onStop()
            return
        }
        if (micOnlyMode && !isFinishing) {
            // Never promote a foreground service from onStop(): Android 12+/14+ restricts
            // background FGS starts. Only refresh the already-promoted notification.
            MicOnlyService.updateNotification(this, activeTargetName)
            super.onStop()
            return
        }
        lifecycleStartGate.onStop()
        cancelLensRestart()
        stopLiveDotAnimation()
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
                if (lifecycleStartGate.finishTeardown()) {
                    mainHandler.post { startActivityServices() }
                }
            }
        }, "shinActivityStop").apply { isDaemon = true; start() }
        super.onStop()
    }

    override fun onDestroy() {
        if (activeUiInstance === this) activeUiInstance = null
        MicOnlyService.onDisconnectRequested = null
        MicOnlyService.onPromotionFailed = null
        statusDotAnimator?.cancel()
        statusDotAnimator = null
        liveDotAnimator?.cancel()
        liveDotAnimator = null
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
                    runCatching { capturedAdvertiser.stop() }
                    runCatching { capturedControl.stop() }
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
            runCatching { capturedEncoder.stop() }
            runCatching { capturedAudio.stop() }
            runCatching { capturedAdvertiser.stop() }
            runCatching { capturedControl.stop() }
        }, "shinActivityDestroy").apply { isDaemon = true; start() }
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
                updateObsGuideVisibility()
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
                                Log.e("shin", "Screen encoder failed to start", surfaceResult.exceptionOrNull())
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
                            Log.e("shin", "Screen capture failed to start", error)
                            stopScreenCapture()
                            stopStream()
                            statusText.text = "Screen sharing couldn’t start"
                            statusDetail.text = "Tap Share Screen again and approve the Android prompt."
                            startPreviewIfAllowed()
                        }
                    }
                }, "shinScreenCaptureStart").apply { isDaemon = true; start() }
            } else if (!activityStarted) {
                phoneServerRunning = false
                listenerGeneration += 1
                stopStream()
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
            proBarOpen -> closeProBar()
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
        scrimBottom = findViewById(R.id.scrimBottom)
        previewContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                adjustPreviewAspectRatio()
            }
        }
        statusCapsule = findViewById(R.id.statusCapsule)
        statusTallyRing = findViewById(R.id.statusTallyRing)
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        connectedBanner = findViewById(R.id.connectedBanner)
        audioMeter = findViewById(R.id.audioMeter)
        audioLevels = findViewById(R.id.audioLevels)
        audioLevelText = findViewById(R.id.audioLevelText)
        statusDetail = findViewById(R.id.statusDetail)
        obsSlotScroll = findViewById(R.id.obsSlotScroll)
        obsSlotList = findViewById(R.id.obsSlotList)
        qualityChip = findViewById(R.id.qualityChip)
        lensTrayScroll = findViewById(R.id.lensTrayScroll)
        lensSelectorRow = findViewById(R.id.lensSelectorRow)
        btnStopSharingInline = findViewById(R.id.btnStopSharingInline)
        btnFlipCamera = findViewById(R.id.btnFlipCamera)
        streamInfoChip = findViewById(R.id.streamInfoChip)
        zoomLabel = findViewById(R.id.zoomLabel)
        hudToast = findViewById(R.id.hudToast)
        cleanTally = findViewById(R.id.cleanTally)
        btnProControls = findViewById(R.id.btnProControls)
        btnHideHud = findViewById(R.id.btnHideHud)
        btnStreamSource = findViewById(R.id.btnStreamSource)
        btnKeepScreenOn = findViewById(R.id.btnKeepScreenOn)
        btnScreenOff = findViewById(R.id.btnScreenOff)
        btnTorch = findViewById(R.id.btnTorch)
        setTorchUi(torchOn)
        btnSettings = findViewById(R.id.btnSettings)
        btnStop = findViewById(R.id.btnStop)
        proControlsBar = findViewById(R.id.proControlsBar)
        proTabEv = findViewById(R.id.proTabEv)
        proTabFocus = findViewById(R.id.proTabFocus)
        proTabWb = findViewById(R.id.proTabWb)
        proTabIso = findViewById(R.id.proTabIso)
        proTabStabilization = findViewById(R.id.proTabStabilization)
        proTabShutter = findViewById(R.id.proTabShutter)
        proBtnReset = findViewById(R.id.proBtnReset)
        proBtnDone = findViewById(R.id.proBtnDone)
        proSliderRow = findViewById(R.id.proSliderRow)
        proValueReadout = findViewById(R.id.proValueReadout)
        proSeekBar = findViewById(R.id.proSeekBar)
        proLockPill = findViewById(R.id.proLockPill)
        proWbScroll = findViewById(R.id.proWbScroll)
        proWbRow = findViewById(R.id.proWbRow)
        tallyBorder = findViewById(R.id.tallyBorder)
        screenOffOverlay = findViewById(R.id.screenOffOverlay)
        identifyOverlay = findViewById(R.id.identifyOverlay)
        bottomControls = findViewById(R.id.bottomControls)
        topControls = findViewById(R.id.topControls)
        renderStreamSourceButton()
        renderMicOnlyUi()
        startStatusDotPulse()
    }

    private fun attachPressSpring(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80L)
                        .setInterpolator(DecelerateInterpolator()).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f).setDuration(220L)
                        .setInterpolator(OvershootInterpolator(1.4f)).start()
                }
            }
            false
        }
    }

    private fun startStatusDotPulse() {
        statusDotAnimator?.cancel()
        statusDotAnimator = ObjectAnimator.ofFloat(statusDot, "alpha", 1f, 0.45f).apply {
            duration = 2_400L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun setupButtons() {
        listOf(
            statusCapsule, qualityChip, btnTorch, btnSettings, btnHideHud,
            btnFlipCamera, btnStopSharingInline, btnStop,
            btnProControls, btnStreamSource, btnKeepScreenOn, btnScreenOff,
            proTabEv, proTabFocus, proTabWb, proTabIso, proTabShutter, proTabStabilization, proBtnReset, proBtnDone, proLockPill,
        ).forEach(::attachPressSpring)

        statusCapsule.setOnClickListener {
            showHudToast(statusDetail.text.toString())
        }
        btnHideHud.setOnClickListener { hidePreviewControls() }
        btnProControls.setOnClickListener {
            if (micOnlyMode) {
                showHudToast("Mic-Only mode active (switch profile in Settings or OBS)", isWarn = true)
                return@setOnClickListener
            }
            openProBar()
        }
        btnFlipCamera.setOnClickListener { flipFrontBackCamera() }

        proTabEv.setOnClickListener { selectProTab(ProTab.Ev) }
        proTabFocus.setOnClickListener { selectProTab(ProTab.Focus) }
        proTabWb.setOnClickListener { selectProTab(ProTab.Wb) }
        proTabIso.setOnClickListener { selectProTab(ProTab.Iso) }
        proTabStabilization.setOnClickListener { selectProTab(ProTab.Stabilization) }
        proTabShutter.setOnClickListener { selectProTab(ProTab.Shutter) }
        proBtnReset.setOnClickListener {
            camera.resetControls()
            refreshProTabUi()
            showHudToast("Camera controls reset to Auto")
        }
        proBtnDone.setOnClickListener { closeProBar() }

        val openSettings = View.OnClickListener {
            if (screenCaptureActive || screenConsentPending) {
                showHudToast("Stop screen sharing before changing settings", isWarn = true)
                return@OnClickListener
            }
            val intent = Intent(this, SettingsActivity::class.java).putExtra("cameraId", camera.selectedCameraId())
            startActivity(intent)
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
        qualityChip.setOnClickListener(openSettings)
        btnSettings.setOnClickListener(openSettings)

        val handleShareAction = View.OnClickListener {
            if (micOnlyMode) {
                showHudToast("Exit Mic-Only mode before sharing screen", isWarn = true)
                return@OnClickListener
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
                    .setMessage("Everything you share is sent to the connected OBS computer. Audio uses the microphone when enabled. Other apps' playback audio is not captured. Stop from the notification or Stop Sharing.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Choose screen") { _, _ ->
                        screenConsentPending = true
                        screenConsentListenerGen = listenerGeneration
                        screenConsentCallerGen = callerGeneration
                        screenConsentEncoder = encoder
                        @Suppress("DEPRECATION")
                        startActivityForResult(screenCapture.consentIntent(), 402)
                    }.show()
            }
        }
        btnStreamSource.setOnClickListener(handleShareAction)
        btnStopSharingInline.setOnClickListener(handleShareAction)

        btnKeepScreenOn.setOnClickListener { toggleKeepScreenOn() }
        btnScreenOff.setOnClickListener { toggleDisplayOff() }
        btnTorch.setOnClickListener {
            toggleTorch()
            scheduleLiveAutoHideIfEligible()
        }
        btnStop.setOnClickListener {
            if (micOnlyMode) {
                setMicOnlyMode(false, fromObs = false)
            }
            stopPhoneServer(clearReservation = true)
            startPreviewIfAllowed()
            pendingListenerStart = true
        }

        // Tap the screen-off overlay to re-enable display and restore HUD
        screenOffOverlay.setOnClickListener {
            toggleDisplayOff()
            showPreviewControls()
        }
    }

    // ─────────────────────────── Live Inline Pro Controls Bar ───────────────────────────

    private fun openProBar() {
        if (proBarOpen) return
        proBarOpen = true
        cancelLiveAutoHide()
        selectProTab(proActiveTab)
        bottomControls.animate().cancel()
        bottomControls.animate().alpha(0f).translationY(20f * resources.displayMetrics.density).setDuration(160L)
            .withEndAction { if (proBarOpen) bottomControls.visibility = View.INVISIBLE }.start()
        proControlsBar.animate().cancel()
        proControlsBar.alpha = 0f
        proControlsBar.translationY = 24f * resources.displayMetrics.density
        proControlsBar.visibility = View.VISIBLE
        proControlsBar.animate().alpha(1f).translationY(0f).setDuration(220L)
            .setInterpolator(PathInterpolator(0.16f, 1f, 0.3f, 1f)).start()
    }

    private fun closeProBar() {
        if (!proBarOpen && proControlsBar.visibility != View.VISIBLE) return
        proBarOpen = false
        proControlsBar.animate().cancel()
        proControlsBar.animate().alpha(0f).translationY(24f * resources.displayMetrics.density).setDuration(160L)
            .withEndAction { if (!proBarOpen) proControlsBar.visibility = View.GONE }.start()
        if (controlsVisible) {
            bottomControls.animate().cancel()
            bottomControls.visibility = View.VISIBLE
            bottomControls.animate().alpha(1f).translationY(0f).setDuration(200L)
                .setInterpolator(PathInterpolator(0.16f, 1f, 0.3f, 1f)).start()
        }
        scheduleLiveAutoHideIfEligible()
    }

    private fun selectProTab(tab: ProTab) {
        proActiveTab = tab
        val tabs = listOf(
            ProTab.Ev to proTabEv,
            ProTab.Focus to proTabFocus,
            ProTab.Wb to proTabWb,
            ProTab.Iso to proTabIso,
            ProTab.Stabilization to proTabStabilization,
            ProTab.Shutter to proTabShutter,
        )
        tabs.forEach { (t, view) ->
            val selected = t == tab
            view.isSelected = selected
            view.setTextColor(getColor(if (selected) R.color.os_accent_on else R.color.os_text_secondary))
        }
        refreshProTabUi()
    }

    private fun refreshProTabUi() {
        val caps = camera.controlCapabilities
        val state = camera.controlState
        bindFrameControls(requireViewById<LinearLayout>(R.id.frameControls), camera)
        proSeekBar.setOnSeekBarChangeListener(null)

        when (proActiveTab) {
            ProTab.Ev -> {
                proSliderRow.visibility = View.VISIBLE
                proWbScroll.visibility = View.GONE
                val range = (caps.exposureMax - caps.exposureMin).coerceAtLeast(0)
                proSeekBar.max = range
                proSeekBar.progress = (state.exposureCompensation - caps.exposureMin).coerceIn(0, range)
                proSeekBar.isEnabled = range > 0 && state.exposureTimeNs == null
                proValueReadout.text = String.format(Locale.ROOT, "%+.1f EV", state.exposureCompensation * caps.exposureStep)
                proSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                        val steps = value + caps.exposureMin
                        proValueReadout.text = String.format(Locale.ROOT, "%+.1f EV", steps * caps.exposureStep)
                        if (user) camera.setExposureCompensation(steps)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                })
                bindProLockPill("AE LOCK", caps.aeLock, state.aeLocked) { next ->
                    camera.setAeLock(next)
                    refreshProTabUi()
                }
            }
            ProTab.Focus -> {
                proSliderRow.visibility = View.VISIBLE
                proWbScroll.visibility = View.GONE
                proSeekBar.max = 1000
                proSeekBar.isEnabled = caps.focusMaxDiopters > 0f
                proSeekBar.progress = if (caps.focusMaxDiopters > 0f) {
                    ((state.focusDiopters ?: 0f) / caps.focusMaxDiopters * 1000f).toInt().coerceIn(0, 1000)
                } else 0
                proValueReadout.text = state.focusDiopters?.let {
                    String.format(Locale.ROOT, "%.1f D", it)
                } ?: "AUTO"
                proSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                        val diopters = value / 1000f * caps.focusMaxDiopters
                        proValueReadout.text = String.format(Locale.ROOT, "%.1f D", diopters)
                        if (user) camera.setManualFocus(diopters)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                })
                bindProLockPill("AF LOCK", caps.focusLock, state.focusLocked) { next ->
                    camera.setFocusLock(next)
                    refreshProTabUi()
                }
            }
            ProTab.Iso -> {
                proSliderRow.visibility = View.VISIBLE
                proWbScroll.visibility = View.GONE
                val supported = caps.isoMax > caps.isoMin && caps.exposureTimeMaxNs > 0L
                val span = (caps.isoMax - caps.isoMin).coerceAtLeast(1)
                proSeekBar.max = 100
                proSeekBar.isEnabled = supported
                val currentIso = state.sensitivityIso ?: caps.isoMin
                proSeekBar.progress = if (supported) {
                    (((currentIso - caps.isoMin).toFloat() / span) * 100f).toInt().coerceIn(0, 100)
                } else 0
                proValueReadout.text = state.sensitivityIso?.let { "ISO $it" } ?: "AUTO"
                val defaultShutterNs = (1_000_000_000L / (streamConfig.fps * 2))
                    .coerceIn(caps.exposureTimeMinNs.coerceAtLeast(1L), caps.exposureTimeMaxNs.coerceAtLeast(1L))
                proSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                        val isoVal = caps.isoMin + ((value / 100f) * span).toInt()
                        proValueReadout.text = "ISO $isoVal"
                        if (user && supported) {
                            camera.setManualExposure(state.exposureTimeNs ?: defaultShutterNs, isoVal)
                        }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                })
                bindProLockPill("AUTO", supported, state.sensitivityIso == null) { _ ->
                    camera.setManualExposure(null, null)
                    refreshProTabUi()
                }
            }
            ProTab.Shutter -> {
                proSliderRow.visibility = View.VISIBLE
                proWbScroll.visibility = View.GONE
                val minNs = caps.exposureTimeMinNs.coerceAtLeast(100_000L)
                val maxNs = caps.exposureTimeMaxNs.coerceAtLeast(minNs)
                val supported = caps.exposureTimeMaxNs > caps.exposureTimeMinNs && caps.isoMax > 0
                val presetsNs = listOf(
                    1_000_000_000L / 1000L,
                    1_000_000_000L / 500L,
                    1_000_000_000L / 250L,
                    1_000_000_000L / 120L,
                    1_000_000_000L / 60L,
                    1_000_000_000L / 30L,
                ).filter { it in minNs..maxNs }.ifEmpty { listOf(minNs) }
                proSeekBar.max = (presetsNs.size - 1).coerceAtLeast(0)
                proSeekBar.isEnabled = supported && presetsNs.size > 1
                val curIdx = state.exposureTimeNs?.let { cur ->
                    presetsNs.indices.minByOrNull { kotlin.math.abs(presetsNs[it] - cur) }
                } ?: (presetsNs.size / 2)
                proSeekBar.progress = curIdx.coerceIn(0, proSeekBar.max)
                fun fmtShutter(ns: Long): String = "1/${(1_000_000_000L / ns.coerceAtLeast(1L)).coerceAtLeast(1L)}s"
                proValueReadout.text = state.exposureTimeNs?.let(::fmtShutter) ?: "AUTO"
                val defaultIso = (state.sensitivityIso ?: ((caps.isoMin + caps.isoMax) / 4).coerceIn(caps.isoMin, caps.isoMax))
                proSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                        val ns = presetsNs[value.coerceIn(0, presetsNs.lastIndex)]
                        proValueReadout.text = fmtShutter(ns)
                        if (user && supported) {
                            camera.setManualExposure(ns, defaultIso)
                        }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar?) = Unit
                })
                bindProLockPill("AUTO", supported, state.exposureTimeNs == null) { _ ->
                    camera.setManualExposure(null, null)
                    refreshProTabUi()
                }
            }
            ProTab.Stabilization -> {
                proSliderRow.visibility = View.GONE
                proWbScroll.visibility = View.VISIBLE
                proWbRow.bindStabilization(camera)
            }
            ProTab.Wb -> {
                proSliderRow.visibility = View.GONE
                proWbScroll.visibility = View.VISIBLE
                proWbRow.removeAllViews()
                val density = resources.displayMetrics.density
                val monoFont = resources.getFont(R.font.geist_mono)
                val names = mapOf(
                    CaptureRequest.CONTROL_AWB_MODE_AUTO to "AUTO",
                    CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to "DAY",
                    CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "CLOUD",
                    CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to "WARM",
                    CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to "FLUOR",
                    CaptureRequest.CONTROL_AWB_MODE_SHADE to "SHADE",
                )
                val modes = caps.whiteBalanceModes.filter { names.containsKey(it) }
                modes.forEach { mode ->
                    val active = state.whiteBalanceMode == mode
                    val pill = TextView(this).apply {
                        text = names.getValue(mode)
                        textSize = 11f
                        typeface = monoFont
                        gravity = Gravity.CENTER
                        setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                        setBackgroundResource(if (active) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
                        setTextColor(getColor(if (active) R.color.os_accent_on else R.color.os_text_secondary))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            camera.setWhiteBalance(mode)
                            refreshProTabUi()
                        }
                    }
                    proWbRow.addView(pill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (34 * density).toInt()).apply {
                        marginEnd = (6 * density).toInt()
                    })
                }
                if (caps.awbLock) {
                    val lockBtn = TextView(this).apply {
                        text = if (state.awbLocked) "LOCKED" else "LOCK"
                        textSize = 11f
                        typeface = monoFont
                        gravity = Gravity.CENTER
                        setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                        setBackgroundResource(if (state.awbLocked) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
                        setTextColor(getColor(if (state.awbLocked) R.color.os_accent_on else R.color.os_brand_orange_hi))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            camera.setAwbLock(!state.awbLocked)
                            refreshProTabUi()
                        }
                    }
                    proWbRow.addView(lockBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (34 * density).toInt()))
                }
            }
        }
    }

    private fun bindProLockPill(label: String, supported: Boolean, active: Boolean, onToggle: (Boolean) -> Unit) {
        proLockPill.visibility = View.VISIBLE
        proLockPill.text = label
        proLockPill.isEnabled = supported
        proLockPill.alpha = if (supported) 1f else 0.38f
        proLockPill.setBackgroundResource(if (active) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
        proLockPill.setTextColor(getColor(if (active) R.color.os_accent_on else R.color.os_text_secondary))
        proLockPill.setOnClickListener { if (supported) onToggle(!active) }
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
            }, "shinMicOnlyPromote").apply { isDaemon = true; start() }
            return
        }
        commitMicOnlyMode(false, fromObs)
    }

    private fun commitMicOnlyMode(enabled: Boolean, fromObs: Boolean) {
        val wasConnected = phoneConnected
        micOnlyMode = enabled
        audioSilencedBySystem = false
        getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(SettingsActivity.KEY_MIC_ONLY_MODE, enabled)
            .apply()
        streamClient.setAudioOnly(enabled)
        if (enabled) {
            closeProBar()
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
                Thread({ runCatching { streamClient.disconnect() } }, "shinMicOnlyRenegotiate")
                    .apply { isDaemon = true; start() }
            } else if (!phoneServerRunning) {
                startPhoneServerIfAllowed()
            }
            showHudToast(if (fromObs) "OBS switched to Mic-Only mode" else "Mic-Only enabled · runs in background")
        } else {
            MicOnlyService.stop(this)
            micOnlyOverlay.animate().alpha(0f).setDuration(180L)
                .withEndAction { if (!micOnlyMode) micOnlyOverlay.visibility = View.GONE }.start()
            startPreviewIfAllowed()
            if (wasConnected) {
                // Renegotiate SRT so OBS probes the restored Video + Audio program cleanly.
                firstMediaFrameSent = false
                phoneConnected = false
                Thread({ runCatching { streamClient.disconnect() } }, "shinVideoRenegotiate")
                    .apply { isDaemon = true; start() }
            } else if (!phoneServerRunning) {
                startPhoneServerIfAllowed()
            }
            showHudToast(if (fromObs) "OBS restored camera video" else "Camera restored")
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
        stopPhoneServer(clearReservation = true)
        if (activityStarted) {
            startPreviewIfAllowed()
            pendingListenerStart = true
        }
    }

    private fun updateMicOnlySubtitle() {
        if (!::micOnlySubtitle.isInitialized) return
        val notificationsBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        micOnlySubtitle.text = when {
            audioSilencedBySystem ->
                "Microphone silenced by Android privacy switch or another app"
            notificationsBlocked ->
                "Notifications blocked · use Disconnect below or allow notifications"
            isLiveSessionActive() ->
                "Camera off · streaming microphone to ${activeTargetName ?: "OBS"}"
            else ->
                "Camera off · mic active in background for OBS"
        }
    }

    private fun renderMicOnlyUi() {
        if (!::lensTrayScroll.isInitialized) return
        if (micOnlyMode) {
            lensTrayScroll.visibility = View.GONE
            btnFlipCamera.visibility = View.GONE
            btnTorch.visibility = View.GONE
        } else {
            if (!screenCaptureActive) {
                lensTrayScroll.visibility = View.VISIBLE
            }
            btnFlipCamera.visibility = if (availableLenses.any { it.isFrontFacing } && availableLenses.any { it.isBackFacing }) {
                View.VISIBLE
            } else View.GONE
            btnTorch.visibility = if (currentLens.isFrontFacing) View.GONE else View.VISIBLE
        }
    }

    private fun flipFrontBackCamera() {
        if (micOnlyMode || screenCaptureActive) return
        val target = if (currentLens.isFrontFacing) {
            lastBackLens.takeIf { it in availableLenses }
                ?: availableLenses.firstOrNull { it.isBackFacing }
        } else {
            lastBackLens = currentLens
            availableLenses.firstOrNull { it.isFrontFacing }
        } ?: return
        btnFlipCamera.animate().rotationBy(180f).setDuration(260L)
            .setInterpolator(PathInterpolator(0.16f, 1f, 0.3f, 1f)).start()
        selectLens(target)
    }

    private fun showHudToast(message: String, isWarn: Boolean = false) {
        if (message.isBlank()) return
        if (!controlsVisible) {
            if (!isWarn) return
            showPreviewControls()
        }
        hudToastHideRunnable?.let(mainHandler::removeCallbacks)
        hudToast.text = message
        hudToast.setTextColor(getColor(if (isWarn) R.color.os_warning else R.color.os_text_secondary))
        val slideOffset = -6f * resources.displayMetrics.density
        hudToast.animate().cancel()
        if (hudToast.visibility != View.VISIBLE) {
            hudToast.alpha = 0f
            hudToast.translationY = slideOffset
            hudToast.visibility = View.VISIBLE
        }
        hudToast.animate()
            .alpha(1f)
            .translationY(0f)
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
            .show()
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
            val cap = thermalSafety.bitrateCap(activeStreamBitrate, live && !micOnlyMode)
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
        val hidden = (displayOff && !state.autoDimmed) ||
            (!controlsVisible && state.tier == ThermalTier.NOMINAL)
        badge.visibility = if (hidden) View.GONE else View.VISIBLE
        badge.setTextColor(when (state.tier) {
            ThermalTier.NOMINAL -> getColor(R.color.os_success)
            ThermalTier.WARM -> getColor(R.color.os_warning)
            ThermalTier.HOT -> getColor(R.color.os_live_red)
            ThermalTier.CRITICAL -> 0xffff5252.toInt()
        })
        badge.text = buildList {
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
    }

    private fun createPhoneAdvertiser(): PhoneDiscoveryAdvertiser = PhoneDiscoveryAdvertiser(
        context = applicationContext,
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
        )
    }

    private fun createCameraController(): Camera2Controller = Camera2Controller(
        context = applicationContext,
        previewSurfaceProvider = { checkNotNull(previewSurface) },
        preparePreviewBuffer = { previewTexture?.let(::restorePreviewBuffer) },
        isScreenCaptureActive = { screenCaptureActive },
        lensProvider = { currentLens },
        targetFps = streamConfig.fps,
    ).apply {
        cameraTransformsAvailable = !streamConfig.hdr
        onFrameSettingsChanged = {
            mainHandler.post {
                adjustPreviewAspectRatio()
                if (proBarOpen) bindFrameControls(requireViewById<LinearLayout>(R.id.frameControls), camera)
            }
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
                    focusIndicator.backgroundTintList = getColorStateList(R.color.os_brand_orange_hi)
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
                            focusIndicator.backgroundTintList = getColorStateList(R.color.os_success)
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
                    showHudToast("Tap to focus unavailable in this mode")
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
        if (!isLiveSessionActive() || !controlsVisible || proBarOpen) return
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

    private fun setSystemBarsVisible(visible: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = window.insetsController ?: return
            controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (visible) {
                controller.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            } else {
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (visible) {
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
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
        if (!controlsVisible) return
        controlsVisible = false
        val dyTop = -12f * resources.displayMetrics.density
        val dyBottom = 16f * resources.displayMetrics.density
        val hideEase = PathInterpolator(0.4f, 0f, 1f, 1f)
        listOf(topControls, scrimTop).forEach { v ->
            v.animate().cancel()
            v.animate().alpha(0f).translationY(dyTop).setDuration(180L).setInterpolator(hideEase)
                .withEndAction { if (!controlsVisible) v.visibility = View.INVISIBLE }.start()
        }
        listOf(bottomControls, scrimBottom).forEach { v ->
            v.animate().cancel()
            v.animate().alpha(0f).translationY(dyBottom).setDuration(180L).setInterpolator(hideEase)
                .withEndAction { if (!controlsVisible) v.visibility = View.INVISIBLE }.start()
        }
        topControls.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        bottomControls.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        setSystemBarsVisible(false)
        if (isLiveSessionActive()) {
            cleanTally.animate().cancel()
            cleanTally.alpha = 0f
            cleanTally.visibility = View.VISIBLE
            cleanTally.animate().alpha(1f).setStartDelay(180L).setDuration(200L).start()
        }
    }

    private fun showPreviewControls() {
        cancelLiveAutoHide()
        val showEase = PathInterpolator(0.16f, 1f, 0.3f, 1f)
        controlsVisible = true
        setSystemBarsVisible(true)
        cleanTally.animate().cancel()
        if (cleanTally.visibility == View.VISIBLE) {
            cleanTally.animate().alpha(0f).setDuration(120L)
                .withEndAction { if (controlsVisible) cleanTally.visibility = View.GONE }.start()
        }
        topControls.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        bottomControls.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        listOf(topControls, scrimTop).forEach { v ->
            v.animate().cancel()
            v.visibility = View.VISIBLE
            v.animate().alpha(1f).translationY(0f).setDuration(240L).setInterpolator(showEase).start()
        }
        listOf(bottomControls, scrimBottom).forEach { v ->
            v.animate().cancel()
            v.visibility = View.VISIBLE
            v.animate().alpha(1f).translationY(0f).setStartDelay(20L).setDuration(240L).setInterpolator(showEase).start()
        }
        scheduleLiveAutoHideIfEligible()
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
        lensSelectorRow.removeAllViews()
        val density = resources.displayMetrics.density
        val btnHeight = (34 * density).toInt()
        val minBtnWidth = (44 * density).toInt()
        val hPad = (12 * density).toInt()
        val gap = (2 * density).toInt()
        val monoFont = resources.getFont(R.font.geist_mono)
        if (currentLens.isBackFacing) {
            lastBackLens = currentLens
        }
        // Show only back zoom lenses in the capsule (or a clean FRONT pill on front cam);
        // front/back switching lives in the dedicated Flip button right beside it!
        val shownLenses = if (currentLens.isFrontFacing) {
            listOf(currentLens)
        } else {
            availableLenses.filter { it.isBackFacing }.ifEmpty { listOf(currentLens) }
        }
        for ((index, lens) in shownLenses.withIndex()) {
            val selected = (lens == currentLens)
            val btn = TextView(this).apply {
                text = if (lens.isFrontFacing) "FRONT" else lens.shortLabel
                textSize = 11.5f
                typeface = monoFont
                gravity = Gravity.CENTER
                minWidth = minBtnWidth
                setPadding(hPad, 0, hPad, 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    btnHeight,
                ).apply {
                    if (index < shownLenses.lastIndex) {
                        marginEnd = gap
                    }
                }
                setBackgroundResource(R.drawable.bg_lens_item)
                isSelected = selected
                setTextColor(
                    if (selected) getColor(R.color.os_accent_on)
                    else getColor(R.color.os_text_secondary)
                )
                attachPressSpring(this)
                setOnClickListener {
                    selectLens(lens)
                    scheduleLiveAutoHideIfEligible()
                }
            }
            lensSelectorRow.addView(btn)
        }
        renderMicOnlyUi()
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
            Log.e("shin", "Lens switch failed", error)
            statusDetail.text = "Couldn’t open ${lens.displayName}. Try another lens."
        }
        // If we were streaming, re-create the encoder and re-attach after the camera settles.
        // MediaCodecList probing is heavy; never run encoder.start() on the UI thread.
        if (wasStreaming) {
            cancelLensRestart()
            val restart = Runnable {
                lensRestartRunnable = null
                if (!activityStarted || activeTargetName == null) return@Runnable
                Thread({
                    val result = runCatching {
                        // Single-flight with caller/listener paths via callerLifecycleLock.
                        synchronized(callerLifecycleLock) {
                            adaptiveSession = -1L
                            startCameraAndEncoderLocked(startAudio = false)
                        }
                    }
                    result.onFailure { e ->
                        Log.e("shin", "Failed to restart encoder after lens switch", e)
                        mainHandler.post {
                            statusText.text = "Video couldn’t restart"
                            statusDetail.text = "Try another lens or choose a lower video quality in Settings."
                        }
                    }
                }, "shinLensRestart").apply { isDaemon = true; start() }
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
        if (keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnKeepScreenOn.text = "STAY ON ✓"
            btnKeepScreenOn.setBackgroundResource(R.drawable.bg_hud_pill_active)
            btnKeepScreenOn.setTextColor(getColor(R.color.os_accent_on))
            btnKeepScreenOn.compoundDrawableTintList = getColorStateList(R.color.os_accent_on)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnKeepScreenOn.text = "STAY ON"
            btnKeepScreenOn.setTextColor(getColor(R.color.os_text_secondary))
            btnKeepScreenOn.compoundDrawableTintList = getColorStateList(R.color.os_accent_dim)
            btnKeepScreenOn.setBackgroundResource(R.drawable.bg_hud_pill)
        }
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
        btnTorch.contentDescription = getString(if (enabled) R.string.torch_turn_off else R.string.torch_turn_on)
        btnTorch.setBackgroundResource(if (enabled) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
        btnTorch.imageTintList = getColorStateList(if (enabled) R.color.os_accent_on else R.color.os_accent_dim)
    }

    // ─────────────────────────── Zoom ───────────────────────────

    private fun showZoomLabel(zoom: Float) {
        zoomLabel.text = String.format("%.1f×", zoom)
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
            qualityChip.text = "MIC ONLY"
            return
        }
        val resLabel = when (streamConfig.height) {
            2160 -> "4K"
            else -> "${streamConfig.height}p"
        }
        val modeSuffix = buildString {
            if (streamConfig.hdr) append(" · HDR")
            else if (streamConfig.requiresUsb) append(" · USB")
        }
        qualityChip.text = "$resLabel${streamConfig.fps}$modeSuffix"
    }

    private fun setStatusDotColor(colorRes: Int) {
        if (!::statusDot.isInitialized) return
        statusDot.backgroundTintList = getColorStateList(colorRes)
    }

    private fun renderStreamSourceButton() {
        updateFramingVisibility()
        if (!::btnStreamSource.isInitialized) return
        if (screenCaptureActive) {
            btnStreamSource.text = "STOP"
            btnStreamSource.setBackgroundResource(R.drawable.bg_hud_pill_active)
            btnStreamSource.setTextColor(getColor(R.color.os_accent_on))
            btnStreamSource.compoundDrawableTintList = getColorStateList(R.color.os_accent_on)
            lensTrayScroll.visibility = View.GONE
            btnStopSharingInline.visibility = View.VISIBLE
        } else {
            btnStreamSource.text = "SHARE"
            btnStreamSource.setBackgroundResource(R.drawable.bg_hud_pill)
            btnStreamSource.setTextColor(getColor(R.color.os_text_secondary))
            btnStreamSource.compoundDrawableTintList = getColorStateList(R.color.os_accent_dim)
            if (!micOnlyMode) lensTrayScroll.visibility = View.VISIBLE
            btnStopSharingInline.visibility = View.GONE
        }
    }

    private fun renderObsSlots(devices: List<DiscoveredObsDevice>) {
        if (!::obsSlotList.isInitialized) return
        val renderKeys = devices.map { device ->
            "${device.sourceInstanceId}|${device.displayLabel}|${device.isUsb}|${device.bitrateMbps}|${slotAvailabilityLabel(device, advertisedReservationId == device.sourceInstanceId)}"
        }
        val shouldHide = devices.isEmpty() || phoneConnected
        obsSlotScroll.visibility = if (shouldHide) View.GONE else View.VISIBLE
        if (renderKeys == lastObsSlotRenderKeys) return
        lastObsSlotRenderKeys = renderKeys
        obsSlotList.removeAllViews()
        if (devices.isEmpty()) return

        val density = resources.displayMetrics.density
        val hPad = (12f * density).toInt()
        val vPad = (6f * density).toInt()
        val gap = (6f * density).toInt()
        devices.forEachIndexed { index, device ->
            val isReservedForThisPhone = advertisedReservationId == device.sourceInstanceId
            val enabled = !device.busy || isReservedForThisPhone
            val pill = TextView(this).apply {
                val transportBadge = if (device.isUsb) " · USB" else ""
                text = "${device.displayLabel}$transportBadge · ${slotAvailabilityLabel(device, isReservedForThisPhone)}"
                textSize = 11f
                typeface = runCatching { resources.getFont(R.font.geist_mono) }.getOrDefault(Typeface.MONOSPACE)
                gravity = Gravity.CENTER
                setPadding(hPad, vPad, hPad, vPad)
                setBackgroundResource(if (isReservedForThisPhone) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
                setTextColor(
                    if (isReservedForThisPhone) getColor(R.color.os_accent_on)
                    else if (enabled) getColor(R.color.os_text_primary)
                    else getColor(R.color.os_text_tertiary),
                )
                alpha = if (enabled) 1f else 0.55f
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index < devices.lastIndex) marginEnd = gap
                }
                attachPressSpring(this)
                setOnClickListener { reserveForSlot(device) }
            }
            obsSlotList.addView(pill)
        }
    }

    private fun reserveForSlot(device: DiscoveredObsDevice) {
        if (device.busy && advertisedReservationId != device.sourceInstanceId) {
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

    private fun updateObsGuideVisibility() {
        if (::obsSlotScroll.isInitialized) {
            obsSlotScroll.visibility = if (currentDevices.isEmpty() || phoneConnected) View.GONE else View.VISIBLE
        }
    }

    private fun handlePairingIntent(intent: Intent?) {
        val uri: Uri = intent?.data ?: return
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
        if (blockedByIrlLive()) return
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
                Log.e("shin", "Could not start OBS stream", error)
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
        }, "shinPhoneSrtCaller").apply {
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
        if (!streamConfig.requiresUsb) {
            streamClient.requiredLocalAddress = null
            streamClient.requiredInterfaceName = null
            streamClient.requiredPeerAddress = null
            val peerLacksHevc = streamConfig.codecPreference == dev.openstream.app.encoder.CodecPreference.HevcSdr &&
                !ReceiverCapabilities.supportsCodec(capabilities, "video/hevc")
            if (forceAvcForPeer != peerLacksHevc) {
                forceAvcForPeer = peerLacksHevc
                var restartPendingListener = false
                synchronized(callerLifecycleLock) {
                    codecNegotiationGeneration.incrementAndGet()
                    if (activeTargetName == null) {
                        encoder.stop()
                        encoder = createVideoEncoder(activeStreamBitrate)
                        restartPendingListener = phoneServerRunning && !phoneConnected
                    }
                }
                // Restart a pending SRT listener so its native MPEG-TS PMT is
                // reconstructed for the newly negotiated AVC MIME.
                if (restartPendingListener) {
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
        val micEnabled = requiredForMicOnly || getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, true)
        if (!micEnabled) {
            Log.i("shin", "Microphone disabled in settings; streaming video without audio")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (requiredForMicOnly) {
                throw IllegalStateException("Microphone permission not granted")
            }
            Log.i("shin", "Microphone permission not granted; streaming video without audio")
            return
        }
        if (requiredForMicOnly) {
            audioEncoder.start()
        } else {
            runCatching { audioEncoder.start() }.onFailure { e ->
                Log.w("shin", "Audio encoder start failed; continuing video-only", e)
            }
        }
    }

    private fun startPhoneServerIfAllowed() {
        if (!activityStarted || !lifecycleStartGate.canStart()) return
        if (IrlStreamService.isLive) return
        if (phoneServerRunning) return
        if (listenerThread?.isAlive == true) {
            pendingListenerStart = true
            Log.w("shin", "Previous SRT listener is still stopping; not starting another")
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
        updateObsGuideVisibility()
        renderDisconnectVisibility()

        val appCtx = applicationContext
        val capturedClient = streamClient
        val capturedAudio = audioEncoder
        val capturedPort = currentPort
        val capturedConfig = streamConfig

        val thread = Thread({
            try {
                while (isListenerActiveOrRetained(generation)) {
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
                    val listenResult = runCatching {
                        val (resolvedMime, negotiationGen) = uiForLoop?.let { ui ->
                            synchronized(ui.callerLifecycleLock) {
                                val gen = ui.codecNegotiationGeneration.get()
                                val mime = ui.encoder.resolvedCodecMime().also { ui.activeSessionMime = it }
                                mime to gen
                            }
                        } ?: ("video/avc" to 0L)
                        capturedClient.listen(
                            url = listenUrl,
                            codecMime = resolvedMime,
                            width = loopConfig.width,
                            height = loopConfig.height,
                            fps = loopConfig.fps,
                            audioOnly = loopMicOnly,
                            shouldContinue = {
                                uiForLoop == null || uiForLoop.codecNegotiationGeneration.get() == negotiationGen
                            },
                        )
                        if (!isListenerActiveOrRetained(generation)) {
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

                        while (isListenerActiveOrRetained(generation) && isPhoneConnectedOrRetained()) {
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

                    val startupError = listenResult.exceptionOrNull()
                    val uiAfter = activeUiInstance
                    if (startupError != null && isListenerActiveOrRetained(generation)) {
                        Log.w("shin", "OBS listener attempt failed", startupError)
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
        }, "shinPhoneSrtListener").apply {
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
                Log.w("shin", "SRT listener did not stop within ${LISTENER_STOP_TIMEOUT_MS}ms")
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
                        statusText.text = getString(R.string.status_stopped)
                        statusDetail.text = "Camera preview remains active"
                    }
                }
            }
            mainHandler.post {
                hideLiveState()
                if (pendingListenerStart) startPhoneServerIfAllowed()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread({ blockingWork() }, "shinStopServer").apply { isDaemon = true; start() }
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
    }

    private fun stopActiveEncoding(updateStatus: Boolean = true) {
        cancelLensRestart()
        stopScreenCapture()
        camera.stopStreaming()
        releaseDynamicScalerLocked()
        encoder.stop()
        audioEncoder.stop()
        releaseStreamLocks()
        if (updateStatus) {
            statusText.text = getString(R.string.status_stopped)
            statusDetail.text = "Camera preview remains active"
        }
    }

    private fun startingBitrate(enabled: Boolean): Int =
        if (enabled) lastLearnedBitrate?.coerceIn(250_000, activeStreamBitrate) ?: activeStreamBitrate
        else activeStreamBitrate

    private fun startCameraAndEncoderLocked(startAudio: Boolean = true) {
        releaseDynamicScalerLocked()
        encoder.pinSessionMime(activeSessionMime)
        encoder.start()
        val abrEnabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(SettingsActivity.KEY_ADAPTIVE_BITRATE, true)
        // Before Camera2 can feed the first IDR, restore the rate learned on
        // this reservation. The first ABR tick retries if the codec isn't ready.
        if (abrEnabled && !streamConfig.requiresUsb) {
            val initialRate = startingBitrate(abrEnabled)
            if (initialRate < activeStreamBitrate) encoder.setBitrate(initialRate)
        }
        camera.faceDetectEnabled = encoder.isRoiSupported
        camera.streamAspectRatio = streamConfig.width.toFloat() / streamConfig.height.coerceAtLeast(1)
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
                        Log.e("shin", "DynamicScaleSurface fatal output error: $reason")
                        val currentGen = streamClient.telemetry()?.sessionGeneration
                        if (currentGen != null) {
                            handleMediaTransportFailure(currentGen)
                        }
                    }
                    scaler.start(encoder.inputSurface(), streamConfig.width, streamConfig.height)
                    dynamicScaleSurface = scaler
                    camera.cameraTransformsAvailable = true
                    camera.onFrameSettingsChanged?.invoke()
                }.inputSurface()
            }.getOrElse { err ->
                camera.resetFrameTransformSupport()
                Log.w("shin", "DynamicScaleSurface unavailable; binding direct encoder surface", err)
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
                Log.w("shin", "Sync chirp prewarm skipped: ${err.message}")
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
        }, "shinSyncChirp").apply { isDaemon = true; start() }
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
        if (streamConfig.requiresUsb && pendingHighRoute == null && highRoute == null) return false
        val currentReservation = reservationState.confirmedSourceInstanceId
        if (phoneConnected && currentReservation != null && currentReservation != sourceInstanceId) return false
        val effectiveSlot = slotLabel.ifBlank {
            reservationState.confirmedReservation?.slotLabel.orEmpty()
        }
        if (!reservationState.confirm(sourceInstanceId, effectiveSlot, bitrateMbps)) return false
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
        controlServer.resetTally()
        if (streamConfig.requiresUsb) streamClient.disconnect()
        highRoute = null
        pendingHighRoute = null
        selectedObsHost = null
        lastLearnedBitrate = null
        renderDisconnectVisibility()
    }

    private fun renderDisconnectVisibility() {
        mainHandler.post {
            if (!::btnStop.isInitialized) return@post
            val shouldShow = micOnlyMode ||
                reservationState.hasReservationToDisconnect ||
                phoneConnected || activeTargetName != null
            btnStop.visibility = if (shouldShow) View.VISIBLE else View.GONE
        }
    }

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
        btnStop.visibility = View.VISIBLE
        previewPaused.visibility = if (streamConfig.requiresUsb && !micOnlyMode) View.VISIBLE else View.GONE
        statusText.text = if (micOnlyMode) "MIC · $targetName" else getString(R.string.status_streaming, targetName)
        statusText.setTextColor(getColor(R.color.os_text_primary))
        setStatusDotColor(R.color.os_live_red)
        connectedBanner.text = "You are connected to $targetName"
        connectedBanner.visibility = View.VISIBLE
        statusDetail.text = if (micOnlyMode) {
            "Audio-only · microphone streaming to $targetName"
        } else {
            "${streamConfig.width}×${streamConfig.height}@${streamConfig.fps} · ${activeStreamBitrate / 1_000_000} Mbps"
        }
        if (micOnlyMode) {
            MicOnlyService.updateNotification(this, targetName)
            updateMicOnlySubtitle()
        }
        startLiveDotAnimation()
        updateObsGuideVisibility()
        renderObsSlots(currentDevices)
        scheduleLiveAutoHideIfEligible()
    }

    private fun hideLiveState() {
        cancelLiveAutoHide()
        cleanTally.visibility = View.GONE
        connectedBanner.visibility = View.GONE
        previewPaused.visibility = View.GONE
        streamInfoChip.visibility = View.GONE
        stopLiveDotAnimation()
        setStatusDotColor(R.color.os_accent_dim)
        if (micOnlyMode) {
            MicOnlyService.updateNotification(this, null)
            updateMicOnlySubtitle()
        }
        updateObsGuideVisibility()
        renderObsSlots(currentDevices)
        if (!controlsVisible) showPreviewControls()
    }

    private fun startLiveDotAnimation() {
        stopLiveDotAnimation()
        statusTallyRing.visibility = View.VISIBLE
        val sx = ObjectAnimator.ofFloat(statusTallyRing, "scaleX", 1f, 1.85f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
        }
        val sy = ObjectAnimator.ofFloat(statusTallyRing, "scaleY", 1f, 1.85f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
        }
        val alpha = ObjectAnimator.ofFloat(statusTallyRing, "alpha", 0.45f, 0f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
        }
        liveDotAnimator = AnimatorSet().apply {
            playTogether(sx, sy, alpha)
            duration = 2_400L
            start()
        }
    }

    private fun stopLiveDotAnimation() {
        liveDotAnimator?.cancel()
        liveDotAnimator = null
        if (::statusTallyRing.isInitialized) {
            statusTallyRing.visibility = View.GONE
            statusTallyRing.scaleX = 1f
            statusTallyRing.scaleY = 1f
            statusTallyRing.alpha = 0f
        }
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
                updateObsGuideVisibility()
                statusDetail.text = "Screen sharing ended. Reconnect and grant consent to share again."
            }
            if (Looper.myLooper() == Looper.getMainLooper()) updateUi() else mainHandler.post(updateUi)
        }
    }

    private fun updateAdaptiveBitrate() {
        if (adaptationPending || adaptationWorker.isShutdown) return
        adaptationPending = true
        adaptationWorker.execute {
            try {
                val sample = streamClient.telemetry() ?: run { adaptiveFeedback = "SRT telemetry unavailable"; return@execute }
                val enabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
                    .getBoolean(SettingsActivity.KEY_ADAPTIVE_BITRATE, true)
                if (adaptiveSession != sample.sessionGeneration) {
                    adaptiveSession = sample.sessionGeneration
                    val lowFpsThreshold = when {
                        streamConfig.width >= 1920 -> 1_100_000
                        streamConfig.width >= 1280 -> 550_000
                        else -> 380_000
                    }
                    val startBitrate = startingBitrate(enabled)
                    val allowDynamicRes = enabled && dynamicScaleSurface != null &&
                        !streamConfig.requiresUsb && !streamConfig.hdr && !screenCaptureActive
                    val supportedTiers = if (allowDynamicRes) {
                        encoder.supportedResolutionTiers(
                            listOf(1920 to 1080, 1280 to 720, 848 to 480, 640 to 360)
                        )
                    } else null
                    adaptiveController = AdaptiveBitrateController(
                        maxBitrate = activeStreamBitrate,
                        minBitrate = minOf(250_000, activeStreamBitrate),
                        initialBitrate = startBitrate,
                        baseFps = streamConfig.fps,
                        lowFpsBitrateThreshold = lowFpsThreshold,
                        baseWidth = if (allowDynamicRes) streamConfig.width else 0,
                        baseHeight = if (allowDynamicRes) streamConfig.height else 0,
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
                                            Log.w("shin", "Mid-stream resolution scale failed; restoring ${prevW}x${prevH}", err)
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
                                            Log.i("shin", "Seamless live resolution scale -> ${nextRes.first}x${nextRes.second}")
                                        } else {
                                            controller.rejectResolution(nowMs)
                                            if (rollbackFailed) {
                                                Log.e("shin", "Resolution rollback failed; recovering session")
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
                    if (w != streamConfig.width || h != streamConfig.height) " · ${h}p" else ""
                }.orEmpty()
                val fpsNote = if (controller.currentTargetFps < streamConfig.fps) " · ${controller.currentTargetFps}fps" else ""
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
            val modes = listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF)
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
        val targetName = activeTargetName ?: return
        val stats = streamClient.stats
        val megabits = stats.bytesSent * 8.0 / 1_000_000.0

        if (forceFailure || stats.sendFailures > 0) {
            statusText.text = "Send issue"
            statusText.setTextColor(getColor(R.color.os_warning))
            setStatusDotColor(R.color.os_warning)
        } else if (micOnlyMode) {
            if (stats.audioAccessUnitsSent == 0L) {
                statusText.text = "Waiting for audio…"
                statusText.setTextColor(getColor(R.color.os_text_primary))
                setStatusDotColor(R.color.os_warning)
            } else {
                statusText.text = "MIC · $targetName"
                statusText.setTextColor(getColor(R.color.os_text_primary))
                setStatusDotColor(if (audioSilencedBySystem) R.color.os_warning else R.color.os_live_red)
            }
            updateMicOnlySubtitle()
        } else if (stats.accessUnitsSent == 0L) {
            statusText.text = "Waiting for frames…"
            statusText.setTextColor(getColor(R.color.os_text_primary))
            setStatusDotColor(R.color.os_warning)
        } else {
            statusText.text = getString(R.string.status_streaming, targetName)
            statusText.setTextColor(getColor(R.color.os_text_primary))
            setStatusDotColor(R.color.os_live_red)
        }

        streamInfoChip.visibility = View.VISIBLE
        streamInfoChip.text = if (micOnlyMode) {
            String.format("%d audio · %.1f Mb", stats.audioAccessUnitsSent, megabits)
        } else {
            String.format(
                "%d f · %d kf · %.1f Mb",
                stats.accessUnitsSent,
                stats.keyframesSent,
                megabits,
            )
        }
        statusDetail.text = if (audioSilencedBySystem) {
            "Microphone silenced by Android privacy switch or another app"
        } else {
            String.format(
                "%.1fs · %d errors · %s · %s",
                stats.secondsSent,
                stats.sendFailures,
                when {
                    micOnlyMode -> "Mic Only"
                    screenCaptureActive -> "Screen"
                    else -> currentLens.displayName
                },
                adaptiveFeedback,
            )
        }
    }

    // ─────────────────────────── Utilities ───────────────────────────

    private fun startPreviewIfAllowed() {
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
            // Save current brightness and dim to minimum
            originalBrightness = window.attributes.screenBrightness
            val params = window.attributes
            params.screenBrightness = 0.001f // minimum possible brightness
            window.attributes = params
            // Show black overlay smoothly to hide all UI (saves power on OLED)
            screenOffOverlay.alpha = 0f
            screenOffOverlay.visibility = View.VISIBLE
            screenOffOverlay.animate().alpha(1f).setDuration(220L).start()
            // Ensure screen stays on even when dimmed
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnScreenOff.text = "SCREEN OFF"
            btnScreenOff.setBackgroundResource(R.drawable.bg_hud_pill_active)
            btnScreenOff.setTextColor(getColor(R.color.os_accent_on))
            btnScreenOff.compoundDrawableTintList = getColorStateList(R.color.os_accent_on)
        } else {
            // Restore original brightness
            val params = window.attributes
            params.screenBrightness = if (originalBrightness >= 0) originalBrightness else -1f
            window.attributes = params
            screenOffOverlay.animate().alpha(0f).setDuration(200L)
                .withEndAction { screenOffOverlay.visibility = View.GONE }.start()
            // Restore keep-screen-on to user's toggle state
            if (!keepScreenOn) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            btnScreenOff.text = "SCREEN OFF"
            btnScreenOff.setBackgroundResource(R.drawable.bg_hud_pill)
            btnScreenOff.setTextColor(getColor(R.color.os_text_secondary))
            btnScreenOff.compoundDrawableTintList = getColorStateList(R.color.os_accent_dim)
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
        val topZone = (50f * density).toInt()
        val bottomZone = (62f * density).toInt()
        val availW = (w - stableSafeLeft - stableSafeRight).coerceAtLeast(1)
        val availH = (h - stableSafeTop - stableSafeBottom).coerceAtLeast(1)

        val bufferAspect = previewBufferSize?.let { it.width.toFloat() / it.height } ?: (16f / 9f)
        val previewAspect = if (transform.swapsAxes) 1f / bufferAspect else bufferAspect

        var previewW = availW
        var previewH = (previewW / previewAspect).toInt().coerceAtLeast(1)
        if (previewH > availH) {
            previewH = availH
            previewW = (previewH * previewAspect).toInt().coerceAtLeast(1)
        }

        val free = availH - previewH
        val topMargin = if (free >= topZone + bottomZone) {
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
        val lp = cameraPreview.layoutParams as FrameLayout.LayoutParams
        if (lp.width == previewW && lp.height == previewH && lp.topMargin == topMargin && lp.gravity == (Gravity.TOP or Gravity.CENTER_HORIZONTAL)) {
            return
        }
        lp.width = previewW
        lp.height = previewH
        lp.topMargin = topMargin
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        cameraPreview.layoutParams = lp
        if (::framingGrid.isInitialized) {
            val glp = framingGrid.layoutParams as FrameLayout.LayoutParams
            glp.width = previewW
            glp.height = previewH
            glp.topMargin = topMargin
            glp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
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
            val top: Int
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

            (topControls.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = top + dp(2)
                marginStart = left + dp(12)
                marginEnd = right + dp(12)
            }.also { topControls.layoutParams = it }

            (bottomControls.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = bottom + dp(8)
                marginStart = left + dp(12)
                marginEnd = right + dp(12)
            }.also { bottomControls.layoutParams = it }

            (proControlsBar.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = bottom + dp(8)
                marginStart = left + dp(12)
                marginEnd = right + dp(12)
            }.also { proControlsBar.layoutParams = it }

            (hudToast.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = top + dp(52)
            }.also { hudToast.layoutParams = it }

            (cleanTally.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = top + dp(18)
                marginStart = left + dp(18)
            }.also { cleanTally.layoutParams = it }

            (zoomLabel.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = bottom + dp(132)
            }.also { zoomLabel.layoutParams = it }

            scrimTop.layoutParams = (scrimTop.layoutParams as FrameLayout.LayoutParams).apply {
                height = top + dp(68)
            }
            scrimBottom.layoutParams = (scrimBottom.layoutParams as FrameLayout.LayoutParams).apply {
                height = bottom + dp(152)
            }
            previewPaused.setPadding(left + dp(28), top + dp(28), right + dp(28), bottom + dp(28))

            adjustPreviewAspectRatio()
            insets
        }
        content.requestApplyInsets()
    }

    companion object {
        @Volatile private var activeUiInstance: MainActivity? = null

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
        private const val RECONNECT_RESERVATION_MS = 45_000L
        private const val IDENTIFY_OVERLAY_MS = 3_000L
        private const val LENS_RESTART_DELAY_MS = 500L
        private const val IRL_LIVE_RECHECK_MS = 1_000L
        private const val ABR_POLL_MS = 250L
        private const val UNIFIED_KEYFRAME_COOLDOWN_NS = 250_000_000L
        private const val LISTENER_POLL_MS = 120L
        private const val LISTENER_RETRY_MS = 350L
        private const val LISTENER_STOP_TIMEOUT_MS = 2_000L
        private const val SCREEN_FRAME_REPEAT_US = 100_000L
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
        )
    }
}
