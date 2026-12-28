package dev.openstream.app.audio

internal data class AudioInput(val id: Int, val type: Int, val address: String, val name: String) {
    // Android port IDs can change on reconnect. Prefer the device address when available.
    val key = if (address.isBlank()) "$type:port:$id:$name" else "$type:address:$address"
}

internal fun selectInput(key: String?, inputs: List<AudioInput>): AudioInput? =
    inputs.singleOrNull { it.key == key }

/** Cache only confirmed routes. A failed reset leaves the actual route unknown. */
internal class PreferredRoute {
    private var preferredId: Int? = null
    private var resetPending = false

    fun update(selected: AudioInput?, apply: (AudioInput?) -> Boolean): Boolean {
        if (!resetPending && preferredId == selected?.id) return true
        if (selected != null && apply(selected)) {
            preferredId = selected.id
            resetPending = false
        } else {
            resetPending = !apply(null)
            if (!resetPending) preferredId = null
        }
        return !resetPending
    }
}
