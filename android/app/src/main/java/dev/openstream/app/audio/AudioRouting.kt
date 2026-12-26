package dev.openstream.app.audio

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.openstream.app.SettingsActivity

internal fun AudioManager.microphones(): Map<AudioInput, AudioDeviceInfo> =
    getDevices(AudioManager.GET_DEVICES_INPUTS).mapNotNull { device ->
        val kind = when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in mic"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth"
            else -> return@mapNotNull null
        }
        val name = "$kind · ${device.productName}"
        AudioInput(device.id, device.type, device.address, name) to device
    }.toMap()

/** Each recorder owns its callbacks, including when Mic Only outlives the activity. */
internal class AudioRouting(
    context: Context,
    private val recorder: AudioRecord,
    private val processor: PcmProcessor,
) : AudioDeviceCallback(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val manager = requireNotNull(context.getSystemService(AudioManager::class.java))
    private val prefs = context.getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
    private var closed = false
    private var preferredId: Int? = null

    @Synchronized fun start() {
        prefs.registerOnSharedPreferenceChangeListener(this)
        updateEffects()
        manager.registerAudioDeviceCallback(this, Handler(Looper.getMainLooper()))
        updateRoute()
    }

    @Synchronized fun close() {
        closed = true
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        manager.unregisterAudioDeviceCallback(this)
    }

    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = updateRoute()
    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = updateRoute()

    override fun onSharedPreferenceChanged(preferences: SharedPreferences, key: String?) {
        if (key == SettingsActivity.KEY_AUDIO_INPUT || key == null) updateRoute()
        updateEffects()
    }

    private fun updateEffects() {
        processor.highPass = prefs.getBoolean(SettingsActivity.KEY_HIGH_PASS, false)
        processor.limiter = prefs.getBoolean(SettingsActivity.KEY_LIMITER, false)
    }

    @Synchronized private fun updateRoute() {
        if (closed) return
        val key = prefs.getString(SettingsActivity.KEY_AUDIO_INPUT, null)
        val devices = if (key == null) emptyMap() else manager.microphones()
        val selected = selectInput(key, devices.keys.toList())
        if (preferredId == selected?.id) return
        val device = selected?.let { devices[it] }
        if (device != null && runCatching { recorder.setPreferredDevice(device) }.getOrDefault(false)) {
            preferredId = device.id
        } else {
            if (!runCatching { recorder.setPreferredDevice(null) }.getOrDefault(false)) {
                Log.w("AudioRouting", "Could not reset microphone preference")
            }
            preferredId = null
        }
    }
}
