package dev.openstream.app

import dev.openstream.app.deck.DeckMain

/**
 * Whether OBS may reach this phone. Ending the stream closes it, and only the person
 * can open it again. A dropped connection leaves it open, so OBS reconnects by itself.
 */
internal class ObsPort(open: Boolean, private val save: (Boolean) -> Unit) {
    @Volatile var isOpen = open
        private set

    fun open() = set(true)
    fun close() = set(false)

    /** Returns false when nothing changed. */
    private fun set(open: Boolean): Boolean {
        if (isOpen == open) return false
        isOpen = open
        save(open)
        return true
    }

    companion object {
        const val KEY = "obs_port_open"
    }
}

/** What the main button does. While the port is closed it always offers Connect. */
internal fun mainAction(portOpen: Boolean, connected: Boolean, connecting: Boolean, hasComputer: Boolean) = when {
    connected -> DeckMain.End
    !portOpen -> DeckMain.Connect
    connecting -> DeckMain.Cancel
    hasComputer -> DeckMain.Connect
    else -> DeckMain.Setup
}
