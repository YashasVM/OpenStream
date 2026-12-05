package dev.openstream.studio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import dev.openstream.studio.audio.AudioMixerPanelView
import dev.openstream.studio.chat.ChatSetupPanelView
import dev.openstream.studio.irl.LivePlatform
import dev.openstream.studio.irl.LiveQuality
import dev.openstream.studio.irl.LiveSettings
import dev.openstream.studio.irl.LiveStatus
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

class StudioActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var preview: SurfaceView
    private lateinit var controls: FrameLayout
    private lateinit var statusPill: LinearLayout
    private lateinit var statusDot: View
    private lateinit var status: TextView
    private lateinit var streamButton: TextView
    private lateinit var muteButton: TextView
    private lateinit var transitionButton: TextView
    private val scenePills = mutableListOf<TextView>()
    private var studio: StudioService? = null
    private var bound = false
    private var clean = false
    private var live = false
    private var scene = Scene.Main
    private var effect = Effect.Move
    private var selectedStinger: Stinger? = null
    private val stingers = mutableListOf<Stinger>()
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
            attachPreview()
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
            contentDescription = "Live preview. Drag or pinch a source to reposition it."
        }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        controls = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        root.addView(controls, FrameLayout.LayoutParams(-1, -1))
        controls.addView(topOverlay(), FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply {
            setMargins(dp(14), dp(12), dp(14), 0)
        })
        controls.addView(bottomLogo(), FrameLayout.LayoutParams(dp(34), dp(34), Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(14), 0, 0, dp(13))
        })
        controls.addView(bottomDock(), FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(dp(14), 0, dp(14), dp(12))
        })
        setContentView(root)
        root.post { fullscreen() }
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
        AlertDialog.Builder(this)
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
        preview.contentDescription = if (clean) "Mirrored clean preview. Tap to restore controls." else "Live preview"
        studio?.mirror(clean)
        fullscreen()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = attachPreview()
    override fun surfaceDestroyed(holder: SurfaceHolder) { studio?.preview(null, displayRotation()) }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        preview.display?.rotation ?: windowManager.defaultDisplay.rotation

    private fun attachPreview() {
        studio?.preview(preview.holder.surface.takeIf { it.isValid }, displayRotation())
    }

    private fun topOverlay() = FrameLayout(this).apply {
        statusPill = LinearLayout(this@StudioActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(7), dp(13), dp(7))
            background = pillDrawable(0x9910141E.toInt(), 0x2EFFFFFF)
            visibility = View.GONE
            statusDot = View(this@StudioActivity).apply {
                background = circleDrawable(0xFFEF4444.toInt())
            }
            addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(7)
            })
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
        addView(statusPill, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))

        val rightBubbles = LinearLayout(this@StudioActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            muteButton = bubble("Mic") {
                studio?.let {
                    val muted = !it.controls().muted
                    it.setMuted(muted)
                    updateMuteBubble(muted)
                }
            }
            addView(muteButton, bubbleMargins())
            addView(bubble("Mix") { openAudioMixer() }, bubbleMargins())
            addView(bubble("Chat") { openChatSetup() }, bubbleMargins())
            addView(bubble("Clean") { setClean(true) }, bubbleMargins())
            streamButton = bubble("Go Live", fill = 0xE6E11D48.toInt(), stroke = 0x44FFFFFF, bold = true) {
                if (live) studio?.stopStream() else destination()
            }
            addView(streamButton)
        }
        addView(rightBubbles, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
    }

    private fun bottomLogo() = ImageView(this).apply {
        setImageResource(R.drawable.ic_openstream_mark)
        setPadding(dp(6), dp(6), dp(6), dp(6))
        background = pillDrawable(0x8810141E.toInt(), 0x24FFFFFF)
        alpha = 0.88f
        contentDescription = "OpenStream Studio"
    }

    private fun bottomDock() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        val sceneCapsule = LinearLayout(this@StudioActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = pillDrawable(0x9410141E.toInt(), 0x28FFFFFF)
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
                    }
                }
                scenePills.add(pill)
                addView(pill, LinearLayout.LayoutParams(-2, -2).apply {
                    if (target != Scene.entries.last()) marginEnd = dp(2)
                })
            }
            updateScenePills()
        }
        addView(sceneCapsule, LinearLayout.LayoutParams(-2, -2).apply {
            marginEnd = dp(8)
        })

        transitionButton = bubble("✦ ${selectedStinger?.name ?: shortEffectLabel(effect)}") { transitions() }.apply {
            maxWidth = dp(148)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            contentDescription = "Choose scene transition"
        }
        addView(transitionButton)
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
            pill.background = if (active) pillDrawable(0xF2F8FAFC.toInt(), 0x00000000) else null
            pill.setTextColor(if (active) 0xFF0B0F17.toInt() else 0xD8FFFFFF.toInt())
            pill.typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun updateMuteBubble(muted: Boolean) {
        muteButton.text = if (muted) "Muted" else "Mic"
        muteButton.background = if (muted) pillDrawable(0xD9DC2626.toInt(), 0x44FFFFFF)
        else pillDrawable(0x9410141E.toInt(), 0x28FFFFFF)
        muteButton.setTextColor(Color.WHITE)
    }

    private fun bubble(
        label: String,
        fill: Int = 0x9410141E.toInt(),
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

    private fun bubbleMargins() = LinearLayout.LayoutParams(-2, -2).apply {
        marginEnd = dp(7)
    }

    private fun pillDrawable(fill: Int, stroke: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(999).toFloat()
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
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(80).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
    }

    private fun showStatus(update: LiveStatus, warning: String) {
        live = update is LiveStatus.Live || update is LiveStatus.Connecting || update is LiveStatus.Reconnecting
        streamButton.text = if (live) "Stop" else "Go Live"
        streamButton.background = if (live) pillDrawable(0xE6EF4444.toInt(), 0x55FFFFFF)
        else pillDrawable(0xE6E11D48.toInt(), 0x44FFFFFF)
        val label = when (update) {
            LiveStatus.Idle -> ""
            LiveStatus.Connecting -> "Connecting…"
            is LiveStatus.Live -> "LIVE"
            is LiveStatus.Reconnecting -> "Reconnecting ${update.retryInSeconds}s"
            is LiveStatus.Error -> update.message
        }
        val combined = listOf(label, warning).filter { it.isNotBlank() }.joinToString(" · ")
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
    }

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
                val hit = service.sources().lastOrNull { it.rect.contains(x, y) }
                gesture = hit?.let { Gesture(it, x, y) }
            }
            MotionEvent.ACTION_POINTER_DOWN -> gesture?.let {
                if (event.pointerCount == 2) {
                    it.rect = service.sources().find { source -> source.id == it.source.id }?.rect ?: it.rect
                    it.span = span(event).coerceAtLeast(1f)
                    it.scaled = true
                }
            }
            MotionEvent.ACTION_MOVE -> gesture?.let {
                if (event.pointerCount >= 2 && it.span > 0f) {
                    val base = it.rect
                    val scale = (span(event) / it.span).coerceIn(.12f / min(base.w, base.h), 1f / maxOf(base.w, base.h))
                    val w = base.w * scale
                    val h = base.h * scale
                    service.edit(it.source.id, base.place(base.x + (base.w - w) / 2,
                        base.y + (base.h - h) / 2, w, h))
                } else if (!it.scaled && (it.dragged || abs(x - it.x) > .008f || abs(y - it.y) > .008f)) {
                    it.dragged = true
                    val base = it.source.rect
                    service.edit(it.source.id, base.place(base.x + x - it.x, base.y + y - it.y))
                }
            }
            MotionEvent.ACTION_UP -> {
                val current = gesture
                if (current != null && !current.dragged && !current.scaled && scene == Scene.Pip &&
                    current.source.id in setOf(SourceId.Front, SourceId.Back)) service.swapPip()
                gesture = null
                view.performClick()
            }
            MotionEvent.ACTION_CANCEL -> gesture = null
        }
        return true
    }

    private fun span(event: MotionEvent) =
        hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))

    private fun openAudioMixer() {
        val service = studio ?: return
        val panel = AudioMixerPanelView(this, service.audioProcessor)
        val container = ScrollView(this).apply { addView(panel) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Audio mixer")
            .setView(container)
            .setPositiveButton("Done", null)
            .setOnDismissListener {
                updateMuteBubble(service.controls().muted)
            }
            .show()
    }

    private fun openChatSetup() {
        val service = studio ?: return
        val panel = ChatSetupPanelView(this, service.liveChat)
        val container = ScrollView(this).apply { addView(panel) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Live chat burn-in")
            .setView(container)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun destination() {
        if (studio == null) {
            if (!allowed(Manifest.permission.CAMERA)) requestPermissions(arrayOf(Manifest.permission.CAMERA), PERMISSIONS)
            return
        }
        val platforms = listOf(LivePlatform.YOUTUBE, LivePlatform.TWITCH, LivePlatform.CUSTOM_RTMP, LivePlatform.CUSTOM_SRT)
        val platform = spinner(platforms.map { it.label })
        val qualities = listOf(LiveQuality.P1080, LiveQuality.P720_60, LiveQuality.P720, LiveQuality.P480)
        val savedQuality = streamPreferences.getString("quality", LiveSettings().quality.name)
        val quality = spinner(qualities.map { it.label }).apply {
            setSelection(qualities.indexOfFirst { it.name == savedQuality }.coerceAtLeast(0))
        }
        val server = input("Server URL", platforms.first().server, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val key = input("Stream key", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        platform.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = platforms[position]
                server.setText(selected.server)
                key.visibility = if (selected == LivePlatform.CUSTOM_SRT) View.GONE else View.VISIBLE
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        val fields = ScrollView(this).apply { addView(form(platform, server, key, labeled("Quality", quality))) }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Stream destination").setView(fields)
            .setNegativeButton("Cancel", null).setPositiveButton("Go Live", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selected = platforms[platform.selectedItemPosition]
                val settings = LiveSettings(selected, server.text.toString(),
                    if (selected == LivePlatform.CUSTOM_SRT) "" else key.text.toString(),
                    qualities[quality.selectedItemPosition])
                try {
                    checkNotNull(studio) { "Studio is still opening." }.startStream(settings)
                    streamPreferences.edit().putString("quality", settings.quality.name).apply()
                    dialog.dismiss()
                } catch (error: IllegalArgumentException) {
                    server.error = error.message
                } catch (_: Exception) {
                    toast("Could not start streaming. Check camera permissions and try again.")
                }
            }
        }
        dialog.show()
    }

    private fun transitions() {
        val options = Effect.entries.map { it.label } + stingers.map { it.name } + "Import stinger"
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Scene transition").setItems(options.toTypedArray()) { _, index ->
            when {
                index < Effect.entries.size -> {
                    effect = Effect.entries[index]
                    selectedStinger = null
                    transitionButton.text = "✦ ${shortEffectLabel(effect)}"
                    saveStingers()
                }
                index < options.lastIndex -> configureStinger(stingers[index - Effect.entries.size], false)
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
        val name = input("Name", stinger.name)
        val duration = input("Duration in ms", stinger.timing.durationMs.toString(), InputType.TYPE_CLASS_NUMBER)
        val cut = input("Cut point in ms or %", stinger.timing.cutMs.toString())
        val matte = spinner(Matte.entries.map { it.label }).apply { setSelection(stinger.matte.ordinal) }
        val select = { item: Stinger ->
            selectedStinger = item
            transitionButton.text = "✦ ${item.name}"
            saveStingers()
        }
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Stinger settings")
            .setView(form(labeled("Name", name), labeled("Duration (ms)", duration),
                labeled("Cut point (ms or %)", cut), labeled("Blend mode", matte)))
            .setNegativeButton("Cancel", null).setPositiveButton("Save and select", null)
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

    private fun loadStingers() {
        runCatching {
            val clips = JSONArray(preferences.getString("clips", "[]"))
            for (i in 0 until clips.length()) {
                val json = clips.getJSONObject(i)
                stingers.add(Stinger(json.getString("name"), Uri.parse(json.getString("uri")),
                    StingerTiming(json.getLong("duration"), json.getLong("cut")), Matte.valueOf(json.getString("matte"))))
            }
            selectedStinger = stingers.firstOrNull { it.uri.toString() == preferences.getString("selected", null) }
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

    private fun input(hint: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
        this.hint = hint
        inputType = type
        setText(value)
        isSaveEnabled = false
    }

    private fun spinner(labels: List<String>) = Spinner(this).apply {
        adapter = ArrayAdapter(this@StudioActivity, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    private fun form(vararg fields: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(6), dp(24), 0)
        fields.forEach { addView(it, LinearLayout.LayoutParams(-1, -2)) }
    }

    private fun labeled(label: String, field: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(this@StudioActivity).apply { text = label })
        addView(field)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    private companion object {
        const val PERMISSIONS = 8
        const val IMPORT = 9
    }
}
