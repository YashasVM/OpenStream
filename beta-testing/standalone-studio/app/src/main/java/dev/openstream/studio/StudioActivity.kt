package dev.openstream.studio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import dev.openstream.studio.audio.AudioMixerPanelView
import dev.openstream.studio.chat.ChatSetupPanelView
import dev.openstream.studio.irl.LivePlatform
import dev.openstream.studio.irl.LiveHud
import dev.openstream.studio.irl.SenderHealth
import dev.openstream.studio.irl.senderHealth
import dev.openstream.studio.irl.LiveQuality
import dev.openstream.studio.irl.LiveSettings
import dev.openstream.studio.irl.LiveStatus
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

class StudioActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var preview: SurfaceView
    private lateinit var controls: FrameLayout
    private lateinit var coolOverlay: FrameLayout
    private lateinit var coolStatusText: TextView
    private lateinit var statusPill: LinearLayout
    private lateinit var telemetryView: NetworkTelemetryView
    private lateinit var statusDot: View
    private lateinit var status: TextView
    private lateinit var streamButton: LinearLayout
    private lateinit var streamLabel: TextView
    private lateinit var streamDot: View
    private lateinit var muteButton: ImageView
    private lateinit var transitionButton: TextView
    private lateinit var lensBar: LinearLayout
    private lateinit var zoomReadout: TextView
    private val scenePills = mutableListOf<TextView>()
    private val lensPills = mutableListOf<Pair<StudioLensOption, TextView>>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var studio: StudioService? = null
    private var bound = false
    private var clean = false
    private var coolMode = false
    private var lastCoolTapMs = 0L
    private var live = false
    private var scene = Scene.Main
    private var effect = Effect.Move
    private var selectedStinger: Stinger? = null
    private val stingers = mutableListOf<Stinger>()
    private var currentZoom = 1f
    private var torchOn = false
    private var pinchBaseZoom = 1f
    private var pinchBaseSpan = 0f
    private var pinchZooming = false

    private val preferences by lazy { getSharedPreferences("studio_transitions", MODE_PRIVATE) }
    private val streamPreferences by lazy { getSharedPreferences("studio_stream", MODE_PRIVATE) }
    private val displayManager by lazy { getSystemService(DisplayManager::class.java) }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (preview.display?.displayId == displayId) studio?.rotate(displayRotation())
        }
    }
    private var gesture: Gesture? = null

    private data class Gesture(val source: Source, val x: Float, val y: Float) {
        var rect = source.rect
        var span = 0f
        var scaled = false
        var dragged = false
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = (binder as StudioService.LocalBinder).studio
            studio = service
            updateMuteBubble(service.controls().muted)
            service.observe(::showStatus)
            service.mirror(clean)
            service.setPreviewMuted(coolMode)
            attachPreview()
            mainHandler.postDelayed({ refreshLensBar() }, 250)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            studio = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashRecorder()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        loadStingers()
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = object : SurfaceView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val fitted = studioFit(View.MeasureSpec.getSize(widthMeasureSpec), View.MeasureSpec.getSize(heightMeasureSpec))
                setMeasuredDimension(fitted.width, fitted.height)
            }
        }.apply {
            holder.addCallback(this@StudioActivity)
            setOnTouchListener { view, event -> touch(view, event) }
            contentDescription = "Live preview. Drag or pinch a source to reposition it, or pinch to zoom."
        }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        controls = FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        root.addView(controls, FrameLayout.LayoutParams(-1, -1))

        // Top floating overlay (status pill on left, pro icon bubbles + Go Live on right)
        controls.addView(topOverlay(), FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply {
            setMargins(dp(16), dp(14), dp(16), 0)
        })

        // Bottom-center stack: Lens/Zoom bar neatly above Scene + Transition dock
        val bottomCenter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(lensZoomBar(), LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) })
            addView(bottomDock(), LinearLayout.LayoutParams(-2, -2))
        }
        controls.addView(bottomCenter, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(dp(12), 0, dp(12), dp(14))
        })

        // Bottom-right OpenStream brand mark in clean Apple-style typography
        controls.addView(bottomRightBrand(), FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(18), dp(18))
        })

        // Cool / Pocket Mode OLED black overlay (cuts 2-4W display + GPU preview heat while live)
        coolOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            coolStatusText = TextView(this@StudioActivity).apply {
                text = "COOL MODE · STREAM RUNNING\nDouble-tap to wake display"
                setTextColor(0x55FFFFFF)
                textSize = 13f
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            addView(coolStatusText, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            setOnClickListener {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastCoolTapMs <= 450L) {
                    setCoolMode(false)
                } else {
                    lastCoolTapMs = now
                }
            }
        }
        root.addView(coolOverlay, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
        root.post { fullscreen() }
        handlePairingIntent(intent)
        showLastCrashIfAny()
    }

    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val trace = android.util.Log.getStackTraceString(throwable)
                getSharedPreferences("studio_crash", MODE_PRIVATE).edit()
                    .putString("last_trace", "Thread: ${thread.name}\n$trace").commit()
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun showLastCrashIfAny() {
        val prefs = getSharedPreferences("studio_crash", MODE_PRIVATE)
        val trace = prefs.getString("last_trace", null) ?: return
        prefs.edit().remove("last_trace").apply()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Previous crash report")
            .setMessage(trace.take(3000))
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText("crash", trace))
                toast("Crash log copied")
            }
            .setNegativeButton("Dismiss", null)
            .show()
    }

    override fun onStart() {
        super.onStart()
        displayManager.registerDisplayListener(displayListener, null)
        if (!allowed(Manifest.permission.CAMERA)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), PERMISSIONS)
        } else bindStudio()
    }

    private fun bindStudio() {
        if (!bound) bound = bindService(Intent(this, StudioService::class.java), connection, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        displayManager.unregisterDisplayListener(displayListener)
        studio?.preview(null, displayRotation())
        studio?.observe(null)
        studio = null
        if (bound) unbindService(connection)
        bound = false
        super.onStop()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == PERMISSIONS && allowed(Manifest.permission.CAMERA)) bindStudio()
    }

    private fun allowed(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun fullscreen() = runCatching {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.apply {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = 5894
        }
    }

    private fun setClean(value: Boolean) {
        clean = value
        controls.animate().cancel()
        if (clean) {
            controls.animate().alpha(0f).setDuration(160).withEndAction {
                if (clean) controls.visibility = View.GONE
            }.start()
        } else {
            controls.alpha = 0f
            controls.visibility = View.VISIBLE
            controls.animate().alpha(1f).setDuration(180).start()
        }
        preview.contentDescription = if (clean) "Clean preview. Tap to restore controls." else "Live preview"
        studio?.mirror(clean)
        fullscreen()
    }

    private fun setCoolMode(enabled: Boolean) {
        coolMode = enabled
        lastCoolTapMs = 0L
        coolOverlay.visibility = if (enabled) View.VISIBLE else View.GONE
        studio?.setPreviewMuted(enabled)
        runCatching {
            val attrs = window.attributes
            attrs.screenBrightness = if (enabled) 0.01f else android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = attrs
        }
        fullscreen()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        attachPreview()
        mainHandler.postDelayed({ refreshLensBar() }, 300)
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { studio?.preview(null, displayRotation()) }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        preview.display?.rotation ?: windowManager.defaultDisplay.rotation

    private fun attachPreview() {
        studio?.preview(preview.holder.surface.takeIf { it.isValid }, displayRotation())
    }

    // ─── Top Floating Overlay ────────────────────────────────────────────────────

    private fun topOverlay() = FrameLayout(this).apply {
        statusPill = LinearLayout(this@StudioActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(7), dp(13), dp(7))
            background = pillDrawable(0x9E0E121B.toInt(), 0x2EFFFFFF)
            visibility = View.GONE
            statusDot = View(this@StudioActivity).apply {
                background = circleDrawable(0xFFEF4444.toInt())
            }
            addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(7) })
            status = TextView(this@StudioActivity).apply {
                setTextColor(Color.WHITE)
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(240)
            }
            addView(status)
        }
        val leftBubbles = LinearLayout(this@StudioActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusPill, LinearLayout.LayoutParams(-2, dp(38)))
            telemetryView = NetworkTelemetryView(this@StudioActivity).apply {
                visibility = View.GONE
                onClearCacheClick = {
                    studio?.clearCache { ok ->
                        toast(if (ok) "Cache cleared → 20s backup" else "Could not reach PC Relay")
                    }
                }
            }
            addView(telemetryView, LinearLayout.LayoutParams(dp(208), -2).apply { topMargin = dp(6) })
        }
        addView(leftBubbles, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.TOP))

        val rightBubbles = LinearLayout(this@StudioActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            muteButton = iconBubble(R.drawable.ic_mic, "Toggle microphone mute") {
                studio?.let {
                    val muted = !it.controls().muted
                    it.setMuted(muted)
                    updateMuteBubble(muted)
                }
            }
            addView(muteButton, iconMargins())
            addView(iconBubble(R.drawable.ic_mixer, "Audio mixer") { openAudioMixer() }, iconMargins())
            addView(iconBubble(R.drawable.ic_chat, "Live chat") { openChatSetup() }, iconMargins())
            addView(iconBubble(R.drawable.ic_clean, "Clean view") { setClean(true) }, iconMargins())
            val coolButton = TextView(this@StudioActivity).apply {
                text = "Cool"
                textSize = 11.5f
                setTextColor(0xFF93C5FD.toInt())
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(11), dp(8), dp(11), dp(8))
                background = pillDrawable(0x880E121B.toInt(), 0x3393C5FD)
                attachPressFeedback(this)
                contentDescription = "Cool pocket mode: dims OLED and pauses preview while streaming at full quality"
                setOnClickListener { setCoolMode(true) }
            }
            addView(coolButton, LinearLayout.LayoutParams(-2, dp(38)).apply { marginEnd = dp(6) })
            addView(iconBubble(R.drawable.ic_settings, "Stream settings") { openStreamSettings() }, iconMargins())

            streamButton = LinearLayout(this@StudioActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(9), dp(16), dp(9))
                background = pillDrawable(0xEBE11D48.toInt(), 0x44FFFFFF)
                attachPressFeedback(this)
                streamDot = View(this@StudioActivity).apply {
                    background = circleDrawable(Color.WHITE)
                }
                addView(streamDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(7) })
                streamLabel = TextView(this@StudioActivity).apply {
                    text = "Go Live"
                    textSize = 12.5f
                    setTextColor(Color.WHITE)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    letterSpacing = -0.01f
                }
                addView(streamLabel)
                setOnClickListener {
                    if (live) studio?.stopStream() else quickGoLive()
                }
            }
            addView(streamButton)
        }
        addView(rightBubbles, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.TOP))
    }

    // ─── Lens & Zoom Bar ─────────────────────────────────────────────────────────

    private fun lensZoomBar() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(3), dp(4), dp(3))
        background = pillDrawable(0x8A0E121B.toInt(), 0x24FFFFFF)
        lensBar = this
        zoomReadout = TextView(this@StudioActivity)
        refreshLensBar()
    }

    private fun refreshLensBar() {
        val service = studio
        val lenses = service?.backLenses().orEmpty()
        currentZoom = service?.currentZoom() ?: currentZoom
        val showBackControls = scene != Scene.Front && scene != Scene.Pause
        lensBar.visibility = if (showBackControls) View.VISIBLE else View.GONE
        lensBar.removeAllViews()
        lensPills.clear()

        // Zoom out button
        lensBar.addView(zoomStepButton("−") { stepZoom(-0.5f) })

        val displayLenses = if (lenses.isNotEmpty()) lenses else listOf(StudioLensOption("1×", "", 1f))
        displayLenses.forEach { option ->
            val pill = TextView(this).apply {
                text = option.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(5), dp(10), dp(5))
                attachPressFeedback(this)
                setOnClickListener {
                    studio?.selectLens(option) { applied ->
                        currentZoom = applied
                        updateZoomHighlights()
                    }
                }
            }
            lensPills.add(option to pill)
            lensBar.addView(pill, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
        }

        // Live zoom readout when zoomed between presets
        zoomReadout = TextView(this).apply {
            textSize = 11f
            setTextColor(0xFFD1D5DB.toInt())
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(6), 0, dp(6), 0)
            visibility = View.GONE
        }
        lensBar.addView(zoomReadout)

        // Zoom in button
        lensBar.addView(zoomStepButton("+") { stepZoom(0.5f) })

        // Torch toggle button
        val torchButton = TextView(this).apply {
            text = if (torchOn) "🔦 ON" else "🔦"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = if (torchOn) pillDrawable(0xFFF59E0B.toInt(), 0) else null
            setTextColor(if (torchOn) 0xFF0A0D12.toInt() else 0xCCFFFFFF.toInt())
            attachPressFeedback(this)
            setOnClickListener {
                val target = !torchOn
                studio?.setTorch(target) { applied ->
                    torchOn = applied
                    text = if (torchOn) "🔦 ON" else "🔦"
                    background = if (torchOn) pillDrawable(0xFFF59E0B.toInt(), 0) else null
                    setTextColor(if (torchOn) 0xFF0A0D12.toInt() else 0xCCFFFFFF.toInt())
                }
            }
        }
        lensBar.addView(torchButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
        updateZoomHighlights()
    }

    private fun zoomStepButton(symbol: String, onClick: () -> Unit) = TextView(this).apply {
        text = symbol
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(0xE6FFFFFF.toInt())
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(dp(10), dp(3), dp(10), dp(3))
        attachPressFeedback(this)
        setOnClickListener { onClick() }
    }

    private fun stepZoom(delta: Float) {
        val service = studio ?: return
        val next = if (currentZoom < 1f && delta > 0f) 1f else currentZoom + delta
        service.setZoom(next) { applied ->
            currentZoom = applied
            updateZoomHighlights()
        }
    }

    private fun updateZoomHighlights() {
        var matchedPreset = false
        lensPills.forEach { (option, pill) ->
            val active = abs(currentZoom - option.zoomRatio) < 0.15f
            if (active) matchedPreset = true
            pill.background = if (active) pillDrawable(0xEEF8FAFC.toInt(), 0) else null
            pill.setTextColor(if (active) 0xFF0A0D12.toInt() else 0xCCFFFFFF.toInt())
            pill.typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        if (!matchedPreset) {
            zoomReadout.text = String.format(Locale.ROOT, "%.1f×", currentZoom)
            zoomReadout.visibility = View.VISIBLE
        } else {
            zoomReadout.visibility = View.GONE
        }
    }

    // ─── Bottom Scene Dock & Bottom-Right OpenStream Brand ───────────────────────

    private fun bottomDock() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        val sceneCapsule = LinearLayout(this@StudioActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = pillDrawable(0x960E121B.toInt(), 0x28FFFFFF)
            scenePills.clear()
            Scene.entries.forEach { target ->
                val pill = TextView(this@StudioActivity).apply {
                    text = shortSceneLabel(target)
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding(dp(13), dp(7), dp(13), dp(7))
                    attachPressFeedback(this)
                    setOnClickListener {
                        scene = target
                        studio?.select(target, effect, selectedStinger)
                        updateScenePills()
                        refreshLensBar()
                    }
                }
                scenePills.add(pill)
                addView(pill, LinearLayout.LayoutParams(-2, -2).apply {
                    if (target != Scene.entries.last()) marginEnd = dp(2)
                })
            }
            updateScenePills()
        }
        addView(sceneCapsule, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })

        transitionButton = pillButton("✦ ${selectedStinger?.name ?: shortEffectLabel(effect)}") {
            transitions()
        }.apply {
            maxWidth = dp(148)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            contentDescription = "Choose scene transition"
        }
        addView(transitionButton)
    }

    private fun bottomRightBrand() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        alpha = 0.86f
        setPadding(dp(6), dp(4), dp(4), dp(4))
        setOnClickListener { view ->
            view.animate().alpha(0f).setDuration(150).withEndAction {
                view.visibility = View.GONE
            }.start()
        }
        addView(ImageView(this@StudioActivity).apply {
            setImageResource(R.drawable.ic_openstream_mark)
        }, LinearLayout.LayoutParams(dp(22), dp(15)).apply { marginEnd = dp(5) })
        addView(TextView(this@StudioActivity).apply {
            text = "OpenStream"
            textSize = 13f
            setTextColor(0xF2FFFFFF.toInt())
            // SF Pro / Apple-style clean neo-grotesque weight + tight tracking
            typeface = if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.SANS_SERIF, 600, false)
            else Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = -0.025f
            setShadowLayer(6f, 0f, 1.5f, 0x99000000.toInt())
        })
    }

    private fun shortSceneLabel(target: Scene) = when (target) {
        Scene.Main -> "Main"
        Scene.Front -> "Front"
        Scene.Pip -> "PiP"
        Scene.Split -> "Split"
        Scene.Pause -> "BRB"
    }

    private fun shortEffectLabel(target: Effect) = when (target) {
        Effect.Cut -> "Cut"
        Effect.Fade -> "Fade"
        Effect.Wipe -> "Slide"
        Effect.Move -> "Move"
    }

    private fun updateScenePills() {
        scenePills.forEachIndexed { index, pill ->
            val active = Scene.entries[index] == scene
            pill.background = if (active) pillDrawable(0xF2F8FAFC.toInt(), 0) else null
            pill.setTextColor(if (active) 0xFF0A0D12.toInt() else 0xD8FFFFFF.toInt())
            pill.typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun updateMuteBubble(muted: Boolean) {
        muteButton.setImageResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        muteButton.background = if (muted) pillDrawable(0xD9DC2626.toInt(), 0x44FFFFFF)
        else pillDrawable(0x940E121B.toInt(), 0x28FFFFFF)
    }

    private fun iconBubble(resId: Int, description: String, action: () -> Unit) = ImageView(this).apply {
        setImageResource(resId)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(9)
        setPadding(pad, pad, pad, pad)
        background = pillDrawable(0x940E121B.toInt(), 0x28FFFFFF)
        contentDescription = description
        attachPressFeedback(this)
        setOnClickListener { action() }
    }

    private fun iconMargins() = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(7) }

    private fun pillButton(
        label: String,
        fill: Int = 0x940E121B.toInt(),
        stroke: Int = 0x28FFFFFF,
        bold: Boolean = false,
        action: () -> Unit,
    ) = TextView(this).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif-medium", if (bold) Typeface.BOLD else Typeface.NORMAL)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = pillDrawable(fill, stroke)
        attachPressFeedback(this)
        setOnClickListener { action() }
    }

    private fun pillDrawable(fill: Int, stroke: Int, radiusDp: Int = 999) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun circleDrawable(fill: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
    }

    private fun attachPressFeedback(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(75).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
    }

    private fun showStatus(hud: LiveHud, warning: String) {
        val update = hud.status
        live = update is LiveStatus.Live || update is LiveStatus.Connecting || update is LiveStatus.Reconnecting
        streamLabel.text = if (live) "Stop" else "Go Live"
        streamDot.background = circleDrawable(if (live) 0xFFFFFFFF.toInt() else 0xE6FFFFFF.toInt())
        streamButton.background = if (live) pillDrawable(0xEBDC2626.toInt(), 0x55FFFFFF)
        else pillDrawable(0xEBE11D48.toInt(), 0x44FFFFFF)
        val label = when (update) {
            LiveStatus.Idle -> ""
            LiveStatus.Connecting -> "Connecting…"
            is LiveStatus.Live -> "LIVE"
            is LiveStatus.Reconnecting -> "Reconnecting ${update.retryInSeconds}s"
            is LiveStatus.Error -> update.message
        }
        val thermal = if (hud.thermalWarning && live) "Thermal warning" else ""
        val combined = listOf(label, warning, thermal).filter { it.isNotBlank() }.joinToString(" · ")
        if (combined.isBlank()) {
            statusPill.visibility = View.GONE
        } else {
            statusPill.visibility = View.VISIBLE
            status.text = combined
            val dotColor = when {
                update is LiveStatus.Live && warning.isBlank() -> 0xFFEF4444.toInt()
                update is LiveStatus.Error -> 0xFFF97316.toInt()
                else -> 0xFFFACC15.toInt()
            }
            statusDot.background = circleDrawable(dotColor)
        }
        val showTelemetry = live || update is LiveStatus.Connecting || update is LiveStatus.Reconnecting
        telemetryView.visibility = if (showTelemetry) View.VISIBLE else View.GONE
        if (!showTelemetry) {
            telemetryView.reset()
            return
        }
        telemetryView.update(hud)
    }

    // ─── Touch: Drag/Pinch Sources OR Pinch-to-Zoom Camera ──────────────────────

    private fun touch(view: View, event: MotionEvent): Boolean {
        if (clean) {
            if (event.actionMasked == MotionEvent.ACTION_UP) setClean(false)
            return true
        }
        val service = studio ?: return false
        val x = event.x / view.width
        val y = event.y / view.height
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pinchZooming = false
                val hit = service.sources().lastOrNull { it.rect.contains(x, y) }
                // Only treat non-fullscreen overlays (PiP, Split, Chat) as draggable/pinch-resizable sources
                gesture = hit?.takeIf { it.rect != SourceRect.Full }?.let { Gesture(it, x, y) }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount == 2) {
                    val g = gesture
                    if (g != null) {
                        g.rect = service.sources().find { source -> source.id == g.source.id }?.rect ?: g.rect
                        g.span = span(event).coerceAtLeast(1f)
                        g.scaled = true
                    } else if (scene != Scene.Front && scene != Scene.Pause) {
                        pinchZooming = true
                        pinchBaseSpan = span(event).coerceAtLeast(1f)
                        pinchBaseZoom = currentZoom
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val g = gesture
                if (g != null) {
                    if (event.pointerCount >= 2 && g.span > 0f) {
                        val base = g.rect
                        val scale = (span(event) / g.span).coerceIn(.12f / min(base.w, base.h), 1f / maxOf(base.w, base.h))
                        val w = base.w * scale
                        val h = base.h * scale
                        service.edit(g.source.id, base.place(base.x + (base.w - w) / 2, base.y + (base.h - h) / 2, w, h))
                    } else if (!g.scaled && (g.dragged || abs(x - g.x) > .008f || abs(y - g.y) > .008f)) {
                        g.dragged = true
                        val base = g.source.rect
                        service.edit(g.source.id, base.place(base.x + x - g.x, base.y + y - g.y))
                    }
                } else if (pinchZooming && event.pointerCount >= 2 && pinchBaseSpan > 0f) {
                    val target = pinchBaseZoom * (span(event) / pinchBaseSpan)
                    service.setZoom(target) { applied ->
                        currentZoom = applied
                        updateZoomHighlights()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val current = gesture
                if (current != null && !current.dragged && !current.scaled && scene == Scene.Pip &&
                    current.source.id in setOf(SourceId.Front, SourceId.Back)) {
                    service.swapPip()
                }
                gesture = null
                pinchZooming = false
                view.performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                gesture = null
                pinchZooming = false
            }
        }
        return true
    }

    private fun span(event: MotionEvent) =
        hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))

    // ─── Modern Dark Sheet Dialog Helper ─────────────────────────────────────────

    private fun showDarkSheet(
        title: String,
        body: View,
        onDismiss: (() -> Unit)? = null,
    ): Dialog {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(0xF511141B.toInt(), 0x26FFFFFF, radiusDp = 20)
            clipToOutline = true
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(14), dp(12))
            setBackgroundColor(0xFF151923.toInt())
            addView(TextView(this@StudioActivity).apply {
                text = title
                textSize = 15f
                setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(this@StudioActivity).apply {
                text = "Done"
                textSize = 12.5f
                setTextColor(0xFF0A0D12.toInt())
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = pillDrawable(0xFFF8FAFC.toInt(), 0)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setOnClickListener { dialog.dismiss() }
            })
        }
        card.addView(header, LinearLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(this).apply { addView(body) }
        card.addView(scroll, LinearLayout.LayoutParams(-1, -2))
        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val width = (resources.displayMetrics.widthPixels * 0.56f).toInt().coerceIn(dp(340), dp(480))
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.setOnDismissListener {
            onDismiss?.invoke()
            fullscreen()
        }
        dialog.show()
        return dialog
    }

    // ─── Audio Mixer, Live Chat, and Stream Settings Sheets ─────────────────────

    private fun openAudioMixer() {
        val service = studio ?: return
        showDarkSheet("Audio Mixer", AudioMixerPanelView(this, service.audioProcessor)) {
            updateMuteBubble(service.controls().muted)
        }
    }

    private fun openChatSetup() {
        val service = studio ?: return
        showDarkSheet("Live Chat", ChatSetupPanelView(this, service.liveChat))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePairingIntent(intent)
    }

    private fun handlePairingIntent(intent: Intent?) {
        val raw = intent?.dataString ?: return
        if (!raw.startsWith("openstreamirl://pair")) return
        runCatching {
            dev.openstream.studio.irl.PcRelayPairing.parse(raw)
            val saved = loadSavedStreamSettings()
            saveStreamSettings(
                saved.copy(
                    platform = LivePlatform.PC_RELAY,
                    server = raw,
                    key = "",
                    quality = LiveQuality.P1080,
                ),
            )
            toast("Paired with Home PC Relay! Tap Go Live.")
        }.onFailure { err ->
            toast(err.message ?: "Invalid Home PC Relay pairing link.")
        }
    }

    private fun loadSavedStreamSettings(): LiveSettings {
        val platforms = listOf(
            LivePlatform.PC_RELAY,
            LivePlatform.YOUTUBE,
            LivePlatform.TWITCH,
            LivePlatform.CUSTOM_RTMP,
            LivePlatform.CUSTOM_SRT,
        )
        val platformName = streamPreferences.getString("platform", LivePlatform.PC_RELAY.name)
        val platform = platforms.firstOrNull { it.name == platformName } ?: LivePlatform.PC_RELAY
        val server = streamPreferences.getString("server", platform.server) ?: platform.server
        val key = streamPreferences.getString("key", "") ?: ""
        val qualityName = streamPreferences.getString("quality", LiveQuality.P1080.name)
        val quality = LiveQuality.entries.firstOrNull { it.name == qualityName } ?: LiveQuality.P1080
        val cacheSeconds = streamPreferences.getInt("cache_seconds", LiveSettings.DEFAULT_CACHE_SECONDS)
        val preferVbr = streamPreferences.getBoolean("prefer_vbr", false)
        return LiveSettings(platform, server, key, quality, cacheSeconds, preferVbr)
    }

    private fun saveStreamSettings(settings: LiveSettings) {
        streamPreferences.edit()
            .putString("platform", settings.platform.name)
            .putString("server", settings.server)
            .putString("key", settings.key)
            .putString("quality", settings.quality.name)
            .putInt("cache_seconds", settings.normalizedCacheSeconds)
            .putBoolean("prefer_vbr", settings.preferVbr)
            .apply()
    }

    private fun quickGoLive() {
        if (studio == null) {
            if (!allowed(Manifest.permission.CAMERA)) requestPermissions(arrayOf(Manifest.permission.CAMERA), PERMISSIONS)
            return
        }
        val saved = loadSavedStreamSettings()
        val ready = runCatching { saved.publishUrl() }.isSuccess
        if (!ready) {
            openStreamSettings(startImmediately = true)
            return
        }
        try {
            checkNotNull(studio).startStream(saved)
        } catch (e: Exception) {
            toast(e.message ?: "Could not start stream.")
            openStreamSettings(startImmediately = true)
        }
    }

    private fun openStreamSettings(startImmediately: Boolean = false) {
        val platforms = listOf(
            LivePlatform.PC_RELAY,
            LivePlatform.YOUTUBE,
            LivePlatform.TWITCH,
            LivePlatform.CUSTOM_RTMP,
            LivePlatform.CUSTOM_SRT,
        )
        val native1080p60 = studio?.supportsNative1080p60() == true
        val qualities = buildList {
            add(LiveQuality.P1080)
            if (native1080p60) add(LiveQuality.P1080_60)
            add(LiveQuality.P720_60)
            add(LiveQuality.P720)
            add(LiveQuality.P480)
        }
        val saved = loadSavedStreamSettings()

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(18))
            setBackgroundColor(0xFF11141B.toInt())
        }

        val platform = styledSpinner(platforms.map { it.label }).apply {
            setSelection(platforms.indexOf(saved.platform).coerceAtLeast(0))
        }
        val quality = styledSpinner(qualities.map { it.label }).apply {
            setSelection(qualities.indexOf(saved.quality).coerceAtLeast(0))
        }
        val server = styledInput("Server URL", saved.server, InputType.TYPE_TEXT_VARIATION_URI)
        val scanQrButton = TextView(this).apply {
            text = "Scan QR"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(0xFF0A0D12.toInt())
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = pillDrawable(0xFF38BDF8.toInt(), 0)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener {
                val options = GmsBarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                    .enableAutoZoom()
                    .build()
                GmsBarcodeScanning.getClient(this@StudioActivity, options)
                    .startScan()
                    .addOnSuccessListener { barcode ->
                        val raw = barcode.rawValue?.trim().orEmpty()
                        if (raw.isNotEmpty()) {
                            server.setText(raw)
                            toast("QR scanned! Tap Save or Go Live.")
                        }
                    }
                    .addOnFailureListener {
                        toast("QR scanner unavailable — paste the short URL instead.")
                    }
            }
        }
        val serverRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(server, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(scanQrButton, LinearLayout.LayoutParams(-2, -2))
        }
        val key = styledInput("Stream key", saved.key, InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            typeface = Typeface.MONOSPACE
        }

        // 10-second auto-hide reveal toggle for stream key
        var keyVisible = false
        var remainingSeconds = 0
        lateinit var revealButton: TextView
        var countdownRunnable: Runnable? = null

        fun maskKey() {
            countdownRunnable?.let { mainHandler.removeCallbacks(it) }
            countdownRunnable = null
            keyVisible = false
            remainingSeconds = 0
            val pos = key.selectionEnd.coerceAtLeast(0)
            key.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            key.typeface = Typeface.MONOSPACE
            key.setSelection(pos.coerceAtMost(key.text.length))
            revealButton.text = "Show"
            revealButton.background = pillDrawable(0xFF232936.toInt(), 0x26FFFFFF)
            revealButton.setTextColor(Color.WHITE)
        }

        fun revealKeyFor10Seconds() {
            countdownRunnable?.let { mainHandler.removeCallbacks(it) }
            keyVisible = true
            remainingSeconds = 10
            val pos = key.selectionEnd.coerceAtLeast(0)
            key.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            key.typeface = Typeface.MONOSPACE
            key.setSelection(pos.coerceAtMost(key.text.length))
            revealButton.background = pillDrawable(0xFF38BDF8.toInt(), 0)
            revealButton.setTextColor(0xFF0A0D12.toInt())

            val tick = object : Runnable {
                override fun run() {
                    if (!keyVisible) return
                    if (remainingSeconds <= 0) {
                        maskKey()
                    } else {
                        revealButton.text = "Hide · ${remainingSeconds}s"
                        remainingSeconds--
                        mainHandler.postDelayed(this, 1000L)
                    }
                }
            }
            countdownRunnable = tick
            tick.run()
        }

        revealButton = TextView(this).apply {
            text = "Show"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = pillDrawable(0xFF232936.toInt(), 0x26FFFFFF)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener { if (keyVisible) maskKey() else revealKeyFor10Seconds() }
        }

        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(key, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(revealButton, LinearLayout.LayoutParams(-2, -2))
        }

        val keyLabel = fieldLabel("STREAM KEY (AUTO-HIDES IN 10S)")
        var firstBind = true
        platform.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = platforms[position]
                if (!firstBind) server.setText(selected.server)
                firstBind = false
                val hideKey = selected == LivePlatform.CUSTOM_SRT || selected == LivePlatform.PC_RELAY
                keyLabel.visibility = if (hideKey) View.GONE else View.VISIBLE
                keyRow.visibility = if (hideKey) View.GONE else View.VISIBLE
                scanQrButton.visibility = if (selected == LivePlatform.PC_RELAY) View.VISIBLE else View.GONE
                server.hint = if (selected == LivePlatform.PC_RELAY) {
                    "https://irl.yash0.in/p/abc12345"
                } else {
                    "Server URL"
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        val errorText = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFF87171.toInt())
            visibility = View.GONE
        }

        val cacheOptions = listOf(0) + (LiveSettings.MIN_CACHE_SECONDS..LiveSettings.MAX_CACHE_SECONDS).toList()
        var selectedCacheSeconds = saved.normalizedCacheSeconds
        fun cacheLabelText(seconds: Int): String = if (seconds <= 0) {
            "RECORDING CACHE · OFF (LOW LATENCY)"
        } else {
            "RECORDING CACHE · ${seconds}S (MAX QUALITY)"
        }
        val cacheLabel = fieldLabel(cacheLabelText(selectedCacheSeconds))
        val cacheHint = TextView(this).apply {
            text = "Buffers 5–20s on device at CBR High Profile with gentle ABR so cellular dips stay sharp."
            textSize = 11.5f
            setTextColor(0xFF9CA3AF.toInt())
        }
        val cacheSeek = SeekBar(this).apply {
            max = cacheOptions.lastIndex
            progress = cacheOptions.indexOf(selectedCacheSeconds).coerceAtLeast(0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    selectedCacheSeconds = cacheOptions[progress.coerceIn(0, cacheOptions.lastIndex)]
                    cacheLabel.text = cacheLabelText(selectedCacheSeconds)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }

        body.addView(fieldLabel("PLATFORM"))
        body.addView(platform, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        body.addView(fieldLabel("SERVER URL"))
        body.addView(serverRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        body.addView(keyLabel)
        body.addView(keyRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        body.addView(fieldLabel("VIDEO QUALITY"))
        body.addView(quality, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        body.addView(cacheLabel)
        body.addView(cacheSeek, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        body.addView(cacheHint, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        body.addView(errorText, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        var sheetDialog: Dialog? = null
        fun buildSettings(): LiveSettings {
            val selected = platforms[platform.selectedItemPosition]
            val omitKey = selected == LivePlatform.CUSTOM_SRT || selected == LivePlatform.PC_RELAY
            return LiveSettings(
                selected,
                server.text.toString().trim(),
                if (omitKey) "" else key.text.toString().trim(),
                qualities[quality.selectedItemPosition],
                selectedCacheSeconds,
                saved.preferVbr,
            )
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val saveBtn = TextView(this@StudioActivity).apply {
                text = "Save"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = pillDrawable(0xFF232936.toInt(), 0x26FFFFFF)
                setPadding(dp(16), dp(11), dp(16), dp(11))
                setOnClickListener {
                    val s = buildSettings()
                    saveStreamSettings(s)
                    toast("Stream settings saved")
                    sheetDialog?.dismiss()
                }
            }
            val goLiveBtn = TextView(this@StudioActivity).apply {
                text = if (live) "Saved" else "Save & Go Live"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = pillDrawable(0xEBE11D48.toInt(), 0x44FFFFFF)
                setPadding(dp(16), dp(11), dp(16), dp(11))
                setOnClickListener {
                    val s = buildSettings()
                    try {
                        s.publishUrl()
                        saveStreamSettings(s)
                        if (!live) checkNotNull(studio) { "Studio is still opening." }.startStream(s)
                        sheetDialog?.dismiss()
                    } catch (e: IllegalArgumentException) {
                        errorText.text = e.message
                        errorText.visibility = View.VISIBLE
                    } catch (_: Exception) {
                        errorText.text = "Could not start stream. Check camera permission."
                        errorText.visibility = View.VISIBLE
                    }
                }
            }
            if (!startImmediately) {
                addView(saveBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            }
            addView(goLiveBtn, LinearLayout.LayoutParams(0, -2, 1.3f))
        }
        body.addView(actionRow, LinearLayout.LayoutParams(-1, -2))

        sheetDialog = showDarkSheet("Stream Settings", body) {
            countdownRunnable?.let { mainHandler.removeCallbacks(it) }
            countdownRunnable = null
        }
    }

    // ─── Transitions & Stingers ──────────────────────────────────────────────────

    private fun transitions() {
        val options = Effect.entries.map { it.label } + stingers.map { it.name } + "Import stinger…"
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Scene Transition").setItems(options.toTypedArray()) { _, index ->
                when {
                    index < Effect.entries.size -> {
                        effect = Effect.entries[index]
                        selectedStinger = null
                        transitionButton.text = "✦ ${shortEffectLabel(effect)}"
                        saveStingers()
                    }
                    index < options.lastIndex -> {
                        val chosen = stingers[index - Effect.entries.size]
                        if (chosen.audioResId != 0) {
                            selectedStinger = chosen
                            transitionButton.text = "✦ ${chosen.name}"
                            saveStingers()
                        } else {
                            configureStinger(chosen, false)
                        }
                    }
                    else -> {
                        @Suppress("DEPRECATION")
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "video/*"
                            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/mp4", "video/webm"))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                        }, IMPORT)
                    }
                }
            }.show()
    }

    @Deprecated("Uses the platform document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != IMPORT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            toast("The document provider did not grant persistent access.")
            return
        }
        thread(name = "Inspect Studio stinger") {
            val details = runCatching {
                val reader = MediaMetadataRetriever()
                val duration = try {
                    reader.setDataSource(this, uri)
                    check(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes")
                    checkNotNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                } finally { reader.release() }
                val filename = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                    null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: "Stinger"
                val length = duration.coerceIn(1, 60_000)
                Stinger(filename.substringBeforeLast('.'), uri, StingerTiming(length, length / 2), Matte.Chroma)
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (details == null) {
                    releaseUnused(uri)
                    toast("Could not read the transition video.")
                } else configureStinger(details, true)
            }
        }
    }

    private fun configureStinger(stinger: Stinger, imported: Boolean) {
        val name = styledInput("Name", stinger.name)
        val duration = styledInput("Duration in ms", stinger.timing.durationMs.toString(), InputType.TYPE_CLASS_NUMBER)
        val cut = styledInput("Cut point in ms or %", stinger.timing.cutMs.toString())
        val matte = styledSpinner(Matte.entries.map { it.label }).apply { setSelection(stinger.matte.ordinal) }
        val select = { item: Stinger ->
            selectedStinger = item
            transitionButton.text = "✦ ${item.name}"
            saveStingers()
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            addView(fieldLabel("NAME"))
            addView(name, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            addView(fieldLabel("DURATION (MS)"))
            addView(duration, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            addView(fieldLabel("CUT POINT (MS OR %)"))
            addView(cut, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            addView(fieldLabel("BLEND MODE"))
            addView(matte, LinearLayout.LayoutParams(-1, -2))
        }
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Stinger Settings")
            .setView(body)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save & Select", null)
        if (!imported) builder.setNeutralButton("Select") { _, _ -> select(stinger) }
        val dialog = builder.create()
        if (imported) dialog.setOnDismissListener { releaseUnused(stinger.uri) }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val updated = Stinger(name.text.toString().trim().ifBlank { stinger.name }, stinger.uri,
                        StingerTiming.parse(duration.text.toString().toLong(), cut.text.toString()),
                        Matte.entries[matte.selectedItemPosition])
                    val index = stingers.indexOfFirst { it.uri == updated.uri }
                    if (index < 0) stingers.add(updated) else stingers[index] = updated
                    select(updated)
                    dialog.dismiss()
                } catch (_: IllegalArgumentException) {
                    cut.error = "Use a duration of 1–60000 ms and a cut point within the clip."
                }
            }
        }
        dialog.show()
    }

    private fun releaseUnused(uri: Uri) {
        if (stingers.none { it.uri == uri }) runCatching {
            contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun builtInStingers(): List<Stinger> = listOf(
        Stinger(
            name = "Commit Surge",
            uri = Uri.parse("android.resource://$packageName/${R.raw.stinger_commit_surge}"),
            timing = StingerTiming(1_850L, 875L),
            matte = Matte.SideBySide,
            audioResId = R.raw.stinger_commit_surge_sfx,
        ),
        Stinger(
            name = "Fluted Sweep",
            uri = Uri.parse("android.resource://$packageName/${R.raw.stinger_fluted_sweep}"),
            timing = StingerTiming(2_108L, 1_000L),
            matte = Matte.SideBySide,
            audioResId = R.raw.stinger_fluted_sweep_sfx,
        ),
        Stinger(
            name = "GitHub Tsunami",
            uri = Uri.parse("android.resource://$packageName/${R.raw.stinger_github_tsunami}"),
            timing = StingerTiming(2_308L, 1_100L),
            matte = Matte.SideBySide,
            audioResId = R.raw.stinger_github_tsunami_sfx,
        ),
    )

    private fun loadStingers() {
        stingers.clear()
        val builtIns = builtInStingers()
        stingers.addAll(builtIns)
        runCatching {
            val clips = JSONArray(preferences.getString("clips", "[]"))
            for (i in 0 until clips.length()) {
                val json = clips.getJSONObject(i)
                val uri = Uri.parse(json.getString("uri"))
                if (stingers.none { it.uri == uri }) {
                    stingers.add(Stinger(json.getString("name"), uri,
                        StingerTiming(json.getLong("duration"), json.getLong("cut")), Matte.valueOf(json.getString("matte"))))
                }
            }
            val savedSelected = preferences.getString("selected", null)
            selectedStinger = if (savedSelected != null) {
                stingers.firstOrNull { it.uri.toString() == savedSelected }
            } else {
                builtIns.first()
            }
            effect = Effect.valueOf(preferences.getString("effect", Effect.Move.name) ?: Effect.Move.name)
        }
    }

    private fun saveStingers() {
        val clips = JSONArray()
        stingers.forEach { clip ->
            clips.put(JSONObject().put("name", clip.name).put("uri", clip.uri.toString())
                .put("duration", clip.timing.durationMs).put("cut", clip.timing.cutMs).put("matte", clip.matte.name))
        }
        preferences.edit().putString("clips", clips.toString()).putString("effect", effect.name)
            .putString("selected", selectedStinger?.uri?.toString()).apply()
    }

    // ─── Styled Form Helpers ─────────────────────────────────────────────────────

    private fun fieldLabel(text: String) = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(0x99FFFFFF.toInt())
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.04f
        setPadding(dp(2), 0, 0, dp(4))
    }

    private fun styledInput(hint: String, value: String, variation: Int = 0) = EditText(this).apply {
        this.hint = hint
        setTextColor(Color.WHITE)
        setHintTextColor(0x66FFFFFF)
        textSize = 13.5f
        inputType = InputType.TYPE_CLASS_TEXT or variation
        setSingleLine()
        setText(value)
        isSaveEnabled = false
        background = pillDrawable(0xFF181D27.toInt(), 0x24FFFFFF, radiusDp = 10)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun styledSpinner(labels: List<String>) = Spinner(this).apply {
        background = pillDrawable(0xFF181D27.toInt(), 0x24FFFFFF, radiusDp = 10)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        adapter = object : ArrayAdapter<String>(this@StudioActivity, android.R.layout.simple_spinner_dropdown_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).also {
                    (it as? TextView)?.apply {
                        setTextColor(Color.WHITE)
                        textSize = 13.5f
                    }
                }
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    private companion object {
        const val PERMISSIONS = 8
        const val IMPORT = 9
    }
}
