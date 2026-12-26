package dev.openstream.app.audio

internal data class AudioInput(val id: Int, val type: Int, val address: String, val name: String) {
    // Android port IDs can change on reconnect. Prefer the device address when available.
    val key = if (address.isBlank()) "$type:port:$id:$name" else "$type:address:$address"
}

internal fun selectInput(key: String?, inputs: List<AudioInput>): AudioInput? =
    inputs.singleOrNull { it.key == key }
