package dev.openstream.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.openstream.app.discovery.UsbNetworkSupport
import dev.openstream.app.network.HighQualityCapabilities
import dev.openstream.app.stream.ConnectionTarget
import dev.openstream.app.stream.StreamConfig
import dev.openstream.app.stream.VideoQuality

class SettingsActivity : Activity() {

    private lateinit var inputLatency: EditText
    private lateinit var inputListeningPort: EditText
    private lateinit var qualitySpinner: Spinner
    private lateinit var profileHint: TextView
    private lateinit var adaptiveSwitch: Switch
    private lateinit var microphoneSwitch: Switch
    private lateinit var framingGridSwitch: Switch
    private lateinit var autoHideHudSwitch: Switch
    private lateinit var stayOnDefaultSwitch: Switch
    private lateinit var btnSave: TextView
    private lateinit var btnBack: ImageButton
    private lateinit var diagnosticsIp: TextView
    private lateinit var versionInfo: TextView

    private data class ProfileEntry(
        val quality: VideoQuality?, // null = Mic Only (Audio Only)
        val label: String,
        val isMicOnly: Boolean = false,
        var supported: Boolean = true,
        var unsupportedReason: String? = null,
    )

    private val entries = mutableListOf(
        ProfileEntry(VideoQuality.High, "High · 1080p60 · 25 Mbps"),
        ProfileEntry(VideoQuality.Balanced, "Balanced · 1080p30 · 12 Mbps"),
        ProfileEntry(VideoQuality.DataSaver, "Data Saver · 720p30 · 8 Mbps"),
        ProfileEntry(VideoQuality.Usb4k, "USB · 4K SDR · 30 fps"),
        ProfileEntry(VideoQuality.UsbHdr, "USB · 1080p HLG10 HDR"),
        ProfileEntry(VideoQuality.Usb4kHdr, "USB · 4K HLG10 HDR"),
        ProfileEntry(null, "Mic Only · Audio Only (No Video)", isMicOnly = true),
    )

    private lateinit var spinnerAdapter: ArrayAdapter<String>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        inputLatency = findViewById(R.id.settingsLatency)
        inputListeningPort = findViewById(R.id.settingsListeningPort)
        qualitySpinner = findViewById(R.id.settingsQualitySpinner)
        profileHint = findViewById(R.id.settingsProfileHint)
        adaptiveSwitch = findViewById(R.id.settingsAdaptive)
        microphoneSwitch = findViewById(R.id.settingsMicrophone)
        framingGridSwitch = findViewById(R.id.settingsFramingGrid)
        autoHideHudSwitch = findViewById(R.id.settingsAutoHideHud)
        stayOnDefaultSwitch = findViewById(R.id.settingsStayOnDefault)
        btnSave = findViewById(R.id.btnSaveSettings)
        btnBack = findViewById(R.id.btnBackSettings)
        diagnosticsIp = findViewById(R.id.settingsDiagnosticsIp)
        versionInfo = findViewById(R.id.settingsVersionInfo)

        setupProfileSpinner()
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
                updateProfileHint(qualitySpinner.selectedItemPosition)
            }
        }, "OpenStreamModeCapabilities").start()

        btnSave.setOnClickListener { saveSettings() }
        findViewById<View>(R.id.btnOpenOnboarding).setOnClickListener {
            startActivity(Intent(this, OnboardingActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
        btnBack.setOnClickListener {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
    }

    private fun setupProfileSpinner() {
        val monoFont = resources.getFont(R.font.geist_mono)
        val labels = entries.map { it.label }
        spinnerAdapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                return (super.getView(position, convertView, parent) as TextView).apply {
                    typeface = monoFont
                    textSize = 13f
                    setTextColor(getColor(R.color.os_text_primary))
                }
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                return (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    typeface = monoFont
                    textSize = 13f
                    val pad = (14 * resources.displayMetrics.density).toInt()
                    setPadding(pad, pad, pad, pad)
                    val entry = entries[position]
                    setTextColor(
                        getColor(
                            when {
                                !entry.supported -> R.color.os_text_tertiary
                                position == qualitySpinner.selectedItemPosition -> R.color.os_brand_orange_hi
                                else -> R.color.os_text_primary
                            },
                        ),
                    )
                    setBackgroundColor(getColor(R.color.os_panel))
                }
            }
        }
        qualitySpinner.adapter = spinnerAdapter
        qualitySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateProfileHint(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun updateProfileHint(position: Int) {
        val entry = entries.getOrNull(position) ?: return
        profileHint.text = when {
            !entry.supported -> entry.unsupportedReason ?: "Unsupported on this device"
            entry.isMicOnly -> "Camera turns off. Microphone keeps streaming in the background with a notification and Disconnect button."
            else -> "OBS can also switch this phone into Mic-Only mode remotely from the OBS dock."
        }
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val latency = prefs.getInt(KEY_LATENCY, ConnectionTarget.DEFAULT_LATENCY_MS)
        if (latency != ConnectionTarget.DEFAULT_LATENCY_MS) inputLatency.setText(latency.toString())
        val listenPort = prefs.getInt(KEY_LISTENING_PORT, ConnectionTarget.DEFAULT_PORT)
        inputListeningPort.setText(listenPort.toString())

        val micOnly = prefs.getBoolean(KEY_MIC_ONLY_MODE, false)
        val savedQuality = prefs.getString(KEY_VIDEO_QUALITY, null)
            ?.let { VideoQuality.fromPreference(it) }
            ?: VideoQuality.Balanced
        val index = if (micOnly) {
            entries.indexOfFirst { it.isMicOnly }
        } else {
            entries.indexOfFirst { it.quality == savedQuality }
        }.takeIf { it >= 0 } ?: 1
        qualitySpinner.setSelection(index)

        adaptiveSwitch.isChecked = prefs.getBoolean(KEY_ADAPTIVE_BITRATE, true)
        microphoneSwitch.isChecked = prefs.getBoolean(KEY_MICROPHONE_ENABLED, true)
        framingGridSwitch.isChecked = prefs.getBoolean(KEY_FRAMING_GRID, false)
        autoHideHudSwitch.isChecked = prefs.getBoolean(KEY_AUTO_HIDE_HUD, true)
        stayOnDefaultSwitch.isChecked = prefs.getBoolean(KEY_STAY_ON_DEFAULT, false)
    }

    private fun saveSettings() {
        clearValidationErrors()
        val latency = validatedNumber(
            input = inputLatency,
            defaultValue = ConnectionTarget.DEFAULT_LATENCY_MS,
            validRange = 80..200,
            label = "Latency",
        ) ?: return
        val listenPort = validatedNumber(
            input = inputListeningPort,
            defaultValue = ConnectionTarget.DEFAULT_PORT,
            validRange = 1024..65535,
            label = "Listening port",
        ) ?: return

        val entry = entries.getOrNull(qualitySpinner.selectedItemPosition) ?: entries[1]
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
            .putInt(KEY_LISTENING_PORT, listenPort)
            .putBoolean(KEY_ADAPTIVE_BITRATE, adaptiveSwitch.isChecked)
            .putBoolean(KEY_MICROPHONE_ENABLED, microphoneSwitch.isChecked || entry.isMicOnly)
            .putBoolean(KEY_MIC_ONLY_MODE, entry.isMicOnly)
            .putBoolean(KEY_FRAMING_GRID, framingGridSwitch.isChecked)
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

    companion object {
        const val PREFS_NAME = "shin_settings"
        const val KEY_LATENCY = "latency_ms"
        const val KEY_LISTENING_PORT = "listening_port"
        const val KEY_VIDEO_QUALITY = "video_quality"
        const val KEY_ADAPTIVE_BITRATE = "adaptive_bitrate"
        const val KEY_MICROPHONE_ENABLED = "microphone_enabled"
        const val KEY_MIC_ONLY_MODE = "mic_only_mode"
        const val KEY_FRAMING_GRID = "framing_grid"
        const val KEY_AUTO_HIDE_HUD = "auto_hide_hud"
        const val KEY_STAY_ON_DEFAULT = "stay_on_default"
    }
}
