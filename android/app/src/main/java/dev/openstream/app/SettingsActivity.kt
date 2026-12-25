package dev.openstream.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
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
    private lateinit var qualityGroup: RadioGroup
    private lateinit var adaptiveSwitch: Switch
    private lateinit var microphoneSwitch: Switch
    private lateinit var btnSave: TextView
    private lateinit var btnBack: TextView
    private lateinit var versionInfo: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        inputLatency = findViewById(R.id.settingsLatency)
        inputListeningPort = findViewById(R.id.settingsListeningPort)
        qualityGroup = findViewById(R.id.settingsQuality)
        adaptiveSwitch = findViewById(R.id.settingsAdaptive)
        microphoneSwitch = findViewById(R.id.settingsMicrophone)
        btnSave = findViewById(R.id.btnSaveSettings)
        btnBack = findViewById(R.id.btnBackSettings)
        versionInfo = findViewById(R.id.settingsVersionInfo)

        loadSettings()
        showVersionInfo()
        val cameraId = intent.getStringExtra("cameraId")
        val modes = listOf(R.id.qualityUsb4k, R.id.qualityUsbHdr, R.id.qualityUsb4kHdr)
        modes.forEach { findViewById<RadioButton>(it).isEnabled = false }
        Thread({
            val supports = if (cameraId == null) modes.map {
                HighQualityCapabilities.Support(false, "Select a camera before checking this mode")
            } else listOf(
                HighQualityCapabilities.camera4kSdr(this, cameraId, 30, 35_000_000),
                HighQualityCapabilities.hdr(this, cameraId),
                HighQualityCapabilities.hdr(this, cameraId, 3840, 2160, 30, 40_000_000),
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                modes.zip(supports).forEach { (id, support) ->
                    findViewById<RadioButton>(id).apply {
                        isEnabled = support.available
                        if (!support.available) {
                            text = "$text\n${support.reason}"
                            if (isChecked) qualityGroup.check(R.id.qualityBalanced)
                        }
                    }
                }
            }
        }, "OpenStreamModeCapabilities").start()

        btnSave.setOnClickListener { saveSettings() }
        btnBack.setOnClickListener { finish() }
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val latency = prefs.getInt(KEY_LATENCY, ConnectionTarget.DEFAULT_LATENCY_MS)
        if (latency != ConnectionTarget.DEFAULT_LATENCY_MS) inputLatency.setText(latency.toString())
        val listenPort = prefs.getInt(KEY_LISTENING_PORT, ConnectionTarget.DEFAULT_PORT)
        inputListeningPort.setText(listenPort.toString())
        val savedQuality = prefs.getString(KEY_VIDEO_QUALITY, null)
            ?.let { VideoQuality.fromPreference(it) }
            ?: VideoQuality.Balanced
        qualityGroup.check(when (savedQuality) {
            VideoQuality.UltraLow -> R.id.qualityUltraLow
            VideoQuality.LowBandwidth -> R.id.qualityLowBandwidth
            VideoQuality.DataSaver -> R.id.qualityDataSaver
            VideoQuality.Balanced -> R.id.qualityBalanced
            VideoQuality.High -> R.id.qualityHigh
            VideoQuality.Usb4k -> R.id.qualityUsb4k
            VideoQuality.UsbHdr -> R.id.qualityUsbHdr
            VideoQuality.Usb4kHdr -> R.id.qualityUsb4kHdr
        })
        adaptiveSwitch.isChecked = prefs.getBoolean(KEY_ADAPTIVE_BITRATE, true)
        microphoneSwitch.isChecked = prefs.getBoolean(KEY_MICROPHONE_ENABLED, true)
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
        val quality = when (qualityGroup.checkedRadioButtonId) {
            R.id.qualityUltraLow -> VideoQuality.UltraLow
            R.id.qualityLowBandwidth -> VideoQuality.LowBandwidth
            R.id.qualityDataSaver -> VideoQuality.DataSaver
            R.id.qualityBalanced -> VideoQuality.Balanced
            R.id.qualityUsb4k -> VideoQuality.Usb4k
            R.id.qualityUsbHdr -> VideoQuality.UsbHdr
            R.id.qualityUsb4kHdr -> VideoQuality.Usb4kHdr
            else -> VideoQuality.High
        }

        if (StreamConfig.forQuality(quality).requiresUsb &&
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

        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putInt(KEY_LATENCY, latency)
            .putInt(KEY_LISTENING_PORT, listenPort)
            .putString(KEY_VIDEO_QUALITY, quality.name)
            .putBoolean(KEY_ADAPTIVE_BITRATE, adaptiveSwitch.isChecked)
            .putBoolean(KEY_MICROPHONE_ENABLED, microphoneSwitch.isChecked)
            .apply()

        Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
        finish()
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

    private fun showVersionInfo() {
        runCatching {
            val info = packageManager.getPackageInfo(packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            versionInfo.text = "OpenStream v${info.versionName} (${code})"
        }
    }

    companion object {
        const val PREFS_NAME = "shin_settings"
        const val KEY_LATENCY = "latency_ms"
        const val KEY_LISTENING_PORT = "listening_port"
        const val KEY_VIDEO_QUALITY = "video_quality"
        const val KEY_ADAPTIVE_BITRATE = "adaptive_bitrate"
        const val KEY_MICROPHONE_ENABLED = "microphone_enabled"
    }
}
