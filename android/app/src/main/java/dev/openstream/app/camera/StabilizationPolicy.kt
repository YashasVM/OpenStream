package dev.openstream.app.camera

internal enum class Stabilizer { OFF, OPTICAL, ELECTRONIC, PREVIEW }

internal data class StabilizationPolicy(
    val optical: Boolean = false,
    val electronic: Boolean = false,
    val preview: Boolean = false,
) {
    fun modes(allowPreview: Boolean) = buildList {
        add("auto")
        add("off")
        if (optical) add("ois")
        if (electronic || (preview && allowPreview)) add("eis")
    }

    // Keep legacy video stabilization (which can add latency) opt-in.
    fun resolve(mode: String, allowPreview: Boolean): Stabilizer = when {
        optical && (mode == "auto" || mode == "ois") -> Stabilizer.OPTICAL
        preview && allowPreview && (mode == "auto" || mode == "eis") -> Stabilizer.PREVIEW
        electronic && mode == "eis" -> Stabilizer.ELECTRONIC
        else -> Stabilizer.OFF
    }
}
