package dev.openstream.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.openstream.app.deck.DeckStyle
import dev.openstream.app.deck.dress
import dev.openstream.app.deck.Haptics
import dev.openstream.app.deck.KeyView
import dev.openstream.app.deck.SwitchRow
import dev.openstream.app.deck.dp
import dev.openstream.app.deck.springPress
import dev.openstream.app.discovery.UsbNetworkSupport
import dev.openstream.app.network.LocalNetworks
import dev.openstream.app.network.HighQualityCapabilities
import dev.openstream.app.stream.ConnectionTarget
import dev.openstream.app.stream.StreamConfig
import dev.openstream.app.stream.VideoQuality
import dev.openstream.app.count.UserCount
import dev.openstream.app.update.UpdateCheck

/** Video quality, streaming behaviour and connection. Changes are saved as they are made. */
class SettingsActivity : Activity() {

    private class Quality(val value: VideoQuality, val title: String, val detail: String, val shape: String) {
        val usb = StreamConfig.forQuality(value).requiresUsb
        /** Set once this phone's camera and encoder were checked. */
        var problem: String? = null
        lateinit var key: KeyView
        lateinit var note: TextView
    }

    private val qualities = listOf(
        Quality(VideoQuality.High, "High", "1080p60, 25 Mbps", "1080p60"),
        Quality(VideoQuality.Balanced, "Balanced", "1080p30, 12 Mbps", "1080p30"),
        Quality(VideoQuality.DataSaver, "Data saver", "720p30, 5 Mbps", "720p30"),
        Quality(VideoQuality.LowBandwidth, "Low bandwidth", "720p30, 2.5 Mbps", "720p30"),
        Quality(VideoQuality.UltraLow, "Weak signal", "480p24, 1 Mbps", "480p24"),
        Quality(VideoQuality.Usb4k, "4K", "2160p30, over USB", "2160p30"),
        Quality(VideoQuality.UsbHdr, "HDR", "1080p30, over USB", "1080p30"),
        Quality(VideoQuality.Usb4kHdr, "4K HDR", "2160p30, over USB", "2160p30"),
    )

    private lateinit var haptics: Haptics
    private lateinit var content: LinearLayout
    private lateinit var qualityGrid: View
    private lateinit var streamingCard: View
    private lateinit var safetySwitch: SwitchRow
    private lateinit var delayValue: TextView
    private lateinit var portValue: TextView
    private lateinit var computerValue: TextView
    private lateinit var phoneValue: TextView
    private lateinit var updateValue: TextView
    private val prefs: SharedPreferences by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private var usbReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        haptics = Haptics(this)
        content = findViewById(R.id.settingsContent)
        val scroll = findViewById<ScrollView>(R.id.settingsScroll)
        fitSystemBars()
        findViewById<TextView>(R.id.settingsTitle).typeface = DeckStyle.face(this, 600)
        findViewById<TextView>(R.id.btnBackSettings).apply {
            typeface = DeckStyle.face(this@SettingsActivity, 600)
            setOnClickListener { haptics.play(Haptics.Effect.Press); finish() }
        }

        section("Video quality")
        qualityGrid = buildQualities()
        content.addView(qualityGrid)

        section("While streaming")
        streamingCard = card {
            toggle("Adjust bitrate to signal", KEY_ADAPTIVE_BITRATE, true)
            safetySwitch = toggle("Protect from overheating", KEY_SAFETY, true) {
                prefs.edit().putBoolean(KEY_SAFETY, safetySwitch.isChecked).apply()
            }
            safetySwitch.isChecked = prefs.getBoolean(KEY_SAFETY, true)
            toggle("Hide controls after 6 seconds", KEY_AUTO_HIDE_HUD, true)
            toggle("Keep screen on by default", KEY_STAY_ON_DEFAULT, false)
            toggle("Keep streaming when the app is hidden", KEY_STREAM_WHEN_HIDDEN, true)
            toggle("Show tally lights from OBS", KEY_TALLY, true)
            toggle("Vibrate on touch", KEY_HAPTICS, true)
        }

        section("Connection and phone")
        card {
            delayValue = row("Delay") { editDelay() }
            portValue = row("Port") { editPort() }
            computerValue = row("Computer address") { editComputer() }
            phoneValue = row("Phone check") { showPhoneCheck() }
            row("Walkthrough") {
                prefs.edit().putBoolean(KEY_REPLAY_TOUR_PENDING, true).apply()
                finish()
            }
        }

        if (!UpdateCheck.fromStore(this)) {
            section("Updates")
            card {
                toggle("Check for new versions", KEY_UPDATE_CHECK, true) { on ->
                    prefs.edit().putBoolean(KEY_UPDATE_CHECK, on).apply()
                    renderValues()
                }
                updateValue = row("New version") {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateCheck.RELEASE_PAGE))) }
                }
            }
        }

        section("User count")
        card {
            toggle("Count me as a user", KEY_COUNT_ME, false)
            row("What is sent") { UserCount.openPage(this@SettingsActivity) }
        }

        checkCapabilities()
        if (intent.getBooleanExtra(EXTRA_CONTINUE_TOUR, false)) {
            qualityGrid.postDelayed({ startSettingsTour(scroll) }, 340L)
        }
    }

    override fun onResume() {
        super.onResume()
        // Coming back from Android's tethering screen unlocks the USB modes.
        usbReady = UsbNetworkSupport.collectIpv4Endpoints().any { it.isUsb }
        renderQualities()
        renderValues()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.deck_stay, R.anim.deck_fall)
    }

    private fun fitSystemBars() {
        val root = findViewById<View>(R.id.settingsRoot)
        val list = content
        root.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                root.setPadding(bars.left, bars.top, bars.right, 0)
                list.setPadding(list.paddingLeft, 0, list.paddingRight, bars.bottom + root.dp(18))
            } else {
                @Suppress("DEPRECATION")
                root.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, 0)
                @Suppress("DEPRECATION")
                list.setPadding(list.paddingLeft, 0, list.paddingRight, insets.systemWindowInsetBottom + root.dp(18))
            }
            insets
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.setDecorFitsSystemWindows(false)
    }

    // ── Building blocks ──

    private fun text(value: String, size: Float, weight: Int, colour: Int) = TextView(this).apply {
        text = value
        textSize = size
        typeface = DeckStyle.face(context, weight)
        setTextColor(getColor(colour))
    }

    private fun section(title: String) = content.addView(
        text(title, 14f, 600, R.color.deck_ink_soft).apply { isAccessibilityHeading = true; setPadding(dp(4), dp(14), dp(4), dp(8)) },
    )

    private fun card(build: LinearLayout.() -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_deck_card)
        setPadding(dp(16), 0, dp(12), 0)
        content.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        build()
    }

    private fun LinearLayout.toggle(name: String, key: String, default: Boolean, save: ((Boolean) -> Unit)? = null) =
        SwitchRow(context, name).also { row ->
            row.haptics = haptics
            row.isChecked = prefs.getBoolean(key, default)
            row.onChange = save ?: { on ->
                prefs.edit().putBoolean(key, on).apply()
                // Lets the switch that turns vibration back on answer for itself.
                if (key == KEY_HAPTICS && on) haptics.play(Haptics.Effect.On)
            }
            addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

    private fun LinearLayout.row(name: String, open: () -> Unit): TextView {
        val value = text("", 15f, 500, R.color.deck_ink_soft).apply { gravity = Gravity.END }
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            addView(text(name, 16f, 600, R.color.deck_ink), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(value, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12); marginEnd = dp(6) })
            addView(ImageView(context).apply {
                setImageResource(R.drawable.deck_chevron_right)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(16), dp(16)))
            setOnClickListener { haptics.play(Haptics.Effect.Press); open() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return value
    }

    // ── Video quality ──

    private fun buildQualities(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        qualities.chunked(2).forEachIndexed { r, pair ->
            addView(LinearLayout(context).apply {
                pair.forEachIndexed { c, quality ->
                    quality.note = text(quality.detail, 13f, 500, R.color.deck_ink_soft)
                    quality.key = KeyView(context, text = quality.title, vertical = true).apply {
                        haptics = this@SettingsActivity.haptics
                        pressEffect = null
                        toggle = true
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        minimumHeight = dp(56)
                        setPadding(dp(14), dp(8), dp(8), dp(8))
                        addView(quality.note, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(3) })
                        setOnClickListener { choose(quality) }
                    }
                    addView(quality.key, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { if (c > 0) marginStart = dp(8) })
                }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { if (r > 0) topMargin = dp(8) })
        }
    }

    private fun current() = VideoQuality.fromPreference(prefs.getString(KEY_VIDEO_QUALITY, null))

    private fun renderQualities() {
        val now = current()
        qualities.forEach { quality ->
            val chosen = quality.value == now
            quality.key.on = chosen
            quality.key.available = chosen || quality.problem == null && (!quality.usb || usbReady)
            quality.note.text = when {
                quality.problem != null -> "Not on this phone"
                quality.usb && !usbReady -> "${quality.shape}, needs USB"
                else -> quality.detail
            }
            quality.note.setTextColor(getColor(if (chosen) R.color.deck_on_dark_soft else R.color.deck_ink_soft))
        }
    }

    private fun choose(quality: Quality) {
        val problem = quality.problem
        when {
            quality.value == current() -> haptics.play(Haptics.Effect.Press)
            problem != null -> {
                haptics.play(Haptics.Effect.Edge)
                dialog(quality.title, problem)
            }
            quality.usb && !usbReady -> {
                haptics.play(Haptics.Effect.Edge)
                showUsbHelp(this)
            }
            intent.getBooleanExtra(EXTRA_LIVE, false) -> AlertDialog.Builder(this)
                .setTitle("Change quality while live?")
                .setMessage("The stream stops when you leave Settings. Connect again to continue in ${quality.title}.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Change") { _, _ -> save(quality) }
                .show().dress()
            else -> save(quality)
        }
    }

    private fun save(quality: Quality) {
        haptics.play(Haptics.Effect.On)
        prefs.edit().putString(KEY_VIDEO_QUALITY, quality.value.name).apply()
        renderQualities()
    }

    private fun checkCapabilities() {
        val cameraId = intent.getStringExtra("cameraId") ?: return
        val app = applicationContext
        Thread({
            val found = mapOf(
                VideoQuality.Usb4k to HighQualityCapabilities.camera4kSdr(app, cameraId, 30, 35_000_000),
                VideoQuality.UsbHdr to HighQualityCapabilities.hdr(app, cameraId),
                VideoQuality.Usb4kHdr to HighQualityCapabilities.hdr(app, cameraId, 3840, 2160, 30, 40_000_000),
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                qualities.forEach { quality ->
                    quality.problem = found[quality.value]?.takeIf { !it.available }?.reason
                }
                renderQualities()
            }
        }, "OpenStreamModeCapabilities").start()
    }

    // ── Connection and phone ──

    private fun renderValues() {
        val custom = prefs.getBoolean(KEY_LATENCY_CUSTOM, delay() != ConnectionTarget.DEFAULT_LATENCY_MS)
        delayValue.text = if (custom) "${delay()} ms" else "${StreamConfig.forQuality(current()).latencyMs} ms"
        portValue.text = port().toString()
        if (::updateValue.isInitialized) updateValue.text = UpdateCheck.available(this) ?: "None"
        computerValue.text = prefs.getString(KEY_COMPUTER_ADDRESS, null) ?: "Automatic"
        phoneValue.text = phoneSummary()
    }

    private fun delay() = prefs.getInt(KEY_LATENCY, ConnectionTarget.DEFAULT_LATENCY_MS)
    private fun port() = prefs.getInt(KEY_LISTENING_PORT, ConnectionTarget.DEFAULT_PORT)

    private fun editDelay() = editNumber(
        "Delay", "More delay survives a weaker connection. Leave empty for the default.",
        if (prefs.getBoolean(KEY_LATENCY_CUSTOM, delay() != ConnectionTarget.DEFAULT_LATENCY_MS)) delay().toString() else "",
        ConnectionTarget.DEFAULT_LATENCY_MS, StreamConfig.MIN_LATENCY_MS..StreamConfig.MAX_LATENCY_MS,
        hint = StreamConfig.forQuality(current()).latencyMs,
    ) { value, custom ->
        prefs.edit().putInt(KEY_LATENCY, value).putBoolean(KEY_LATENCY_CUSTOM, custom).apply()
    }

    private fun editPort() = editNumber(
        "Port", "OBS finds this by itself. Change it only if another app uses the same port.",
        port().toString(), ConnectionTarget.DEFAULT_PORT, 1024..65535,
    ) { value, _ -> prefs.edit().putInt(KEY_LISTENING_PORT, value).apply() }

    private fun editNumber(
        title: String, help: String, now: String, default: Int, range: IntRange, hint: Int = default, save: (Int, Boolean) -> Unit,
    ) = editField(title, help, now, hint.toString(), InputType.TYPE_CLASS_NUMBER, "Choose a number from ${range.first} to ${range.last}") { raw ->
        SettingsValidator.parseNumber(raw, default, range)?.also { save(it, raw.isNotEmpty()) } != null
    }

    private fun editComputer() = editField(
        "Computer address",
        "OpenStream finds OBS by itself. If a hotspot blocks that, type the computer’s IPv4 address here. Leave empty for automatic.",
        prefs.getString(KEY_COMPUTER_ADDRESS, null).orEmpty(), "192.168.137.1", InputType.TYPE_CLASS_PHONE,
        "Type an address like 192.168.137.1",
    ) { raw ->
        val valid = raw.isEmpty() || SettingsValidator.isComputerAddress(raw)
        if (valid) prefs.edit().putString(KEY_COMPUTER_ADDRESS, raw.ifEmpty { null }).apply()
        valid
    }

    /** [save] returns false for a value it cannot use, which keeps the dialog open. */
    private fun editField(
        title: String, help: String, now: String, hint: String, type: Int, problem: String, save: (String) -> Boolean,
    ) {
        val input = EditText(this).apply {
            inputType = type
            this.hint = hint
            setText(now)
            setSelection(text.length)
            contentDescription = title
            typeface = DeckStyle.face(context, 500)
            setTextColor(getColor(R.color.deck_ink))
            setHintTextColor(getColor(R.color.deck_ink_disabled))
            backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.deck_ink))
        }
        val box = FrameLayout(this).apply {
            addView(input)
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val dialog = AlertDialog.Builder(this).setTitle(title).setMessage(help).setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Save", null)
            .create()
        dialog.setOnShowListener {
            // Replaced after showing, so a wrong value keeps the dialog open.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text.toString().trim()
                if (!save(raw)) {
                    haptics.play(Haptics.Effect.Edge)
                    input.error = problem
                } else {
                    haptics.play(Haptics.Effect.On)
                    renderValues()
                    dialog.dismiss()
                }
            }
        }
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        dialog.dress()
    }

    private fun heat(): String = when (getSystemService(PowerManager::class.java)?.currentThermalStatus) {
        PowerManager.THERMAL_STATUS_LIGHT -> "Warm"
        PowerManager.THERMAL_STATUS_MODERATE, PowerManager.THERMAL_STATUS_SEVERE -> "Hot"
        PowerManager.THERMAL_STATUS_CRITICAL, PowerManager.THERMAL_STATUS_EMERGENCY, PowerManager.THERMAL_STATUS_SHUTDOWN -> "Too hot"
        else -> "Cool"
    }

    private fun battery(): Intent? = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun Intent.percent(): Int? {
        val scale = getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val level = getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        return if (scale > 0 && level in 0..scale) 100 * level / scale else null
    }

    private fun phoneSummary() = listOfNotNull(heat(), battery()?.percent()?.let { "$it% battery" }).joinToString(", ")

    private fun showPhoneCheck() {
        val battery = battery()
        val temperature = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }
        val endpoints = UsbNetworkSupport.collectIpv4Endpoints()
        val endpoint = endpoints.firstOrNull { it.isUsb } ?: endpoints.firstOrNull()
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).let { "${it.versionName} (${it.longVersionCode})" } }.getOrNull()
        dialog("Phone check", listOfNotNull(
            "Temperature: ${heat()}" + temperature?.let { ", battery at ${it / 10}°C" }.orEmpty(),
            battery?.percent()?.let { "Battery: $it%" + if (battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) ", plugged in" else "" },
            endpoint?.let { "Address: ${it.hostAddress}:${port()}, ${if (it.isUsb) "USB" else if (LocalNetworks.isHotspot(it, LocalNetworks(this).links())) "hotspot" else "Wi-Fi"}" } ?: "Address: not on a network",
            version?.let { "OpenStream $it" },
        ).joinToString("\n\n"))
    }

    private fun dialog(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton(android.R.string.ok, null).show().dress()
    }

    // ── Walkthrough ──

    private fun startSettingsTour(scroll: ScrollView) {
        if (isFinishing || isDestroyed) return
        val finishTour = {
            prefs.edit().putBoolean(OnboardingActivity.KEY_ONBOARDING_COMPLETED, true).apply()
        }
        SpotlightTourOverlay(this).start(
            activity = this,
            steps = listOf(
                SpotlightTourOverlay.Step(
                    targetView = { qualityGrid },
                    title = "Video quality",
                    description = "Balanced suits most Wi-Fi. Pick a lighter one if the picture stutters. 4K and HDR need a USB cable.",
                    nextLabel = "Next",
                    paddingDp = 6f,
                    cornerRadiusDp = 18f,
                    onBeforeShow = { scroll.smoothScrollTo(0, 0) },
                ),
                SpotlightTourOverlay.Step(
                    targetView = { streamingCard },
                    title = "While streaming",
                    description = "Choose how the phone behaves once you are live. You can see this walkthrough again from the end of this page.",
                    nextLabel = "Done",
                    paddingDp = 6f,
                    cornerRadiusDp = 18f,
                    onBeforeShow = { scroll.smoothScrollTo(0, streamingCard.top - scroll.dp(60)) },
                ),
            ),
            globalOffset = 4,
            globalTotal = 6,
            onComplete = finishTour,
            onSkip = finishTour,
        )
    }

    companion object {
        const val PREFS_NAME = "shin_settings"
        const val KEY_LATENCY = "latency_ms"
        const val KEY_COMPUTER_ADDRESS = "computer_address"
        const val KEY_LISTENING_PORT = "listening_port"
        const val KEY_VIDEO_QUALITY = "video_quality"
        const val KEY_ADAPTIVE_BITRATE = "adaptive_bitrate"
        const val KEY_AUDIO_INPUT = "audio_input"
        const val KEY_HIGH_PASS = "audio_high_pass"
        const val KEY_LIMITER = "audio_limiter"
        const val KEY_SAFETY = "thermal_safety"
        const val KEY_MICROPHONE_ENABLED = "microphone_enabled"
        const val KEY_LATENCY_CUSTOM = "latency_custom"
        const val KEY_MIC_ONLY_MODE = "mic_only_mode"
        const val KEY_SAFE_ZONE = "preview_safe_zone"
        const val KEY_CROSSHAIR = "preview_crosshair"
        const val KEY_FRAMING_GRID = "framing_grid"
        const val KEY_TALLY = "tally"
        const val KEY_UPDATE_CHECK = "check_for_updates"
        const val KEY_COUNT_ME = "count_me"
        const val KEY_STREAM_WHEN_HIDDEN = "stream_when_hidden"
        const val KEY_AUTO_HIDE_HUD = "auto_hide_hud"
        const val KEY_STAY_ON_DEFAULT = "stay_on_default"
        const val KEY_HAPTICS = "touch_vibration"
        const val KEY_REPLAY_TOUR_PENDING = "replay_tour_pending"
        const val EXTRA_CONTINUE_TOUR = "continue_tour"
        const val EXTRA_LIVE = "live"

        /** Guides are toggled over the picture, in the camera's tools. */
        internal fun saveGuides(prefs: SharedPreferences, grid: Boolean, zone: SafeZone, center: Boolean) = prefs.edit()
            .putBoolean(KEY_FRAMING_GRID, grid)
            .putString(KEY_SAFE_ZONE, zone.name)
            .putBoolean(KEY_CROSSHAIR, center)
            .apply()
    }
}

/** Explains the cable route and opens Android's tethering screen. */
internal fun showUsbHelp(activity: Activity) {
    AlertDialog.Builder(activity)
        .setTitle(R.string.usb_tethering_title)
        .setMessage(R.string.usb_tethering_message)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.usb_tethering_open_settings) { _, _ ->
            try {
                activity.startActivity(Intent("android.settings.TETHER_SETTINGS"))
            } catch (_: ActivityNotFoundException) {
                activity.startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }
        .show().dress()
}
