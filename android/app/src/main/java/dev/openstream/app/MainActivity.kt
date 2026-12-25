package dev.openstream.app

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.InsetDrawable
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.net.wifi.WifiManager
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
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import dev.openstream.app.camera.Camera2Controller
import dev.openstream.app.camera.CameraLens
import dev.openstream.app.control.CameraControlServer
import dev.openstream.app.discovery.DiscoveredObsDevice
import dev.openstream.app.discovery.ObsDiscoveryClient
import dev.openstream.app.discovery.PhoneDiscoveryAdvertiser
import dev.openstream.app.encoder.DynamicScaleSurface
import dev.openstream.app.encoder.MediaCodecAudioEncoder
import dev.openstream.app.encoder.MediaCodecVideoEncoder
import dev.openstream.app.irl.IrlActivity
import dev.openstream.app.irl.IrlStreamService
import dev.openstream.app.screen.ScreenCaptureController
import dev.openstream.app.stream.AdaptiveBitrateController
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
    private lateinit var cameraPreview: SurfaceView
    private lateinit var previewContainer: FrameLayout
    private lateinit var previewPaused: View
    private var previewBufferSize: Size? = null
    private var previewSensorOrientation = 90
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var obsSlotList: LinearLayout
    private lateinit var lensSelectorRow: LinearLayout
    private lateinit var liveBadge: View
    private lateinit var liveDot: View
    private lateinit var streamInfoChip: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var btnKeepScreenOn: TextView
    private lateinit var btnScreenOff: TextView
    private lateinit var btnTorch: ImageButton
    private lateinit var btnSettings: TextView
    private lateinit var btnStop: TextView
    private lateinit var screenOffOverlay: View
    private lateinit var identifyOverlay: TextView
    private lateinit var bottomControls: LinearLayout
    private lateinit var topControls: View
    private val restorePreviewControls = Runnable { showPreviewControls() }

    // ── Core components ──
    private lateinit var camera: Camera2Controller
    private lateinit var encoder: MediaCodecVideoEncoder
    private lateinit var audioEncoder: MediaCodecAudioEncoder
    private lateinit var streamClient: SrtStreamClient
    private lateinit var phoneAdvertiser: PhoneDiscoveryAdvertiser
    private lateinit var obsDiscoveryClient: ObsDiscoveryClient
    private lateinit var controlServer: CameraControlServer

    private var streamConfig = StreamConfig.Default1080p30
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reservationState = ReservationState()
    @Volatile private var activeTargetName: String? = null
    @Volatile private var phoneServerRunning = false
    @Volatile private var phoneConnected = false
    @Volatile private var selectedObsHost: String? = null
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
    private var liveDotAnimator: ObjectAnimator? = null
    private var currentPort: Int = ConnectionTarget.DEFAULT_PORT
    private var releaseReservationRunnable: Runnable? = null
    private var reservationGeneration = 0L
    private var lensRestartRunnable: Runnable? = null
    private var identifyHideRunnable: Runnable? = null
    private var currentDevices: List<DiscoveredObsDevice> = emptyList()
    private var activeStreamBitrate: Int = streamConfig.bitrate
    private var lastObsSlotRenderKeys: List<String>? = null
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
        screenCapture = ScreenCaptureController(this)
        requestRuntimePermissions()
        setContentView(R.layout.activity_main)
        bindViews()
        setupGestureDetector()

        currentPort = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getInt(SettingsActivity.KEY_LISTENING_PORT, ConnectionTarget.DEFAULT_PORT)
            .takeIf { it in 1024..65535 }
            ?: ConnectionTarget.DEFAULT_PORT
        streamConfig = loadSavedStreamConfig()
        activeStreamBitrate = streamConfig.bitrate

        streamClient = SrtStreamClient()
        if (!streamClient.isNativeAvailable) {
            statusDetail.text =
                "SRT unavailable: ${streamClient.nativeLoadError?.message ?: "missing native lib"}"
        }
        multiPathMonitor = MultiPathNetworkMonitor(applicationContext) { backupIp ->
            streamClient.backupLocalAddress = backupIp
            streamClient.bondingMode = if (backupIp != null) "backup" else null
        }
        phoneAdvertiser = createPhoneAdvertiser()
        obsDiscoveryClient = ObsDiscoveryClient(
            context = applicationContext,
            onDevicesChanged = { devices ->
                currentDevices = devices
                if (activityStarted) renderObsSlots(devices)
            },
        )
        encoder = createVideoEncoder(activeStreamBitrate)
        audioEncoder = createAudioEncoder()
        camera = createCameraController()
        controlServer = CameraControlServer(
            cameraProvider = { camera },
            lensListProvider = { availableLenses },
            currentLensProvider = { currentLens },
            onSwitchLens = { lens -> runOnUiThread { selectLens(lens) } },
            onToggleTorch = { enabled -> runOnUiThread {
                torchOn = enabled
                camera.setTorch(enabled)
                setTorchUi(enabled)
            }},
            reservationProvider = { reservedBy },
            onNegotiate = { capabilities, peer, localAddress, bitrate ->
                prepareHighMode(capabilities, peer, localAddress, bitrate)
            },
            onRequestKeyframe = { requestKeyframeThrottled() },
            onSyncPulse = { durationMs -> triggerSyncPulse(durationMs) },
            onReservationCommitted = {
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
            },
            sessionProvider = { ReceiverCapabilities.session(streamConfig, encoder.resolvedCodecMime()) },
            batteryTemperatureProvider = { readBatteryTemperatureC() },
            onReserve = { sourceInstanceId, slotLabel, bitrateMbps ->
                reserveForSource(sourceInstanceId, slotLabel, bitrateMbps).also { accepted ->
                    if (accepted) {
                        runOnUiThread {
                            obsStartupError = null
                            statusText.text = "Paired to ${slotLabel.ifBlank { "OBS computer" }}"
                            statusDetail.text = "OBS acknowledged; waiting to go live"
                            renderDisconnectVisibility()
                            renderObsSlots(currentDevices)
                        }
                    }
                }
            },
            onRelease = { sourceInstanceId -> releaseForSource(sourceInstanceId) },
            onIdentify = { label, subtitle -> runOnUiThread { showIdentifyOverlay(label, subtitle) } },
            onError = { message -> runOnUiThread { statusDetail.text = message } },
        )

        cameraPreview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                initializeLenses()
                startPreviewIfAllowed()
                startPhoneServerIfAllowed()
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                adjustPreviewAspectRatio()
                startPreviewIfAllowed()
                startPhoneServerIfAllowed()
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // Close the camera before encoder teardown tries to rebuild a
                // preview-only session against this now-invalid surface.
                if (screenCaptureActive || screenConsentPending) return
                camera.stop()
                stopPhoneServer(clearReservation = false, updateStatus = false)
            }
        })

        setupButtons()
        setupWindowInsets()
        handlePairingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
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
        startPreviewIfAllowed()
        startPhoneServerIfAllowed()
    }

    override fun onResume() {
        super.onResume()
        // Reload listening port and video quality from settings if changed
        val settingsPrefs = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
        val savedPort = settingsPrefs.getInt(SettingsActivity.KEY_LISTENING_PORT, currentPort)
        if (savedPort != currentPort && savedPort in 1024..65535) {
            changePort(savedPort)
        }
        val savedConfig = loadSavedStreamConfig()
        if (savedConfig != streamConfig) {
            applyStreamConfig(savedConfig)
        }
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
        showPreviewControls()
        activityStarted = false
        mainHandler.removeCallbacks(irlLiveRecheck)
        if (screenCaptureActive || screenConsentPending) { super.onStop(); return }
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
        screenCapture.stop()
        if (screenCaptureActive) stopStream(updateStatus = false)
        runCatching { multiPathMonitor?.stop() }
        releaseStreamLocks()
        adaptationWorker.shutdownNow()
        clearReservation()
        identifyHideRunnable?.let(mainHandler::removeCallbacks)
        identifyHideRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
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
                findViewById<TextView>(R.id.btnStreamSource).text = "Source · Screen"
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

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        event?.let { scaleGestureDetector.onTouchEvent(it) }
        return super.onTouchEvent(event)
    }

    // ─────────────────────────── View binding ───────────────────────────

    private fun bindViews() {
        cameraPreview = findViewById(R.id.cameraPreview)
        previewContainer = findViewById(R.id.previewContainer)
        previewPaused = findViewById(R.id.previewPaused)
        previewContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                adjustPreviewAspectRatio()
            }
        }
        statusText = findViewById(R.id.statusText)
        statusDetail = findViewById(R.id.statusDetail)
        obsSlotList = findViewById(R.id.obsSlotList)
        lensSelectorRow = findViewById(R.id.lensSelectorRow)
        liveBadge = findViewById(R.id.liveBadge)
        liveDot = findViewById(R.id.liveDot)
        streamInfoChip = findViewById(R.id.streamInfoChip)
        zoomLabel = findViewById(R.id.zoomLabel)
        btnKeepScreenOn = findViewById(R.id.btnKeepScreenOn)
        btnScreenOff = findViewById(R.id.btnScreenOff)
        btnTorch = findViewById(R.id.btnTorch)
        setTorchUi(torchOn)
        btnSettings = findViewById(R.id.btnSettings)
        btnStop = findViewById(R.id.btnStop)
        screenOffOverlay = findViewById(R.id.screenOffOverlay)
        identifyOverlay = findViewById(R.id.identifyOverlay)
        bottomControls = findViewById(R.id.bottomControls)
        topControls = findViewById(R.id.topControls)
    }

    private fun setupButtons() {
        findViewById<View>(R.id.btnProControls).setOnClickListener { showProCameraControls(this, camera) }
        findViewById<View>(R.id.btnStreamSource).setOnClickListener {
            if (screenCaptureActive) {
                stopScreenCapture()
                stopStream()
                findViewById<TextView>(R.id.btnStreamSource).text = "Source · Camera"
                startPreviewIfAllowed()
                startPhoneServerIfAllowed()
            } else if (activeTargetName == null || streamConfig.requiresUsb) {
                showScreenShareUnavailable()
            } else {
                android.app.AlertDialog.Builder(this).setTitle("Share screen with OBS?")
                    .setMessage("Everything you share is sent to the connected OBS computer. Audio uses the microphone when enabled. Other apps' playback audio is not captured. Stop from the notification or this Source button.")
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
        btnKeepScreenOn.setOnClickListener { toggleKeepScreenOn() }
        btnScreenOff.setOnClickListener { toggleDisplayOff() }
        btnTorch.setOnClickListener { toggleTorch() }
        btnSettings.setOnClickListener {
            if (screenCaptureActive || screenConsentPending) {
                statusDetail.text = "Stop screen sharing before changing settings"
                return@setOnClickListener
            }
            val intent = Intent(this, SettingsActivity::class.java).putExtra("cameraId", camera.selectedCameraId())
            startActivity(intent)
        }
        // IRL Live is its own screen; tear down screen-share/OBS mode before entering IRL.
        findViewById<View>(R.id.btnIrlLive).setOnClickListener {
            if (screenCaptureActive || screenConsentPending) {
                screenConsentPending = false
                screenConsentEncoder = null
                stopScreenCapture()
                stopStream(updateStatus = false)
                stopPhoneServer(clearReservation = true, updateStatus = false)
            }
            startActivity(Intent(this, IrlActivity::class.java))
        }
        btnStop.setOnClickListener {
            stopPhoneServer(clearReservation = true)
            startPreviewIfAllowed()
            pendingListenerStart = true
        }

        // Tap the screen-off overlay to re-enable display
        screenOffOverlay.setOnClickListener { toggleDisplayOff() }
    }

    private fun showScreenShareUnavailable() {
        val pending = reservationState.pendingSelection
        val confirmed = reservationState.confirmedReservation
        val message = when {
            streamConfig.requiresUsb ->
                "Screen sharing requires a standard SDR profile. Choose one in Settings, then connect to OBS."
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ->
                "Allow camera access in Android Settings so OpenStream can start an OBS session."
            IrlStreamService.isLive ->
                "Stop IRL Live before connecting to OBS."
            !controlServer.isListening ->
                "The OBS control server isn’t ready. Close any other OpenStream build running on this phone and try again."
            obsStartupError != null -> obsStartupError
            pending != null ->
                "Waiting for ${pending.slotLabel.ifBlank { "OBS" }} to respond. In the OpenStream dock in OBS, select this phone for that source."
            confirmed != null ->
                "OBS accepted ${confirmed.slotLabel.ifBlank { "the source" }}, but video hasn’t started. Check the source status in the OpenStream dock."
            currentDevices.isEmpty() ->
                "No OBS sources found. Open the OpenStream dock in OBS and put both devices on the same Wi-Fi or connect with USB tethering."
            currentDevices.all { it.busy } ->
                "All discovered OBS sources are in use. Free one in the OpenStream dock or add another source."
            else -> "Choose an available OBS source on the camera screen, then wait for video to go live."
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
        val effectiveLatency = if (savedLatency != ConnectionTarget.DEFAULT_LATENCY_MS) {
            savedLatency.coerceIn(StreamConfig.MIN_LATENCY_MS, StreamConfig.MAX_LATENCY_MS)
        } else {
            base.latencyMs
        }
        return base.copy(latencyMs = effectiveLatency)
    }

    private fun readBatteryTemperatureC(): Double? {
        val battery = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val tenths = battery.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return if (tenths == Int.MIN_VALUE) null else tenths / 10.0
    }

    private fun createPhoneAdvertiser(): PhoneDiscoveryAdvertiser = PhoneDiscoveryAdvertiser(
        context = applicationContext,
        config = streamConfig,
        port = currentPort,
        busyProvider = { isPhoneBusy() },
        reservedByProvider = { advertisedReservationId },
        selectedObsHostProvider = { selectedObsHost },
        controlReadyProvider = { controlServer.isListening },
    )

    private fun createAudioEncoder(): MediaCodecAudioEncoder = MediaCodecAudioEncoder(
        context = applicationContext,
        sampleRate = streamConfig.audioSampleRate,
        channelCount = streamConfig.audioChannelCount,
        bitrate = streamConfig.audioBitrate,
        onEncodedAccessUnit = { accessUnit ->
            val result = encodedMediaSink.sendAudioAccessUnit(accessUnit)
            if (result.recoveryRequired &&
                streamClient.isCurrentSessionGeneration(result.sessionGeneration)
            ) {
                handleMediaTransportFailure(result.sessionGeneration)
            }
        },
    )

    private fun createCameraController(): Camera2Controller = Camera2Controller(
        context = applicationContext,
        previewSurfaceProvider = { cameraPreview.holder.surface },
        lensProvider = { currentLens },
        targetFps = streamConfig.fps,
    ).apply {
        // Feature #7: Feed hardware face detections into MediaCodec API 35+ ROI QP priority.
        onHeroFaceDetected = { face ->
            encoder.setHeroFaceRoi(face)
        }
        onStreamingStarted = {
            mainHandler.post {
                if (phoneConnected && phoneServerRunning) {
                    acquireStreamLocks()
                    showLiveState(activeTargetName ?: "OBS")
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
        scaleGestureDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val newZoom = camera.scaleZoom(detector.scaleFactor)
                showZoomLabel(newZoom)
                return true
            }
        })

        val focusGestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean = true
            override fun onSingleTapUp(event: MotionEvent): Boolean {
                if (previewPaused.visibility != View.VISIBLE && !screenCaptureActive && ::camera.isInitialized) {
                    @Suppress("DEPRECATION")
                    val rotation = windowManager.defaultDisplay.rotation * 90
                    val accepted = camera.focusAtPreview(event.x / cameraPreview.width.coerceAtLeast(1),
                        event.y / cameraPreview.height.coerceAtLeast(1), rotation,
                        previewBufferSize?.let { it.width.toFloat() / it.height } ?: 16f / 9f)
                    if (accepted) {
                        val point = floatArrayOf(event.x, event.y)
                        cameraPreview.matrix.mapPoints(point)
                        focusIndicator.animate().cancel()
                        focusIndicator.x = cameraPreview.left + point[0] - focusIndicator.width / 2f
                        focusIndicator.y = cameraPreview.top + point[1] - focusIndicator.height / 2f
                        focusIndicator.alpha = 1f
                        focusIndicator.visibility = View.VISIBLE
                        focusIndicator.animate().alpha(0f).setStartDelay(650L).setDuration(220L)
                            .withEndAction { focusIndicator.visibility = View.INVISIBLE }
                    } else {
                        statusDetail.text = "Tap to focus is unavailable in the current camera mode."
                    }
                }
                cameraPreview.performClick()
                return true
            }
        })
        val toggleControls = View.OnClickListener {
            if (topControls.visibility == View.VISIBLE) {
                topControls.visibility = View.INVISIBLE
                bottomControls.visibility = View.INVISIBLE
                mainHandler.postDelayed(restorePreviewControls, PREVIEW_CONTROLS_HIDE_MS)
            } else {
                showPreviewControls()
            }
        }
        cameraPreview.setOnClickListener(toggleControls)
        previewContainer.setOnClickListener(toggleControls)
        // Also handle pinch on the preview surface itself
        cameraPreview.setOnTouchListener { _, event ->
            scaleGestureDetector.onTouchEvent(event)
            focusGestures.onTouchEvent(event)
            true
        }
    }

    private fun showPreviewControls() {
        mainHandler.removeCallbacks(restorePreviewControls)
        topControls.visibility = View.VISIBLE
        bottomControls.visibility = View.VISIBLE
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
        for (lens in availableLenses) {
            val btn = TextView(this).apply {
                text = lens.shortLabel
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                val size = resources.getDimensionPixelSize(R.dimen.os_lens_btn_size)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = resources.getDimensionPixelSize(R.dimen.os_spacing_sm)
                }
                setBackgroundResource(R.drawable.bg_lens_selector)
                isSelected = (lens == currentLens)
                setTextColor(
                    if (isSelected) getColor(R.color.os_black)
                    else getColor(R.color.os_text_secondary)
                )
                setOnClickListener { selectLens(lens) }
            }
            lensSelectorRow.addView(btn)
        }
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
            btnKeepScreenOn.text = "STAY ✓"
            btnKeepScreenOn.setBackgroundResource(R.drawable.bg_minimal_pill_active)
            btnKeepScreenOn.setTextColor(getColor(R.color.os_black))
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnKeepScreenOn.text = "STAY"
            btnKeepScreenOn.setTextColor(getColor(R.color.os_text_secondary))
            btnKeepScreenOn.setBackgroundResource(R.drawable.bg_minimal_pill)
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
        val pill = getDrawable(if (enabled) R.drawable.bg_minimal_pill_active else R.drawable.bg_minimal_pill)
        btnTorch.background = InsetDrawable(pill, resources.getDimensionPixelSize(R.dimen.os_spacing_xs))
        btnTorch.imageTintList = getColorStateList(if (enabled) R.color.os_black else R.color.os_text_primary)
    }

    // ─────────────────────────── Zoom ───────────────────────────

    private fun showZoomLabel(zoom: Float) {
        zoomLabel.text = String.format("%.1f×", zoom)
        zoomLabel.visibility = View.VISIBLE

        // Auto-hide after 1.5s
        zoomHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val hideRunnable = Runnable { zoomLabel.visibility = View.GONE }
        zoomHideRunnable = hideRunnable
        mainHandler.postDelayed(hideRunnable, 1_500)
    }

    // ─────────────────────────── Connection ───────────────────────────

    private fun renderObsSlots(devices: List<DiscoveredObsDevice>) {
        // Diff by sourceInstanceId + visible state instead of rebuilding views on
        // every 1s discovery beacon. Beacons re-fire continuously while OBS is
        // alive; without this, each beacon paid removeAllViews() + N TextView
        // inflations on the UI thread even when nothing changed.
        val renderKeys = devices.map { device ->
            "${device.sourceInstanceId}|${device.displayLabel}|${device.isUsb}|${device.bitrateMbps}|${slotAvailabilityLabel(device, advertisedReservationId == device.sourceInstanceId)}"
        }
        if (renderKeys == lastObsSlotRenderKeys) return
        lastObsSlotRenderKeys = renderKeys
        obsSlotList.removeAllViews()
        if (devices.isEmpty()) {
            val empty = TextView(this).apply {
                text = getString(R.string.section_obs_slots) + "\n" + getString(R.string.status_no_slots)
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(getColor(R.color.os_text_tertiary))
                gravity = Gravity.CENTER
                alpha = 0.8f
            }
            obsSlotList.addView(empty)
            return
        }

        val title = TextView(this).apply {
            text = getString(R.string.section_obs_slots)
            textSize = 10f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(getColor(R.color.os_text_secondary))
            letterSpacing = 0.1f
            setPadding(0, 0, resources.getDimensionPixelSize(R.dimen.os_spacing_md), 0)
        }
        obsSlotList.addView(title)

        devices.forEach { device ->
            val isReservedForThisPhone = advertisedReservationId == device.sourceInstanceId
            val enabled = !device.busy || isReservedForThisPhone
            val card = TextView(this).apply {
                val transportBadge = if (device.isUsb) " · USB" else ""
                text = "${device.displayLabel}$transportBadge · ${slotAvailabilityLabel(device, isReservedForThisPhone)}"
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setTextColor(
                    if (isReservedForThisPhone && phoneConnected) getColor(R.color.os_black)
                    else if (enabled) getColor(R.color.os_text_primary)
                    else getColor(R.color.os_text_tertiary)
                )
                setBackgroundResource(
                    if (isReservedForThisPhone && phoneConnected) R.drawable.bg_minimal_pill_active
                    else if (isReservedForThisPhone) R.drawable.bg_minimal_pill
                    else R.drawable.bg_minimal_pill
                )
                alpha = if (enabled) 1f else 0.45f
                minHeight = resources.getDimensionPixelSize(R.dimen.os_control_btn_size)
                setPadding(
                    resources.getDimensionPixelSize(R.dimen.os_spacing_lg),
                    0,
                    resources.getDimensionPixelSize(R.dimen.os_spacing_lg),
                    0,
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    resources.getDimensionPixelSize(R.dimen.os_control_btn_size),
                ).apply {
                    marginEnd = resources.getDimensionPixelSize(R.dimen.os_spacing_sm)
                }
                setOnClickListener {
                    val latest = currentDevices.firstOrNull { it.sourceInstanceId == device.sourceInstanceId }
                    if (latest == null) {
                        statusText.text = "OBS source unavailable"
                        statusDetail.text = "Check that OBS is open and both devices are on the same network."
                    } else {
                        reserveForSlot(latest)
                    }
                }
            }
            obsSlotList.addView(card)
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

        // UI-initiated selection is pending-only: it is advertised so the
        // matching OBS instance can POST /reserve, but it is not busy and
        // cannot authorize camera controls until /reserve confirms it. The
        // OBS host binds its peer IP on its next POST /reserve with the same
        // sourceInstanceId (the server allows adoption while unbound), so no
        // separate mirror call is needed and no network work happens here.
        // If connected to someone else and user explicitly taps a new slot, disconnect the old stream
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
                )
                connected = true
                synchronized(callerLifecycleLock) {
                    check(callerGeneration == generation) { "SRT caller connection was cancelled" }
                    adaptiveSession = -1L
                    startCameraAndEncoderLocked()
                }
                mainHandler.post {
                    if (callerGeneration != generation) return@post
                    activeTargetName = target.name
                    acquireStreamLocks()
                    mainHandler.removeCallbacks(statsTicker)
                    mainHandler.removeCallbacks(abrTicker)
                    mainHandler.post(statsTicker)
                    mainHandler.post(abrTicker)
                    showLiveState(target.name)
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

    private fun startAudioIfAllowed() {
        val micEnabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, true)
        if (!micEnabled) {
            Log.i("shin", "Microphone disabled in settings; streaming video without audio")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i("shin", "Microphone permission not granted; streaming video without audio")
            return
        }
        runCatching { audioEncoder.start() }.onFailure { e ->
            Log.w("shin", "Audio encoder start failed; continuing video-only", e)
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
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        if (!cameraPreview.holder.surface.isValid) return

        pendingListenerStart = false
        val generation = listenerGeneration + 1
        listenerGeneration = generation
        phoneServerRunning = true
        obsStartupError = null
        phoneConnected = false
        activeTargetName = null
        statusText.text = getString(R.string.status_ready)
        statusText.setTextColor(getColor(R.color.os_text_primary))
        statusDetail.text = getString(R.string.status_waiting)
        renderDisconnectVisibility()

        val thread = Thread({
            try {
                while (isListenerActive(generation)) {
                    if (streamConfig.requiresUsb && highRoute == null) {
                        runOnUiThread {
                            if (isListenerActive(generation)) statusDetail.text = highModeError
                                ?: "Waiting for compatible OBS reservation over verified USB"
                        }
                        Thread.sleep(LISTENER_POLL_MS)
                        continue
                    }
                    var attemptRoute: UsbStreamRoute.Verified? = null
                    if (streamConfig.requiresUsb) {
                        val route = synchronized(this) { highRoute } ?: continue
                        if (!UsbStreamRoute(this).isCurrent(route, currentPort)) {
                            invalidateHighRoute("USB route changed. Reserve again over USB.")
                            continue
                        }
                        attemptRoute = route
                        streamClient.requiredLocalAddress = route.localAddress
                        streamClient.requiredInterfaceName = route.interfaceName
                        streamClient.requiredPeerAddress = route.targetAddress
                    }
                    val listenUrl = "srt://0.0.0.0:${currentPort}?mode=listener&latency=${streamConfig.latencyMs}"
                    val listenResult = runCatching {
                        val resolvedMime = synchronized(callerLifecycleLock) {
                            encoder.resolvedCodecMime().also { activeSessionMime = it }
                        }
                        streamClient.listen(
                            url = listenUrl,
                            codecMime = resolvedMime,
                            width = streamConfig.width,
                            height = streamConfig.height,
                            fps = streamConfig.fps,
                        )
                        if (!isListenerActive(generation)) {
                            streamClient.disconnect()
                            return@runCatching
                        }
                        if (streamConfig.requiresUsb) {
                            val currentRoute = synchronized(this) { highRoute }
                            check(reservedBy != null && attemptRoute != null &&
                                currentRoute == attemptRoute &&
                                UsbStreamRoute(this).isCurrent(attemptRoute, currentPort)) {
                                "USB reservation or route expired while awaiting OBS"
                            }
                        }
                        phoneConnected = true
                        cancelReservationRelease()
                        val liveTargetName = reservedSlotLabel ?: "OBS"
                        activeTargetName = liveTargetName
                        runOnUiThread {
                            if (!isListenerActive(generation)) return@runOnUiThread
                            statusText.text = "Starting camera…"
                            statusDetail.text = "Configuring ${streamConfig.width} × ${streamConfig.height} ${streamConfig.dynamicRange}"
                        }
                        synchronized(callerLifecycleLock) {
                            check(isListenerActive(generation) && phoneConnected) { "Session startup cancelled" }
                            adaptiveSession = -1L
                            startCameraAndEncoderLocked()
                        }
                        while (isListenerActive(generation) && phoneConnected) {
                            if (streamConfig.requiresUsb) {
                                val route = highRoute
                                if (route == null || !UsbStreamRoute(this).isCurrent(route, currentPort)) {
                                    invalidateHighRoute("USB route lost. High mode stopped; reserve again over USB.")
                                    break
                                }
                            }
                            Thread.sleep(LISTENER_POLL_MS)
                        }
                    }

                    val startupError = listenResult.exceptionOrNull()
                    if (startupError != null && isListenerActive(generation)) {
                        Log.w("shin", "OBS listener attempt failed", startupError)
                        val mediaStartupFailed = phoneConnected
                        if (streamConfig.requiresUsb) {
                            highRoute = null
                            highModeError = "Check USB tethering, then select this phone in OBS again. You can also switch to SDR in Settings."
                        }
                        runOnUiThread {
                            if (!isListenerActive(generation)) return@runOnUiThread
                            statusText.text = if (mediaStartupFailed) "Camera stream couldn’t start" else "Couldn’t start the OBS stream"
                            val message = highModeError ?: if (mediaStartupFailed) {
                                "Close other apps using the camera or choose a lower video quality in Settings."
                            } else {
                                "Retrying. If this continues, close other OpenStream builds and check the listening port in Settings."
                            }
                            obsStartupError = message
                            statusDetail.text = message
                        }
                        try {
                            Thread.sleep(LISTENER_RETRY_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    }

                    stopActiveEncoding(updateStatus = false)
                    phoneConnected = false
                    activeTargetName = null
                    if (isListenerActive(generation)) {
                        scheduleReservationRelease()
                        runOnUiThread {
                            if (!isListenerActive(generation)) return@runOnUiThread
                            hideLiveState()
                            if (startupError == null) {
                                statusText.text = getString(R.string.status_ready)
                                statusDetail.text = highModeError ?: reservedSlotLabel?.let { "Holding $it for reconnect" }
                                    ?: getString(R.string.status_waiting)
                            }
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                if (listenerThread === Thread.currentThread()) {
                    listenerThread = null
                    mainHandler.post {
                        if (pendingListenerStart) {
                            pendingListenerStart = false
                            startPhoneServerIfAllowed()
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
        // Optimization #5: Use direct Camera2 -> MediaCodec zero-copy path when
        // dynamic scaling is disabled or unavailable (USB / HDR / fixed bitrate).
        val cameraSurface = if (abrEnabled && !streamConfig.requiresUsb && !streamConfig.hdr) {
            runCatching {
                DynamicScaleSurface(
                    captureWidth = streamConfig.width,
                    captureHeight = streamConfig.height,
                    sensorUsesRealtimeClock = camera.sensorUsesRealtimeClock,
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
                }.inputSurface()
            }.getOrElse { err ->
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
    private fun triggerSyncPulse(durationMs: Int): Long {
        val holdMs = durationMs.coerceIn(30, 250).toLong()
        val pulseUs = android.os.SystemClock.elapsedRealtimeNanos() / 1_000L
        val scaler = dynamicScaleSurface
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
            val shouldShow = reservationState.hasReservationToDisconnect ||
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
                        obsStartupError = "In the OpenStream dock in OBS, select this phone for the source, then try again."
                        statusDetail.text = obsStartupError
                        renderObsSlots(currentDevices)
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
                        obsStartupError = "Check the source status in the OpenStream dock, then select the source again."
                        statusDetail.text = obsStartupError
                        renderObsSlots(currentDevices)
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
        liveBadge.visibility = View.VISIBLE
        btnStop.visibility = View.VISIBLE
        previewPaused.visibility = if (streamConfig.requiresUsb) View.VISIBLE else View.GONE
        startLiveDotAnimation()
        statusText.text = getString(R.string.status_streaming, targetName)
        statusText.setTextColor(getColor(R.color.os_text_primary))
        statusDetail.text = "${streamConfig.width}×${streamConfig.height}@${streamConfig.fps} · ${activeStreamBitrate / 1_000_000} Mbps"
    }

    private fun hideLiveState() {
        previewPaused.visibility = View.GONE
        liveBadge.visibility = View.GONE
        streamInfoChip.visibility = View.GONE
        stopLiveDotAnimation()
    }

    private fun startLiveDotAnimation() {
        stopLiveDotAnimation()
        liveDotAnimator = ObjectAnimator.ofFloat(liveDot, "alpha", 1f, 0.3f).apply {
            duration = 800
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopLiveDotAnimation() {
        liveDotAnimator?.cancel()
        liveDotAnimator = null
    }

    private fun stopScreenCapture() {
        if (screenCaptureActive) {
            screenCaptureActive = false
            screenCapture.stop()
            // A projection token cannot be reused on reconnect, and camera capture needs a visible activity.
            phoneServerRunning = false
            listenerGeneration += 1
            val updateUi = {
                findViewById<TextView>(R.id.btnStreamSource).text = "Source · Camera"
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
                val decision = controller.evaluate(sample, android.os.SystemClock.elapsedRealtime())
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
        } else if (stats.accessUnitsSent == 0L) {
            statusText.text = "Waiting for frames…"
            statusText.setTextColor(getColor(R.color.os_text_primary))
        } else {
            statusText.text = getString(R.string.status_streaming, targetName)
            statusText.setTextColor(getColor(R.color.os_text_primary))
        }

        streamInfoChip.visibility = View.VISIBLE
        streamInfoChip.text = String.format(
            "%d f · %d kf · %.1f Mb",
            stats.accessUnitsSent,
            stats.keyframesSent,
            megabits,
        )
        statusDetail.text = String.format(
            "%.1fs · %d errors · %s · %s",
            stats.secondsSent,
            stats.sendFailures,
            if (screenCaptureActive) "Screen" else currentLens.displayName,
            adaptiveFeedback,
        )
    }

    // ─────────────────────────── Utilities ───────────────────────────

    private fun startPreviewIfAllowed() {
        if (!screenCaptureActive && !screenConsentPending && activityStarted && lifecycleStartGate.canStart() && !IrlStreamService.isLive &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            cameraPreview.holder.surface.isValid
        ) {
            configurePreviewBuffer()
            val size = previewBufferSize
            val frame = cameraPreview.holder.surfaceFrame
            if (size == null || (frame.width() == size.width && frame.height() == size.height)) {
                camera.startPreview()
            }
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

    private fun toggleDisplayOff() {
        displayOff = !displayOff
        if (displayOff) {
            // Save current brightness and dim to minimum
            originalBrightness = window.attributes.screenBrightness
            val params = window.attributes
            params.screenBrightness = 0.001f // minimum possible brightness
            window.attributes = params
            // Show black overlay to hide all UI (saves power on OLED)
            screenOffOverlay.visibility = View.VISIBLE
            // Ensure screen stays on even when dimmed
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnScreenOff.text = "DISPLAY ✓"
            btnScreenOff.setBackgroundResource(R.drawable.bg_minimal_pill_active)
            btnScreenOff.setTextColor(getColor(R.color.os_black))
        } else {
            // Restore original brightness
            val params = window.attributes
            params.screenBrightness = if (originalBrightness >= 0) originalBrightness else -1f
            window.attributes = params
            screenOffOverlay.visibility = View.GONE
            // Restore keep-screen-on to user's toggle state
            if (!keepScreenOn) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            btnScreenOff.text = "DISPLAY"
            btnScreenOff.setBackgroundResource(R.drawable.bg_minimal_pill)
            btnScreenOff.setTextColor(getColor(R.color.os_text_secondary))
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
            ?.getOutputSizes(SurfaceHolder::class.java).orEmpty()
        val previewSizes = sizes.filter { maxOf(it.width, it.height) <= 1920 && minOf(it.width, it.height) <= 1080 }
        val size = previewSizes.ifEmpty { sizes.toList() }.minWithOrNull(
            compareBy<Size> { kotlin.math.abs(it.width.toFloat() / it.height - 16f / 9f) }
                .thenBy { kotlin.math.abs(it.width.toLong() * it.height - 1920L * 1080) },
        ) ?: return
        previewSensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        if (previewBufferSize != size) {
            previewBufferSize = size
            cameraPreview.holder.setFixedSize(size.width, size.height)
        }
        adjustPreviewAspectRatio()
    }

    private fun adjustPreviewAspectRatio() {
        val containerWidth = previewContainer.width
        val containerHeight = previewContainer.height
        if (containerWidth == 0 || containerHeight == 0) return

        val bufferAspect = previewBufferSize?.let { it.width.toFloat() / it.height } ?: 16f / 9f
        val displayRotation = (cameraPreview.display?.rotation ?: 0) * 90
        val swapsDimensions = (previewSensorOrientation - displayRotation) % 180 != 0
        val previewAspect = if (swapsDimensions) 1f / bufferAspect else bufferAspect
        val targetWidth = minOf(containerWidth, (containerHeight * previewAspect).toInt()).coerceAtLeast(1)
        val targetHeight = minOf(containerHeight, (containerWidth / previewAspect).toInt()).coerceAtLeast(1)

        val lp = cameraPreview.layoutParams as FrameLayout.LayoutParams
        if (lp.width == targetWidth && lp.height == targetHeight && lp.gravity == Gravity.CENTER) return
        lp.width = targetWidth
        lp.height = targetHeight
        lp.gravity = Gravity.CENTER
        cameraPreview.layoutParams = lp
    }

    // ─────────────────────────── System bar insets ───────────────────────────

    private fun setupWindowInsets() {
        val content = findViewById<View>(R.id.mainContent)
        content.setOnApplyWindowInsetsListener { view, insets ->
            val safeArea = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsets
            }
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, 0)
            insets
        }
        bottomControls.setOnApplyWindowInsetsListener { view, insets ->
            val navBarHeight = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.systemBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            view.setPadding(
                view.paddingLeft,
                view.paddingTop,
                view.paddingRight,
                resources.getDimensionPixelSize(R.dimen.os_spacing_md) + navBarHeight,
            )
            insets
        }
        content.requestApplyInsets()
    }

    companion object {
        private const val PREVIEW_CONTROLS_HIDE_MS = 4_000L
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
