package dev.openstream.studio.audio

import android.content.Context
import android.media.AudioDeviceInfo

class AudioMixerSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("studio_audio_mixer", Context.MODE_PRIVATE)
    private val devices = AudioInputDevices(context)

    fun load(): AudioMixerSettings {
        val type = prefs.getInt("device_type", -1)
        val name = prefs.getString("device_name", null)
        val address = prefs.getString("device_address", null)
        val device = devices.available().firstOrNull {
            it.type == type && it.productName.toString() == name && it.address == address
        }
        return AudioMixerSettings(prefs.getInt("gain", 100).coerceIn(0, 200), prefs.getBoolean("mute", false),
            prefs.getBoolean("gate", false), prefs.getInt("threshold", -45).coerceIn(-96, 0), device?.id)
    }

    fun save(settings: AudioMixerSettings) {
        val device: AudioDeviceInfo? = devices.available().firstOrNull { it.id == settings.inputDeviceId }
        prefs.edit().putInt("gain", settings.gainPercent).putBoolean("mute", settings.muted)
            .putBoolean("gate", settings.gateEnabled).putInt("threshold", settings.gateThresholdDb)
            .putInt("device_type", device?.type ?: -1).putString("device_name", device?.productName?.toString())
            .putString("device_address", device?.address).apply()
    }
}
