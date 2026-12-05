package dev.openstream.studio.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord

class AudioInputDevices(context: Context) {
    private val manager = context.getSystemService(AudioManager::class.java)

    fun available(): Array<AudioDeviceInfo> = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)

    fun apply(record: AudioRecord, deviceId: Int?): Boolean {
        val devices = available()
        val phone = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val preferred = deviceId?.let { id -> devices.firstOrNull { it.id == id } } ?: phone
        return record.setPreferredDevice(preferred) ||
            (preferred != phone && record.setPreferredDevice(phone))
    }
}
