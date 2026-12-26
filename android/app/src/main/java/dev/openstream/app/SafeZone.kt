package dev.openstream.app

internal enum class SafeZone(val label: String, private val ratio: Float) {
    OFF("Off", 0f), LANDSCAPE("16:9", 16f / 9), PORTRAIT("9:16", 9f / 16), SQUARE("1:1", 1f);

    fun bounds(width: Float, height: Float): Bounds? {
        if (this == OFF || width <= 0 || height <= 0) return null
        val x = (width - minOf(width, height * ratio)) / 2
        val y = (height - minOf(height, width / ratio)) / 2
        return Bounds(x, y, width - x, height - y)
    }

    data class Bounds(val left: Float, val top: Float, val right: Float, val bottom: Float)

    companion object {
        fun fromPreference(value: String?) = entries.firstOrNull { it.name == value } ?: OFF
    }
}
