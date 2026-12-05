package dev.openstream.studio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import dev.openstream.studio.audio.AudioMixerPanelView
import dev.openstream.studio.chat.ChatSetupPanelView
import dev.openstream.studio.irl.LivePlatform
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
    private lateinit var status: TextView
    private lateinit var streamButton: Button
    private lateinit var muteButton: Button
    private lateinit var transitionButton: Button
    private var studio: StudioService? = null
    private var bound = false
    private var clean = false
    private var live = false
    private var scene = Scene.Main
    private var effect = Effect.Cut
    private var selectedStinger: Stinger? = null
    private val stingers = mutableListOf<Stinger>()
    private val preferences by lazy { getSharedPreferences("studio_transitions", MODE_PRIVATE) }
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
            muteButton.text = if (service.controls().muted) "Unmute" else "Mute"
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
        preview = SurfaceView(this).apply {
            holder.addCallback(this@StudioActivity)
            setOnTouchListener { view, event -> touch(view, event) }
            contentDescription = "Live preview. Drag or pinch a source to reposition it."
        }
        root.addView(preview, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val width = min(r - l, (b - t) * STUDIO_WIDTH / STUDIO_HEIGHT)
            if (width > 0 && preview.layoutParams.width != width) {
                preview.post {
                    if (preview.layoutParams.width != width) {
                        preview.layoutParams = FrameLayout.LayoutParams(width, width * STUDIO_HEIGHT / STUDIO_WIDTH, Gravity.CENTER)
                    }
                }
            }
        }
        controls = FrameLayout(this)
        root.addView(controls, FrameLayout.LayoutParams(-1, -1))
        controls.addView(topBar(), FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        controls.addView(sceneBar(), FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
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
        if (!allowed(Manifest.permission.CAMERA)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), PERMISSIONS)
        } else bindStudio()
    }

    private fun bindStudio() {
        if (!bound) bound = bindService(Intent(this, StudioService::class.java), connection, BIND_AUTO_CREATE)
    }

    override fun onStop() {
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
        controls.visibility = if (clean) View.GONE else View.VISIBLE
        preview.contentDescription = if (clean) "Mirrored clean preview. Tap to restore controls." else "Live preview"
        studio?.mirror(clean)
        fullscreen()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = attachPreview()
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = attachPreview()
    override fun surfaceDestroyed(holder: SurfaceHolder) { studio?.preview(null, displayRotation()) }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        if (Build.VERSION.SDK_INT >= 30) runCatching { display?.rotation }.getOrNull() ?: android.view.Surface.ROTATION_90
        else windowManager.defaultDisplay.rotation

    private fun attachPreview() {
        studio?.preview(preview.holder.surface.takeIf { it.isValid }, displayRotation())
    }

    private fun topBar() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(4), dp(12), dp(4))
        setBackgroundColor(0xe6151925.toInt())
        status = TextView(this@StudioActivity).apply {
            text = "OpenStream Studio"
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        muteButton = button("Mute") {
            studio?.let {
                val muted = !it.controls().muted
                it.setMuted(muted)
                muteButton.text = if (muted) "Unmute" else "Mute"
            }
        }
        addView(muteButton)
        addView(button("Audio") { openAudioMixer() })
        addView(button("Chat") { openChatSetup() })
        addView(button("Clean view") { setClean(true) })
        streamButton = button("Go live") {
            if (live) studio?.stopStream() else destination()
        }
        addView(streamButton)
    }

    private fun sceneBar() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(3), dp(8), dp(3))
        setBackgroundColor(0xe6151925.toInt())
        val sceneButtons = mutableListOf<Button>()
        Scene.entries.forEach { target ->
            val control = button(target.label) {
                scene = target
                studio?.select(target, effect, selectedStinger)
                sceneButtons.forEachIndexed { i, b -> tint(b, Scene.entries[i] == target) }
            }
            tint(control, target == scene)
            sceneButtons.add(control)
            addView(control, LinearLayout.LayoutParams(0, -2, 1f))
        }
        transitionButton = button(selectedStinger?.name ?: effect.label, ::transitions).apply {
            maxWidth = dp(165)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            contentDescription = "Choose scene transition"
        }
        addView(transitionButton)
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(7), 0, dp(7), 0)
        setOnClickListener { action() }
    }

    private fun tint(button: Button, active: Boolean) {
        button.setTextColor(if (active) 0xff96d9ff.toInt() else Color.WHITE)
    }

    private fun showStatus(update: LiveStatus, warning: String) {
        live = update is LiveStatus.Live || update is LiveStatus.Connecting || update is LiveStatus.Reconnecting
        streamButton.text = if (live) "Stop" else "Go live"
        val label = when (update) {
            LiveStatus.Idle -> "OpenStream Studio"
            LiveStatus.Connecting -> "Connecting"
            is LiveStatus.Live -> "Live"
            is LiveStatus.Reconnecting -> "Reconnecting in ${update.retryInSeconds}s"
            is LiveStatus.Error -> update.message
        }
        status.text = listOf(label, warning).filter { it.isNotBlank() }.joinToString(" · ")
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
                muteButton.text = if (service.controls().muted) "Unmute" else "Mute"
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
        val dialog = AlertDialog.Builder(this).setTitle("Stream destination").setView(form(platform, server, key))
            .setNegativeButton("Cancel", null).setPositiveButton("Start", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selected = platforms[platform.selectedItemPosition]
                val settings = LiveSettings(selected, server.text.toString(),
                    if (selected == LivePlatform.CUSTOM_SRT) "" else key.text.toString())
                try {
                    checkNotNull(studio) { "Studio is still opening." }.startStream(settings)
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
        AlertDialog.Builder(this).setTitle("Scene transition").setItems(options.toTypedArray()) { _, index ->
            when {
                index < Effect.entries.size -> {
                    effect = Effect.entries[index]
                    selectedStinger = null
                    transitionButton.text = effect.label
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
            transitionButton.text = item.name
            saveStingers()
        }
        val builder = AlertDialog.Builder(this).setTitle("Stinger settings")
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
            effect = Effect.valueOf(preferences.getString("effect", Effect.Cut.name) ?: Effect.Cut.name)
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
