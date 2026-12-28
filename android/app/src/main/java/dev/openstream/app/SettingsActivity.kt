package dev.openstream.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.openstream.app.audio.microphones
import dev.openstream.app.audio.selectInput
import dev.openstream.app.discovery.UsbNetworkSupport
import dev.openstream.app.network.HighQualityCapabilities
import dev.openstream.app.stream.ConnectionTarget
import dev.openstream.app.stream.StreamConfig
import dev.openstream.app.stream.VideoQuality

class SettingsActivity : Activity() {

    private lateinit var settingsScroll: ScrollView
    private lateinit var profileCard: View
    private lateinit var viewfinderCard: View
    private lateinit var profileTrigger: LinearLayout
    private lateinit var profileLabel: TextView
    private lateinit var profileMeta: TextView
    private lateinit var profileChevron: ImageView
    private lateinit var profileHint: TextView

    private lateinit var inputLatency: EditText
    private lateinit var inputListeningPort: EditText
    private lateinit var adaptiveSwitch: Switch
    private var audioInputKey: String? = null
    private lateinit var audioInput: TextView
    private lateinit var safetySwitch: Switch
    private lateinit var microphoneSwitch: Switch
    private var safeZone = SafeZone.OFF
    private lateinit var safeZoneButton: TextView
    private lateinit var crosshairSwitch: Switch
    private lateinit var framingGridSwitch: Switch
    private lateinit var tallySwitch: Switch
    private lateinit var autoHideHudSwitch: Switch
    private lateinit var stayOnDefaultSwitch: Switch
    private lateinit var btnSave: TextView
    private lateinit var btnBack: ImageButton
    private lateinit var diagnosticsIp: TextView
    private lateinit var versionInfo: TextView

    private data class ProfileEntry(
        val quality: VideoQuality?, // null = Mic Only (Audio Only)
        val title: String,
        val subtitle: String,
        val isMicOnly: Boolean = false,
        var supported: Boolean = true,
        var unsupportedReason: String? = null,
    )

    private val entries = mutableListOf(
        ProfileEntry(VideoQuality.High, "High", "1080p60 · 25 Mbps"),
        ProfileEntry(VideoQuality.Balanced, "Balanced", "1080p30 · 12 Mbps"),
        ProfileEntry(VideoQuality.DataSaver, "Data Saver", "720p30 · 5 Mbps"),
        ProfileEntry(VideoQuality.LowBandwidth, "Low Bandwidth", "720p30 HEVC · 2.5 Mbps"),
        ProfileEntry(VideoQuality.UltraLow, "Weak Signal", "480p24 HEVC · 1 Mbps"),
        ProfileEntry(VideoQuality.Usb4k, "USB · 4K SDR", "2160p30 · USB tethering"),
        ProfileEntry(VideoQuality.UsbHdr, "USB · 1080p HDR", "HLG10 · USB tethering"),
        ProfileEntry(VideoQuality.Usb4kHdr, "USB · 4K HDR", "2160p30 HLG10 · USB tethering"),
        ProfileEntry(null, "Mic Only", "Audio only · runs in background", isMicOnly = true),
    )

    private var selectedProfileIndex = 1
    private var profilePopup: PopupWindow? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        settingsScroll = findViewById(R.id.settingsScroll)
        profileCard = findViewById(R.id.settingsProfileCard)
        viewfinderCard = findViewById(R.id.settingsViewfinderCard)
        profileTrigger = findViewById(R.id.settingsProfileTrigger)
        profileLabel = findViewById(R.id.settingsProfileLabel)
        profileMeta = findViewById(R.id.settingsProfileMeta)
        profileChevron = findViewById(R.id.settingsProfileChevron)
        profileHint = findViewById(R.id.settingsProfileHint)

        inputLatency = findViewById(R.id.settingsLatency)
        inputListeningPort = findViewById(R.id.settingsListeningPort)
        adaptiveSwitch = findViewById(R.id.settingsAdaptive)
        audioInput = findViewById(R.id.settingsAudioInput)
        audioInput.setOnClickListener { chooseAudioInput() }
        safetySwitch = findViewById(R.id.settingsSafety)
        microphoneSwitch = findViewById(R.id.settingsMicrophone)
        crosshairSwitch = findViewById(R.id.settingsCrosshair)
        safeZoneButton = findViewById(R.id.settingsSafeZone)
        safeZoneButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Preview safe zone")
                .setSingleChoiceItems(SafeZone.entries.map { it.label }.toTypedArray(), safeZone.ordinal) { dialog, index ->
                    safeZone = SafeZone.entries[index]
                    safeZoneButton.text = "Safe zone · ${safeZone.label}"
                    dialog.dismiss()
                }.show()
        }
        framingGridSwitch = findViewById(R.id.settingsFramingGrid)
        tallySwitch = findViewById(R.id.settingsTally)
        autoHideHudSwitch = findViewById(R.id.settingsAutoHideHud)
        stayOnDefaultSwitch = findViewById(R.id.settingsStayOnDefault)
        btnSave = findViewById(R.id.btnSaveSettings)
        btnBack = findViewById(R.id.btnBackSettings)
        diagnosticsIp = findViewById(R.id.settingsDiagnosticsIp)
        versionInfo = findViewById(R.id.settingsVersionInfo)

        profileTrigger.setOnClickListener { toggleProfileDropdown() }

        loadSettings()
        showDiagnosticsAndVersion()

        val cameraId = intent.getStringExtra("cameraId")
        val usbQualities = listOf(VideoQuality.Usb4k, VideoQuality.UsbHdr, VideoQuality.Usb4kHdr)
        Thread({
            val supports = if (cameraId == null) usbQualities.map {
                HighQualityCapabilities.Support(false, "Select a camera before checking this mode")
            } else listOf(
                HighQualityCapabilities.camera4kSdr(this, cameraId, 30, 35_000_000),
                HighQualityCapabilities.hdr(this, cameraId),
                HighQualityCapabilities.hdr(this, cameraId, 3840, 2160, 30, 40_000_000),
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                usbQualities.zip(supports).forEach { (q, sup) ->
                    entries.firstOrNull { it.quality == q }?.let { entry ->
                        entry.supported = sup.available
                        entry.unsupportedReason = if (sup.available) null else sup.reason
                    }
                }
                updateSelectedProfileUi()
            }
        }, "OpenStreamModeCapabilities").start()

        btnSave.setOnClickListener { saveSettings() }
        findViewById<View>(R.id.btnOpenOnboarding).setOnClickListener {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_REPLAY_TOUR_PENDING, true)
                .apply()
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
        btnBack.setOnClickListener {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }

        if (intent.getBooleanExtra(EXTRA_CONTINUE_TOUR, false)) {
            profileCard.postDelayed({ startSettingsTour() }, 220L)
        }
    }

    override fun onDestroy() {
        profilePopup?.dismiss()
        profilePopup = null
        super.onDestroy()
    }

    private fun startSettingsTour() {
        if (isFinishing || isDestroyed) return
        val overlay = SpotlightTourOverlay(this)
        val steps = listOf(
            SpotlightTourOverlay.Step(
                targetView = { profileCard },
                title = "Stream Profiles & Mic Only",
                description = "Tap this menu to switch between 1080p60, Balanced, 4K USB, or Mic Only — which streams just audio in the background with a notification & Disconnect button. OBS can also toggle Mic-Only remotely.",
                nextLabel = "Next →",
                paddingDp = 6f,
                cornerRadiusDp = 18f,
                onBeforeShow = { settingsScroll.smoothScrollTo(0, 0) },
            ),
            SpotlightTourOverlay.Step(
                targetView = { viewfinderCard },
                title = "Viewfinder & OBS Options",
                description = "Turn on the 3×3 framing grid, auto-hide the HUD while live, or keep the screen awake by default. You can replay this interactive walkthrough anytime from the bottom of Settings.",
                nextLabel = "Done",
                paddingDp = 6f,
                cornerRadiusDp = 18f,
                onBeforeShow = { settingsScroll.smoothScrollTo(0, viewfinderCard.top - dp(24)) },
            ),
        )
        val finishTour = {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(OnboardingActivity.KEY_ONBOARDING_COMPLETED, true)
                .apply()
        }
        overlay.start(
            activity = this,
            steps = steps,
            globalOffset = 6,
            globalTotal = 8,
            onComplete = finishTour,
            onSkip = finishTour,
        )
    }

    private fun toggleProfileDropdown() {
        val existing = profilePopup
        if (existing != null && existing.isShowing) {
            existing.dismiss()
            return
        }

        val density = resources.displayMetrics.density
        val sansFont = resources.getFont(R.font.geist_sans)
        val monoFont = resources.getFont(R.font.geist_mono)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = getDrawable(R.drawable.bg_dropdown_popup)
            val pad = dp(8)
            setPadding(pad, pad, pad, pad)
        }
        val rowsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scrollView = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                rowsLayout,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        container.addView(
            scrollView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        entries.forEachIndexed { index, entry ->
            val selected = index == selectedProfileIndex
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = getDrawable(
                    if (selected) R.drawable.bg_dropdown_item_selected else R.drawable.bg_dropdown_item,
                )
                setPadding(dp(14), dp(11), dp(14), dp(11))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0) topMargin = dp(4)
                }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val titleTv = TextView(this).apply {
                text = entry.title
                typeface = sansFont
                textSize = 13.5f
                setTextColor(
                    getColor(
                        when {
                            !entry.supported -> R.color.os_text_tertiary
                            selected -> R.color.os_brand_orange_hi
                            else -> R.color.os_text_primary
                        },
                    ),
                )
            }
            textCol.addView(titleTv)

            val subTv = TextView(this).apply {
                text = if (entry.supported) entry.subtitle else (entry.unsupportedReason ?: "Unavailable on this device")
                typeface = monoFont
                textSize = 10.5f
                setTextColor(getColor(R.color.os_text_tertiary))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(2) }
            }
            textCol.addView(subTv)
            row.addView(textCol)

            if (selected) {
                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(getColor(R.color.os_brand_orange_hi))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                        marginStart = dp(10)
                    }
                }
                row.addView(dot)
            }

            row.setOnClickListener {
                selectedProfileIndex = index
                updateSelectedProfileUi()
                profilePopup?.dismiss()
            }

            rowsLayout.addView(row)
        }

        // Bound popup height to the visible window frame so all 7 profiles stay scrollable
        // and reachable on compact displays, split-screen windows, and large font scales.
        val visibleFrame = android.graphics.Rect()
        window.decorView.getWindowVisibleDisplayFrame(visibleFrame)
        val triggerLoc = IntArray(2)
        profileTrigger.getLocationOnScreen(triggerLoc)
        val popupWidth = profileTrigger.width.coerceAtLeast(dp(220))
        val spaceBelow = (visibleFrame.bottom - (triggerLoc[1] + profileTrigger.height) - dp(16)).coerceAtLeast(0)
        val spaceAbove = (triggerLoc[1] - visibleFrame.top - dp(16)).coerceAtLeast(0)
        val showAbove = spaceBelow < dp(180) && spaceAbove > spaceBelow
        val maxAvail = (if (showAbove) spaceAbove else spaceBelow)
            .coerceAtMost((visibleFrame.height() * 0.65f).toInt())
            .coerceAtLeast(dp(120))

        container.measure(
            View.MeasureSpec.makeMeasureSpec(popupWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxAvail, View.MeasureSpec.AT_MOST),
        )
        val popupHeight = container.measuredHeight.coerceAtMost(maxAvail)

        val popup = PopupWindow(
            container,
            popupWidth,
            popupHeight,
            true,
        ).apply {
            elevation = 16f * density
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            isClippingEnabled = true
            setOnDismissListener {
                profileChevron.animate().rotation(0f).setDuration(180L).start()
                profilePopup = null
            }
        }

        profilePopup = popup
        profileChevron.animate().rotation(180f).setDuration(200L).start()

        container.alpha = 0f
        container.translationY = (if (showAbove) dp(6) else -dp(6)).toFloat()
        if (showAbove) {
            popup.showAsDropDown(profileTrigger, 0, -(profileTrigger.height + popupHeight + dp(8)))
        } else {
            popup.showAsDropDown(profileTrigger, 0, dp(8))
        }
        container.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200L)
            .setInterpolator(PathInterpolator(0.16f, 1f, 0.3f, 1f))
            .start()
    }

    private fun updateSelectedProfileUi() {
        val entry = entries.getOrNull(selectedProfileIndex) ?: return
        profileLabel.text = entry.title
        profileLabel.setTextColor(
            getColor(
                when {
                    !entry.supported -> R.color.os_text_tertiary
                    entry.isMicOnly -> R.color.os_brand_orange_hi
                    else -> R.color.os_text_primary
                },
            ),
        )
        profileMeta.text = entry.subtitle
        profileHint.text = when {
            !entry.supported -> entry.unsupportedReason ?: "Unsupported on this device"
            entry.isMicOnly -> "Camera turns off. Microphone keeps streaming in the background with a notification and Disconnect button."
            else -> "OBS can also switch this phone into Mic-Only mode remotely from the OBS dock."
        }
    }

    private fun microphones() = requireNotNull(getSystemService(AudioManager::class.java))
        .microphones().keys.toList()

    private fun renderInput() {
        val current = selectInput(audioInputKey, microphones())
        val label = current?.name ?: if (audioInputKey == null) "Auto" else "Auto (preferred input unavailable)"
        audioInput.text = "Audio input · $label  ▾"
    }

    private fun chooseAudioInput() {
        val devices = microphones()
        val labels = listOf("Auto") + devices.map { "${it.name} (#${it.id})" }
        val selected = devices.indexOfFirst { it.key == audioInputKey } + 1
        AlertDialog.Builder(this)
            .setTitle("Preferred audio input")
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, index ->
                audioInputKey = devices.getOrNull(index - 1)?.key
                renderInput()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val latency = prefs.getInt(KEY_LATENCY, ConnectionTarget.DEFAULT_LATENCY_MS)
        val hasCustomLatency = prefs.getBoolean(KEY_LATENCY_CUSTOM, latency != ConnectionTarget.DEFAULT_LATENCY_MS)
        if (hasCustomLatency) inputLatency.setText(latency.toString())
        val listenPort = prefs.getInt(KEY_LISTENING_PORT, ConnectionTarget.DEFAULT_PORT)
        inputListeningPort.setText(listenPort.toString())

        val micOnly = prefs.getBoolean(KEY_MIC_ONLY_MODE, false)
        val savedQuality = prefs.getString(KEY_VIDEO_QUALITY, null)
            ?.let { VideoQuality.fromPreference(it) }
            ?: VideoQuality.Balanced
        selectedProfileIndex = if (micOnly) {
            entries.indexOfFirst { it.isMicOnly }
        } else {
            entries.indexOfFirst { it.quality == savedQuality }
        }.takeIf { it >= 0 } ?: 1
        updateSelectedProfileUi()
        adaptiveSwitch.isChecked = prefs.getBoolean(KEY_ADAPTIVE_BITRATE, true)
        audioInputKey = prefs.getString(KEY_AUDIO_INPUT, null)
        renderInput()
        findViewById<Switch>(R.id.settingsHighPass).isChecked = prefs.getBoolean(KEY_HIGH_PASS, false)
        findViewById<Switch>(R.id.settingsLimiter).isChecked = prefs.getBoolean(KEY_LIMITER, false)
        safetySwitch.isChecked = prefs.getBoolean(KEY_SAFETY, true)
        microphoneSwitch.isChecked = prefs.getBoolean(KEY_MICROPHONE_ENABLED, true)
        safeZone = SafeZone.fromPreference(prefs.getString(KEY_SAFE_ZONE, null))
        safeZoneButton.text = "Safe zone · ${safeZone.label}"
        crosshairSwitch.isChecked = prefs.getBoolean(KEY_CROSSHAIR, false)
        framingGridSwitch.isChecked = prefs.getBoolean(KEY_FRAMING_GRID, false)
        tallySwitch.isChecked = prefs.getBoolean(KEY_TALLY, true)
        autoHideHudSwitch.isChecked = prefs.getBoolean(KEY_AUTO_HIDE_HUD, true)
        stayOnDefaultSwitch.isChecked = prefs.getBoolean(KEY_STAY_ON_DEFAULT, false)
    }

    private fun saveSettings() {
        clearValidationErrors()
        val latency = validatedNumber(
            input = inputLatency,
            defaultValue = ConnectionTarget.DEFAULT_LATENCY_MS,
            validRange = StreamConfig.MIN_LATENCY_MS..StreamConfig.MAX_LATENCY_MS,
            label = "Latency",
        ) ?: return
        val listenPort = validatedNumber(
            input = inputListeningPort,
            defaultValue = ConnectionTarget.DEFAULT_PORT,
            validRange = 1024..65535,
            label = "Listening port",
        ) ?: return
        val entry = entries.getOrNull(selectedProfileIndex) ?: entries[1]
        if (!entry.supported) {
            Toast.makeText(this, entry.unsupportedReason ?: "This profile is unavailable on this device", Toast.LENGTH_LONG).show()
            return
        }

        val quality = entry.quality
        if (quality != null && StreamConfig.forQuality(quality).requiresUsb &&
            UsbNetworkSupport.collectIpv4Endpoints().none { it.isUsb }
        ) {
            AlertDialog.Builder(this)
                .setTitle(R.string.usb_tethering_title)
                .setMessage(R.string.usb_tethering_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.usb_tethering_open_settings) { _, _ ->
                    try {
                        startActivity(Intent("android.settings.TETHER_SETTINGS"))
                    } catch (_: ActivityNotFoundException) {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    }
                }
                .show()
            return
        }

        val editor = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putInt(KEY_LATENCY, latency)
            .putBoolean(KEY_LATENCY_CUSTOM, inputLatency.text.toString().trim().isNotEmpty())
            .putInt(KEY_LISTENING_PORT, listenPort)
            .putBoolean(KEY_ADAPTIVE_BITRATE, adaptiveSwitch.isChecked)
            .putString(KEY_AUDIO_INPUT, audioInputKey)
            .putBoolean(KEY_HIGH_PASS, findViewById<Switch>(R.id.settingsHighPass).isChecked)
            .putBoolean(KEY_LIMITER, findViewById<Switch>(R.id.settingsLimiter).isChecked)
            .putBoolean(KEY_SAFETY, safetySwitch.isChecked)
            .putBoolean(KEY_MICROPHONE_ENABLED, microphoneSwitch.isChecked || entry.isMicOnly)
            .putBoolean(KEY_MIC_ONLY_MODE, entry.isMicOnly)
            .putString(KEY_SAFE_ZONE, safeZone.name)
            .putBoolean(KEY_CROSSHAIR, crosshairSwitch.isChecked)
            .putBoolean(KEY_FRAMING_GRID, framingGridSwitch.isChecked)
            .putBoolean(KEY_TALLY, tallySwitch.isChecked)
            .putBoolean(KEY_AUTO_HIDE_HUD, autoHideHudSwitch.isChecked)
            .putBoolean(KEY_STAY_ON_DEFAULT, stayOnDefaultSwitch.isChecked)
        if (quality != null) {
            editor.putString(KEY_VIDEO_QUALITY, quality.name)
        }
        editor.apply()

        Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private fun validatedNumber(
        input: EditText,
        defaultValue: Int,
        validRange: IntRange,
        label: String,
    ): Int? {
        val raw = input.text.toString().trim()
        val value = SettingsValidator.parseNumber(raw, defaultValue, validRange)
        if (value == null) {
            input.error = "$label must be between ${validRange.first} and ${validRange.last}"
            input.requestFocus()
            return null
        }
        return value
    }

    private fun clearValidationErrors() {
        inputLatency.error = null
        inputListeningPort.error = null
    }

    private fun showDiagnosticsAndVersion() {
        val endpoints = UsbNetworkSupport.collectIpv4Endpoints()
        val ip = endpoints.firstOrNull { it.isUsb }?.hostAddress
            ?: endpoints.firstOrNull()?.hostAddress
            ?: "Not connected"
        val listenPort = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getInt(KEY_LISTENING_PORT, ConnectionTarget.DEFAULT_PORT)
        diagnosticsIp.text = "LOCAL ENDPOINT · $ip:$listenPort"
        runCatching {
            val info = packageManager.getPackageInfo(packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            versionInfo.text = "OPENSTREAM · v${info.versionName} ($code)"
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val PREFS_NAME = "shin_settings"
        const val KEY_LATENCY = "latency_ms"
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
        const val KEY_AUTO_HIDE_HUD = "auto_hide_hud"
        const val KEY_STAY_ON_DEFAULT = "stay_on_default"
        const val KEY_REPLAY_TOUR_PENDING = "replay_tour_pending"
        const val EXTRA_CONTINUE_TOUR = "continue_tour"
    }
}
