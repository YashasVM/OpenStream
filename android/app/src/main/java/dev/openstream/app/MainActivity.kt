package dev.openstream.app

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.openstream.app.camera.Camera2Controller
import dev.openstream.app.camera.CameraLens
import dev.openstream.app.control.CameraControlServer
import dev.openstream.app.discovery.DiscoveredObsDevice
import dev.openstream.app.discovery.ObsDiscoveryClient
import dev.openstream.app.discovery.PhoneDiscoveryAdvertiser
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
import dev.openstream.app.network.UsbStreamRoute
import dev.openstream.app.network.HighQualityCapabilities
import org.json.JSONObject

class MainActivity : Activity() {

    // ── Views ──
    private lateinit var cameraPreview: SurfaceView
    private lateinit var previewContainer: FrameLayout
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
    private lateinit var btnTorch: TextView
    private lateinit var btnFlipCamera: TextView
    private lateinit var btnSettings: TextView
    private lateinit var btnStop: TextView
    private lateinit var screenOffOverlay: View
    private lateinit var identifyOverlay: TextView
    private lateinit var bottomControls: LinearLayout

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
    private var pendingConnectAfterSettings = false
    private var currentDevices: List<DiscoveredObsDevice> = emptyList()
    private var activeStreamBitrate: Int = streamConfig.bitrate
    private var lastObsSlotRenderKeys: List<String>? = null
    private val callerLifecycleLock = Any()
    private lateinit var screenCapture: ScreenCaptureController
    @Volatile private var screenCaptureActive = false
    @Volatile private var highRoute: UsbStreamRoute.Verified? = null
    private var pendingHighRoute: UsbStreamRoute.Verified? = null
    @Volatile private var highModeError: String? = null
    @Volatile private var activeSrtPassphrase: String? = null
    @Volatile private var activeSrtPbkeylen: Int = 32
    private var pendingSrtPassphrase: String? = null
    private var pendingSrtPbkeylen: Int = 32
    @Volatile private var latestSrtTelemetry: dev.openstream.app.stream.SrtTelemetry? = null
    private var screenConsentPending = false
    private var screenConsentListenerGen = -1L
    private var screenConsentCallerGen = -1L
    private var screenConsentEncoder: MediaCodecVideoEncoder? = null
    private val adaptiveLock = Any()
    private var adaptiveController: AdaptiveBitrateController? = null
    private var adaptiveSession = -1L
    private var adaptiveFailed = false
    @Volatile private var liveBudgetCapBps: Int? = null
    @Volatile private var verifiedUsbRoute = false
    @Volatile private var adaptationPending = false
    @Volatile private var adaptiveFeedback = ""
    private val adaptationWorker = java.util.concurrent.Executors.newSingleThreadExecutor()


    private val reservedBy: String?
        get() = reservationState.confirmedSourceInstanceId

    private val reservedSlotLabel: String?
        get() = reservationState.confirmedReservation?.slotLabel?.takeIf { it.isNotBlank() }

    private val advertisedReservationId: String?
        get() = reservationState.advertisedSourceInstanceId

    private fun isPhoneBusy(): Boolean = reservationState.isBusy(phoneConnected)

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
            onReservationCommitted = {
                var cancelPendingAccept = false
                synchronized(this) {
                    if (reservedBy != null) {
                        val keyChanged = activeSrtPassphrase != pendingSrtPassphrase ||
                            activeSrtPbkeylen != pendingSrtPbkeylen
                        activeSrtPassphrase = pendingSrtPassphrase
                        activeSrtPbkeylen = pendingSrtPbkeylen
                        streamClient.sessionPassphrase = activeSrtPassphrase
                        streamClient.sessionPbkeylen = activeSrtPbkeylen
                        if (keyChanged && !phoneConnected && phoneServerRunning) {
                            cancelPendingAccept = true
                        }
                        if (streamConfig.requiresUsb) {
                            pendingHighRoute?.let { route ->
                                val routeChanged = highRoute != route
                                streamClient.requiredLocalAddress = route.localAddress
                                streamClient.requiredInterfaceName = route.interfaceName
                                streamClient.requiredPeerAddress = route.targetAddress
                                highRoute = route
                                if (routeChanged && !phoneConnected && phoneServerRunning) {
                                    cancelPendingAccept = true
                                }
                            }
                        }
                    }
                    pendingHighRoute = null
                    pendingSrtPassphrase = null
                }
                if (cancelPendingAccept) {
                    streamClient.disconnect()
                }
            },
            sessionProvider = {
                synchronized(this) {
                    ReceiverCapabilities.session(streamConfig, activeSrtPassphrase, activeSrtPbkeylen)
                }
            },
            batteryTemperatureProvider = { readBatteryTemperatureC() },
            batteryPercentProvider = { readBatteryPercent() },
            srtTelemetryProvider = { streamClient.telemetry() },
            syncTelemetryProvider = {
                val sample = latestSrtTelemetry
                val cfg = streamConfig
                CameraControlServer.buildSyncTelemetryJson(
                    srtLatencyMs = cfg.latencyMs,
                    rttMs = sample?.rttMs,
                    sendBufferMs = sample?.sendBufferMs,
                    fps = cfg.fps,
                    isUsbTransport = highRoute != null || cfg.requiresUsb,
                )
            },
            streamHealthProvider = { buildStreamHealthJson() },
            onBitrateCap = { capBps -> applyLiveBitrateCap(capBps) },
            onReserve = { sourceInstanceId, slotLabel, bitrateMbps ->
                reserveForSource(sourceInstanceId, slotLabel, bitrateMbps).also { accepted ->
                    if (accepted) {
                        runOnUiThread {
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
                // Fix stretched preview: adjust SurfaceView to maintain camera aspect ratio
                adjustPreviewAspectRatio()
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
        setupNavBarInsets()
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
        startPreviewIfAllowed()
        startPhoneServerIfAllowed()
        startPendingConnectIfReady()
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
        startPendingConnectIfReady()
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

    private fun startPendingConnectIfReady() {
        if (!pendingConnectAfterSettings || !activityStarted || !lifecycleStartGate.canStart()) return
        pendingConnectAfterSettings = false
        startStream(connectionTargetFromSettings())
    }

    override fun onStop() {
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
                try {
                    screenCaptureActive = true
                    camera.stop()
                    screenCapture.start(resultCode, data, expectedEncoder.inputSurface(), streamConfig.width,
                        streamConfig.height, resources.displayMetrics.densityDpi,
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                            getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
                                .getBoolean(SettingsActivity.KEY_MICROPHONE_ENABLED, true)) { reason ->
                        mainHandler.post {
                            stopScreenCapture()
                            stopStream()
                            statusDetail.text = reason
                            startPreviewIfAllowed()
                        }
                    }
                    findViewById<TextView>(R.id.btnStreamSource).text = "Source · Screen"
                    statusDetail.text = "Sharing screen · microphone or muted; app audio is not captured"
                } catch (error: Exception) {
                    stopScreenCapture()
                    stopStream()
                    statusDetail.text = "Screen sharing failed: ${error.message}"
                }
            } else if (!activityStarted) {
                phoneServerRunning = false
                listenerGeneration += 1
                stopStream()
            }
            return
        }
        if (requestCode == SETTINGS_REQUEST_CODE && resultCode == RESULT_OK &&
            data?.getBooleanExtra(SettingsActivity.EXTRA_CONNECT_AFTER_SAVE, false) == true
        ) {
            pendingConnectAfterSettings = true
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
        btnFlipCamera = findViewById(R.id.btnFlipCamera)
        btnSettings = findViewById(R.id.btnSettings)
        btnStop = findViewById(R.id.btnStop)
        screenOffOverlay = findViewById(R.id.screenOffOverlay)
        identifyOverlay = findViewById(R.id.identifyOverlay)
        bottomControls = findViewById(R.id.bottomControls)
    }

    private fun setupButtons() {
        findViewById<View>(R.id.btnProControls).setOnClickListener { showProCameraControls(this, camera) }
        findViewById<View>(R.id.btnStreamSource).setOnClickListener {
            if (streamConfig.requiresUsb) {
                statusDetail.text = "Select an SDR profile before screen sharing"
                return@setOnClickListener
            }
            if (screenCaptureActive) {
                stopScreenCapture()
                stopStream()
                findViewById<TextView>(R.id.btnStreamSource).text = "Source · Camera"
                startPreviewIfAllowed()
                startPhoneServerIfAllowed()
            } else if (activeTargetName == null) {
                statusDetail.text = "Connect to an OBS slot first, then select Screen"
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
        btnFlipCamera.setOnClickListener { flipCamera() }
        btnSettings.setOnClickListener {
            if (screenCaptureActive || screenConsentPending) {
                statusDetail.text = "Stop screen sharing before changing settings"
                return@setOnClickListener
            }
            val intent = Intent(this, SettingsActivity::class.java).putExtra("cameraId", camera.selectedCameraId())
            @Suppress("DEPRECATION")
            startActivityForResult(intent, SETTINGS_REQUEST_CODE)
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

    private val encodedMediaSink: dev.openstream.app.stream.EncodedMediaSink
        get() = streamClient

    private fun loadSavedStreamConfig(): StreamConfig {
        val saved = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getString(SettingsActivity.KEY_VIDEO_QUALITY, null)
            ?: return StreamConfig.Default1080p30
        return StreamConfig.forQuality(VideoQuality.fromPreference(saved))
    }

    private fun readBatteryTemperatureC(): Double? {
        val battery = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val tenths = battery.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return if (tenths == Int.MIN_VALUE) null else tenths / 10.0
    }

    private fun readBatteryPercent(): Int? {
        val battery = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val level = battery.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        return ((level * 100f) / scale).toInt().coerceIn(0, 100)
    }

    private fun createPhoneAdvertiser(): PhoneDiscoveryAdvertiser = PhoneDiscoveryAdvertiser(
        context = applicationContext,
        config = streamConfig,
        port = currentPort,
        busyProvider = { isPhoneBusy() },
        reservedByProvider = { advertisedReservationId },
        selectedObsHostProvider = { selectedObsHost },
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
        onStreamingStarted = {
            mainHandler.post {
                if (phoneConnected && phoneServerRunning) {
                    showLiveState(activeTargetName ?: "OBS")
                    mainHandler.removeCallbacks(statsTicker)
                    mainHandler.post(statsTicker)
                    if (streamConfig.requiresUsb) statusDetail.text = "${streamConfig.dynamicRange.uppercase()} over USB · local preview paused"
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
            highRoute = null
            pendingHighRoute = null
            highModeError = null
            streamClient.requiredLocalAddress = null
            streamClient.requiredInterfaceName = null
            streamClient.requiredPeerAddress = null
            activeSrtPassphrase = null
            pendingSrtPassphrase = null
            streamClient.sessionPassphrase = null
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
        return MediaCodecVideoEncoder(
            preference = streamConfig.codecPreference,
            width = streamConfig.width,
            height = streamConfig.height,
            fps = streamConfig.fps,
            bitrate = bitrate,
            keyframeIntervalSeconds = streamConfig.keyframeIntervalSeconds,
            onEncodedAccessUnit = { accessUnit ->
                val result = encodedMediaSink.sendVideoAccessUnit(accessUnit)
                if (result.recoveryRequired &&
                    streamClient.isCurrentSessionGeneration(result.sessionGeneration)
                ) {
                    handleMediaTransportFailure(result.sessionGeneration)
                }
            },
        )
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
        val nextBitrate = (bitrateMbps ?: streamConfig.bitrateMbps)
            .coerceIn(StreamConfig.MIN_BITRATE_MBPS, StreamConfig.MAX_BITRATE_MBPS) * 1_000_000
        synchronized(callerLifecycleLock) {
            if (activeStreamBitrate == nextBitrate) return
            activeStreamBitrate = nextBitrate
            if (activeTargetName == null) {
                encoder.stop()
                encoder = createVideoEncoder(activeStreamBitrate)
            }
        }
    }

    private fun setupGestureDetector() {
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
                if (!screenCaptureActive && ::camera.isInitialized) {
                    @Suppress("DEPRECATION")
                    val rotation = windowManager.defaultDisplay.rotation * 90
                    val accepted = camera.focusAtPreview(event.x / cameraPreview.width.coerceAtLeast(1),
                        event.y / cameraPreview.height.coerceAtLeast(1), rotation)
                    statusDetail.text = if (accepted) "Focus point set" else "Tap focus unavailable on this lens"
                }
                return true
            }
        })
        // Also handle pinch on the preview surface itself
        cameraPreview.setOnTouchListener { _, event ->
            scaleGestureDetector.onTouchEvent(event)
            focusGestures.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP) cameraPreview.performClick()
            true
        }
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
        // Turn off torch when switching cameras
        if (torchOn) {
            torchOn = false
            setTorchUi(false)
        }
        val wasStreaming = activeTargetName != null
        // Stop the encoder before switching cameras to avoid surface conflicts
        if (wasStreaming) {
            camera.stopStreaming()
            encoder.stop()
        }
        currentLens = lens
        runCatching { camera.switchLens(lens) }.onFailure { error ->
            Log.e("shin", "Lens switch failed", error)
            statusDetail.text = error.message ?: "Lens switch failed"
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
                            resetAdaptiveSession()
                            encoder.start()
                            camera.startStreaming(encoder.inputSurface(), streamConfig.hdr, streamConfig.requiresUsb)
                        }
                    }
                    result.onFailure { e ->
                        Log.e("shin", "Failed to restart encoder after lens switch", e)
                        mainHandler.post {
                            statusText.text = "Encoder error"
                            statusDetail.text = e.message ?: "Unknown"
                        }
                    }
                }, "shinLensRestart").apply { isDaemon = true; start() }
            }
            lensRestartRunnable = restart
            mainHandler.postDelayed(restart, LENS_RESTART_DELAY_MS)
        }
        buildLensButtons()
    }

    private fun flipCamera() {
        val target = if (currentLens.isFrontFacing) {
            availableLenses.firstOrNull { it.isBackFacing } ?: return
        } else {
            availableLenses.firstOrNull { it.isFrontFacing } ?: return
        }
        selectLens(target)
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
            btnKeepScreenOn.setBackgroundResource(R.drawable.bg_btn_accent)
            btnKeepScreenOn.setTextColor(getColor(R.color.os_black))
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnKeepScreenOn.text = "STAY"
            btnKeepScreenOn.setTextColor(getColor(R.color.os_text_secondary))
            btnKeepScreenOn.setBackgroundResource(R.drawable.bg_btn_ghost)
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
        if (enabled) {
            btnTorch.setBackgroundResource(R.drawable.bg_btn_accent)
            btnTorch.setTextColor(getColor(R.color.os_black))
        } else {
            btnTorch.setBackgroundResource(R.drawable.bg_btn_ghost)
            btnTorch.setTextColor(getColor(R.color.os_text_secondary))
        }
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
            "${device.sourceInstanceId}|${device.displayLabel}|${device.isUsb}|${device.busy}|${device.bitrateMbps}|${advertisedReservationId == device.sourceInstanceId}|$phoneConnected"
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
                isEnabled = enabled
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
                if (enabled) {
                    val sourceId = device.sourceInstanceId
                    setOnClickListener {
                        val latest = currentDevices.firstOrNull { it.sourceInstanceId == sourceId } ?: device
                        reserveForSlot(latest)
                    }
                }
            }
            obsSlotList.addView(card)
        }
    }

    private fun reserveForSlot(device: DiscoveredObsDevice) {
        if (device.busy && advertisedReservationId != device.sourceInstanceId) return
        selectedObsHost = device.host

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

        if (selectForSource(device.sourceInstanceId, device.displayLabel, device.bitrateMbps)) {
            statusText.text = "Selected ${device.displayLabel}"
            statusDetail.text = "Waiting for OBS acknowledgement"
            renderDisconnectVisibility()
            renderObsSlots(currentDevices)
        }
    }

    private fun slotAvailabilityLabel(
        device: DiscoveredObsDevice,
        reservedForThisPhone: Boolean,
    ): String {
        return when {
            reservedForThisPhone && phoneConnected -> "Live"
            reservedForThisPhone -> "Reserved"
            device.busy -> "Busy"
            else -> "Available"
        }
    }

    private fun handlePairingIntent(intent: Intent?) {
        val uri: Uri = intent?.data ?: return
        val sourceInstanceId = uri.getQueryParameter("sourceInstanceId")?.trim().orEmpty()
        if (sourceInstanceId.isNotBlank()) {
            selectedObsHost = uri.getQueryParameter("host")?.trim()?.ifEmpty { null }
            val slotLabel = uri.getQueryParameter("slotLabel")?.trim().orEmpty()
            val bitrateMbps = uri.getQueryParameter("bitrateMbps")?.toIntOrNull()
                ?.coerceIn(StreamConfig.MIN_BITRATE_MBPS, StreamConfig.MAX_BITRATE_MBPS)
            if (selectForSource(sourceInstanceId, slotLabel, bitrateMbps)) {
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
        streamClient.sessionPassphrase = null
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
            try {
                streamClient.connect(
                    url = target.toSrtCallerUrl(),
                    codecMime = encoder.codecName,
                    width = streamConfig.width,
                    height = streamConfig.height,
                    fps = streamConfig.fps,
                )
                synchronized(callerLifecycleLock) {
                    check(callerGeneration == generation) { "SRT caller connection was cancelled" }
                    resetAdaptiveSession()
                    encoder.start()
                    startAudioIfAllowed()
                    camera.startStreaming(encoder.inputSurface(), streamConfig.hdr, streamConfig.requiresUsb)
                }
                mainHandler.post {
                    if (callerGeneration != generation) return@post
                    activeTargetName = target.name
                    mainHandler.removeCallbacks(statsTicker)
                    mainHandler.post(statsTicker)
                    showLiveState(target.name)
                }
            } catch (error: Throwable) {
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
                    statusText.text = "Connection failed"
                    statusDetail.text = error.message ?: "Unknown error"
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

    /** Called on the HTTP worker before a reservation can authorize media. */
    @Synchronized
    private fun prepareHighMode(
        capabilities: JSONObject?,
        peer: String,
        localAddress: String,
        bitrateMbps: Int?,
    ): Boolean {
        if (ReceiverCapabilities.supportsSrtEncryption(capabilities) && streamClient.isEncryptionSupported) {
            pendingSrtPassphrase = if (phoneConnected && activeSrtPassphrase != null) {
                activeSrtPassphrase
            } else {
                ReceiverCapabilities.generateSessionPassphrase()
            }
            pendingSrtPbkeylen = ReceiverCapabilities.preferredSrtKeyLength(capabilities)
        } else {
            pendingSrtPassphrase = null
            pendingSrtPbkeylen = 32
        }
        if (!streamConfig.requiresUsb) {
            streamClient.requiredLocalAddress = null
            streamClient.requiredInterfaceName = null
            streamClient.requiredPeerAddress = null
            verifiedUsbRoute = peer.isNotBlank() &&
                UsbStreamRoute(this).verify(peer, currentPort, localAddress).route != null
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
        verifiedUsbRoute = true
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
                        streamClient.listen(
                            url = listenUrl,
                            codecMime = encoder.codecName,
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
                            resetAdaptiveSession()
                            encoder.start()
                            startAudioIfAllowed()
                            camera.startStreaming(encoder.inputSurface(), streamConfig.hdr, streamConfig.requiresUsb)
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

                    if (listenResult.isFailure && isListenerActive(generation)) {
                        val error = listenResult.exceptionOrNull()
                        if (streamConfig.requiresUsb) {
                            highRoute = null
                            highModeError = "USB high-mode startup failed: ${error?.message}. Check USB device binding and reserve again, or explicitly select SDR."
                        }
                        runOnUiThread {
                            if (!isListenerActive(generation)) return@runOnUiThread
                            statusText.text = "Listener error"
                            statusDetail.text = error?.message ?: "Unknown"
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
                            statusText.text = getString(R.string.status_ready)
                            statusDetail.text = highModeError ?: reservedSlotLabel?.let { "Holding $it for reconnect" }
                                ?: getString(R.string.status_waiting)
                        }
                    }
                }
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
        encoder.stop()
        audioEncoder.stop()
        if (updateStatus) {
            statusText.text = getString(R.string.status_stopped)
            statusDetail.text = "Camera preview remains active"
        }
    }

    // ─────────────────────────── Live state UI ───────────────────────────

    @Synchronized
    private fun selectForSource(
        sourceInstanceId: String,
        slotLabel: String = "",
        bitrateMbps: Int? = null,
    ): Boolean {
        val selection = ReservationSelection(
            sourceInstanceId = sourceInstanceId,
            slotLabel = slotLabel,
            bitrateMbps = bitrateMbps,
            obsHost = selectedObsHost,
        )
        if (!reservationState.beginSelection(selection)) return false
        useStreamBitrate(bitrateMbps)
        reservationGeneration += 1
        renderDisconnectVisibility()
        if (phoneConnected) {
            cancelReservationRelease()
        } else {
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
        val hadEncryption = activeSrtPassphrase != null
        activeSrtPassphrase = null
        pendingSrtPassphrase = null
        streamClient.sessionPassphrase = null
        if (streamConfig.requiresUsb || hadEncryption) streamClient.disconnect()
        highRoute = null
        pendingHighRoute = null
        verifiedUsbRoute = false
        synchronized(adaptiveLock) {
            liveBudgetCapBps = null
            adaptiveController?.setExternalCap(null)
        }
        selectedObsHost = null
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
                        statusText.text = "Connection timed out"
                        statusDetail.text = "Choose an OBS slot to try again"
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
                        statusText.text = "Disconnected"
                        statusDetail.text = "Choose an OBS slot to reconnect"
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
        liveBadge.visibility = View.VISIBLE
        btnStop.visibility = View.VISIBLE
        startLiveDotAnimation()
        statusText.text = getString(R.string.status_streaming, targetName)
        statusText.setTextColor(getColor(R.color.os_text_primary))
        statusDetail.text = "${streamConfig.width}×${streamConfig.height}@${streamConfig.fps} · ${activeStreamBitrate / 1_000_000} Mbps"
    }

    private fun hideLiveState() {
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
            mainHandler.post {
                findViewById<TextView>(R.id.btnStreamSource).text = "Source · Camera"
                statusDetail.text = "Screen sharing ended. Reconnect and grant consent to share again."
            }
        }
    }

    private fun buildStreamHealthJson(): JSONObject {
        val enabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(SettingsActivity.KEY_ADAPTIVE_BITRATE, true)
        val configuredMax = activeStreamBitrate
        val defaultMin = maxOf(250_000, configuredMax / 4)
        return synchronized(adaptiveLock) {
            val controller = adaptiveController
            JSONObject()
                .put("bitrateBps", controller?.currentBitrate ?: configuredMax)
                .put("maxBitrateBps", controller?.maxBitrateBps ?: configuredMax)
                .put("minBitrateBps", controller?.minBitrateBps ?: defaultMin)
                .put("budgetCapBps", controller?.externalCapBitrate ?: liveBudgetCapBps ?: JSONObject.NULL)
                .put("adaptiveEnabled", enabled && !adaptiveFailed)
                .put("congested", controller?.lastCongested ?: false)
                .put("lossRatio", controller?.lastLossRatio ?: 0.0)
                .put("retransmitRatio", controller?.lastRetransmitRatio ?: 0.0)
                .put("rttMs", controller?.lastRttMs ?: 0.0)
                .put("sendBufferMs", controller?.lastSendBufferMs ?: 0.0)
                .put("usbVerified", verifiedUsbRoute || highRoute != null)
        }
    }

    private fun resetAdaptiveSession() {
        synchronized(adaptiveLock) {
            adaptiveSession = -1L
            adaptiveController = null
            adaptiveFailed = false
        }
    }

    private fun applyLiveBitrateCap(capBps: Int?): CameraControlServer.BitrateCapResult {
        val enabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(SettingsActivity.KEY_ADAPTIVE_BITRATE, true)
        if (capBps == null) {
            val currentBitrate = synchronized(adaptiveLock) {
                liveBudgetCapBps = null
                adaptiveController?.setExternalCap(null)
                adaptiveController?.currentBitrate ?: activeStreamBitrate
            }
            return CameraControlServer.BitrateCapResult(
                accepted = true,
                appliedBitrateBps = currentBitrate,
                capBitrateBps = null,
                adaptiveEnabled = enabled && !adaptiveFailed,
            )
        }
        if (!enabled) {
            return CameraControlServer.BitrateCapResult(
                accepted = false,
                appliedBitrateBps = activeStreamBitrate,
                capBitrateBps = null,
                adaptiveEnabled = false,
                reason = "adaptive bitrate is disabled on this phone",
            )
        }
        val (alreadyFailed, nextBitrate, appliedBitrate, effectiveCap) = synchronized(adaptiveLock) {
            if (adaptiveFailed) {
                return@synchronized Quad(true, null, activeStreamBitrate, null)
            }
            liveBudgetCapBps = capBps
            val controller = adaptiveController
            if (controller != null) {
                val stepped = controller.setExternalCap(capBps)
                Quad(false, stepped, controller.currentBitrate, controller.externalCapBitrate)
            } else {
                val floor = maxOf(250_000, activeStreamBitrate / 4)
                val clamped = capBps?.coerceIn(floor, activeStreamBitrate)
                Quad(false, clamped, clamped ?: activeStreamBitrate, clamped)
            }
        }
        if (alreadyFailed) {
            return CameraControlServer.BitrateCapResult(
                accepted = false,
                appliedBitrateBps = appliedBitrate,
                capBitrateBps = null,
                adaptiveEnabled = false,
                reason = "encoder rejected runtime bitrate updates",
            )
        }
        if (nextBitrate != null) {
            val encoderAccepted = synchronized(callerLifecycleLock) {
                if (activeTargetName != null || phoneConnected) {
                    encoder.setBitrate(nextBitrate)
                } else {
                    true
                }
            }
            if (!encoderAccepted) {
                synchronized(adaptiveLock) { adaptiveFailed = true }
                return CameraControlServer.BitrateCapResult(
                    accepted = false,
                    appliedBitrateBps = activeStreamBitrate,
                    capBitrateBps = null,
                    adaptiveEnabled = false,
                    reason = "encoder rejected runtime bitrate update",
                )
            }
        }
        return CameraControlServer.BitrateCapResult(
            accepted = true,
            appliedBitrateBps = appliedBitrate,
            capBitrateBps = effectiveCap,
            adaptiveEnabled = true,
        )
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun updateAdaptiveBitrate() {
        if (adaptationPending || adaptationWorker.isShutdown) return
        adaptationPending = true
        adaptationWorker.execute {
            try {
                val sample = streamClient.telemetry() ?: run {
                    latestSrtTelemetry = null
                    adaptiveFeedback = "SRT telemetry unavailable"
                    return@execute
                }
                latestSrtTelemetry = sample
                val enabled = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
                    .getBoolean(SettingsActivity.KEY_ADAPTIVE_BITRATE, true)
                val nowMs = android.os.SystemClock.elapsedRealtime()
                val batteryTempC = readBatteryTemperatureC()
                var initialCapBitrate: Int? = null
                val next: Int? = synchronized(adaptiveLock) {
                    if (adaptiveSession != sample.sessionGeneration) {
                        adaptiveSession = sample.sessionGeneration
                        val controller = AdaptiveBitrateController(activeStreamBitrate)
                        adaptiveController = controller
                        adaptiveFailed = false
                        if (enabled) {
                            initialCapBitrate = controller.setExternalCap(liveBudgetCapBps)
                        }
                    }
                    if (!enabled || adaptiveFailed) {
                        adaptiveFeedback = if (adaptiveFailed) "Encoder rejected adaptive bitrate" else "Fixed bitrate"
                        return@synchronized null
                    }
                    val controller = adaptiveController ?: return@synchronized null
                    controller.update(sample, nowMs, batteryTempC) ?: initialCapBitrate
                }
                if (!enabled) return@execute
                if (next != null) {
                    val rejected = synchronized(callerLifecycleLock) {
                        streamClient.isCurrentSessionGeneration(sample.sessionGeneration) && !encoder.setBitrate(next)
                    }
                    if (rejected) {
                        synchronized(adaptiveLock) { adaptiveFailed = true }
                    }
                }
                synchronized(adaptiveLock) {
                    val controller = adaptiveController ?: return@synchronized
                    val capSuffix = controller.externalCapBitrate?.let { cap ->
                        String.format(" · cap %.1f", cap / 1_000_000.0)
                    }.orEmpty()
                    val statusSuffix = when {
                        adaptiveFailed -> " · adaptive unavailable"
                        controller.thermallyThrottled -> " · thermal cap"
                        else -> " · adaptive"
                    }
                    adaptiveFeedback = String.format("%.1f Mbps · RTT %.0f ms · queue %.0f ms%s%s",
                        controller.currentBitrate / 1_000_000.0, sample.rttMs, sample.sendBufferMs,
                        capSuffix,
                        statusSuffix)
                }
            } finally { adaptationPending = false }
        }
    }

    private fun renderStreamStats(forceFailure: Boolean = false) {
        val targetName = activeTargetName ?: return
        updateAdaptiveBitrate()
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

    private fun connectionTargetFromSettings(): ConnectionTarget {
        val settingsPrefs = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE)
        val host = settingsPrefs.getString(SettingsActivity.KEY_OBS_HOST, ConnectionTarget.DEFAULT_HOST)
            ?.trim().orEmpty().ifBlank { ConnectionTarget.DEFAULT_HOST }
        val port = settingsPrefs.getInt(SettingsActivity.KEY_OBS_PORT, ConnectionTarget.DEFAULT_PORT)
        val latencyMs = settingsPrefs.getInt(SettingsActivity.KEY_LATENCY, ConnectionTarget.DEFAULT_LATENCY_MS)
        return ConnectionTarget(
            name = ConnectionTarget.DEFAULT_NAME,
            host = host,
            port = port.coerceIn(1, 65535),
            latencyMs = latencyMs.coerceIn(80, 200),
        )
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
            btnScreenOff.setBackgroundResource(R.drawable.bg_btn_accent)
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
            btnScreenOff.setBackgroundResource(R.drawable.bg_btn_ghost)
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
        phoneAdvertiser = PhoneDiscoveryAdvertiser(
            context = this,
            config = streamConfig,
            port = currentPort,
            busyProvider = { isPhoneBusy() },
            reservedByProvider = { advertisedReservationId },
            selectedObsHostProvider = { selectedObsHost },
        )
        phoneAdvertiser.start()
        if (wasListenerMode) {
            startPhoneServerIfAllowed()
        }
    }

    // ─────────────────────────── Preview aspect ratio fix ───────────────────────────

    private fun adjustPreviewAspectRatio() {
        // Camera outputs in landscape (e.g. 1920x1080) but phone is portrait
        // The preview surface should match the camera aspect ratio to avoid stretching
        val cameraAspect = streamConfig.width.toFloat() / streamConfig.height.toFloat()
        // In portrait, the preview aspect should be height/width = 16/9
        val targetAspect = cameraAspect // = 16:9

        val containerWidth = previewContainer.width
        val containerHeight = previewContainer.height
        if (containerWidth == 0 || containerHeight == 0) return

        val containerAspect = containerWidth.toFloat() / containerHeight.toFloat()
        // In portrait, we want the preview to fill width and adjust height
        val targetWidth: Int
        val targetHeight: Int
        if (containerAspect > (1f / targetAspect)) {
            // Container is wider than needed — match height, crop width
            targetHeight = containerHeight
            targetWidth = (containerHeight / targetAspect).toInt()
        } else {
            // Container is taller than needed — match width, crop height
            targetWidth = containerWidth
            targetHeight = (containerWidth * targetAspect).toInt()
        }

        val lp = cameraPreview.layoutParams as FrameLayout.LayoutParams
        lp.width = targetWidth
        lp.height = targetHeight
        lp.gravity = Gravity.CENTER
        cameraPreview.layoutParams = lp
    }

    // ─────────────────────────── Nav bar insets (3-button nav fix) ───────────────────────────

    private fun setupNavBarInsets() {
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
                resources.getDimensionPixelSize(R.dimen.os_spacing_xl) + navBarHeight,
            )
            insets
        }
        // Request insets
        bottomControls.requestApplyInsets()
    }

    companion object {
        private const val RECONNECT_RESERVATION_MS = 45_000L
        private const val IDENTIFY_OVERLAY_MS = 3_000L
        private const val LENS_RESTART_DELAY_MS = 500L
        private const val IRL_LIVE_RECHECK_MS = 1_000L
        private const val LISTENER_POLL_MS = 250L
        private const val LISTENER_RETRY_MS = 750L
        private const val LISTENER_STOP_TIMEOUT_MS = 2_000L
        private const val SETTINGS_REQUEST_CODE = 200
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
        )
    }
}
