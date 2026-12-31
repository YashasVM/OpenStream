package dev.openstream.app

import android.content.Context
import dev.openstream.app.deck.DeckMain
import dev.openstream.app.discovery.DiscoveredObsDevice
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Whether OBS may reach this phone. The whole app shares one, and everything that opens a
 * port, answers OBS or starts a listener asks it first. Only End stream closes it and only
 * Connect opens it. A dropped connection leaves it open, so OBS reconnects by itself.
 */
internal class ObsPort(saved: Saved = Saved(), private val save: (Saved) -> Unit = {}) {
    /** What survives a restart. */
    data class Saved(
        val open: Boolean = true,
        /** The OBS source this phone last streamed to. */
        val lastComputer: String? = null,
        /** [lastComputer] has not been free since, so if it says busy it is waiting for this phone. */
        val stillHeld: Boolean = false,
        /** A pairing link opened while disconnected. Connect uses it. */
        val pairing: String? = null,
    )

    @Volatile private var state = saved

    /** New each time the port opens, so OBS can tell a late message from a new one. */
    @Volatile var id: String = UUID.randomUUID().toString()
        private set

    /** Connect was tapped, but the computer was not there yet. */
    @Volatile var looking = false
        private set

    /** The computer the person chose for it. Null means the last one used, or else the only one there. */
    @Volatile var lookingFor: String? = null
        private set
    private var chosenBy = 0L
    private var firstSeenAt: Long? = null

    val isOpen get() = state.open
    val lastComputer get() = state.lastComputer
    val pairing get() = state.pairing

    private fun change(next: Saved) {
        if (next == state) return
        state = next
        save(next)
    }

    /** Returns false when it was open already. */
    @Synchronized fun open(): Boolean {
        if (state.open) return false
        id = UUID.randomUUID().toString()
        change(state.copy(open = true))
        return true
    }

    /** Returns the [id] that just ended, or null when it was closed already. */
    @Synchronized fun close(): String? {
        found()
        if (!state.open) return null
        change(state.copy(open = false))
        return id
    }

    @Synchronized fun savePairing(link: String?) = change(state.copy(pairing = link))

    /** Remembers the tap on Connect. A choice made by turning the dial counts from [chosenBy] on. */
    @Synchronized fun lookFor(computer: String?, chosenBy: Long = 0L) {
        looking = true
        lookingFor = computer
        this.chosenBy = chosenBy
        firstSeenAt = null
    }

    @Synchronized fun found() {
        looking = false
        lookingFor = null
    }

    /** The computer the remembered tap is waiting for, once it can be used. */
    @Synchronized fun wanted(devices: List<DiscoveredObsDevice>, nowMs: Long): DiscoveredObsDevice? {
        if (!looking || nowMs < chosenBy) return null
        val usable = devices.filter(::canUse)
        lookingFor?.let { chosen -> return usable.firstOrNull { it.sourceInstanceId == chosen } }
        if (devices.isEmpty()) return null
        val since = firstSeenAt ?: nowMs.also { firstSeenAt = it }
        // The last one gets a moment to show up. After that a single other one will do,
        // and with several the person chooses.
        return usable.firstOrNull { it.sourceInstanceId == state.lastComputer }
            ?: usable.singleOrNull()?.takeIf { nowMs - since >= PREFER_LAST_MS }
    }

    /** OBS accepted this phone. */
    @Synchronized fun connected(computer: String) {
        found()
        change(state.copy(lastComputer = computer, stillHeld = true))
    }

    /** Call for every list of computers while no reservation is held or asked for. */
    @Synchronized fun seenWhileFree(devices: List<DiscoveredObsDevice>) {
        if (devices.any { it.sourceInstanceId == state.lastComputer && !it.busy }) change(state.copy(stillHeld = false))
    }

    /** A computer that never heard this phone leave still says busy, but it is waiting for this phone. */
    fun canUse(device: DiscoveredObsDevice): Boolean =
        !device.busy || state.let { it.stillHeld && it.lastComputer == device.sourceInstanceId }

    companion object {
        const val PREFER_LAST_MS = 2_500L
        private const val OPEN = "obs_port_open"
        private const val LAST = "obs_last_computer"
        private const val HELD = "obs_last_computer_held"
        private const val PAIRING = "obs_saved_pairing"

        @Volatile private var shared: ObsPort? = null

        fun get(context: Context): ObsPort = shared ?: synchronized(this) {
            shared ?: load(context.applicationContext).also { shared = it }
        }

        private fun load(context: Context): ObsPort {
            val prefs = context.getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
            val saved = Saved(
                open = prefs.getBoolean(OPEN, true),
                lastComputer = prefs.getString(LAST, null),
                stillHeld = prefs.getBoolean(HELD, false),
                pairing = prefs.getString(PAIRING, null),
            )
            return ObsPort(saved) {
                prefs.edit().putBoolean(OPEN, it.open).putString(LAST, it.lastComputer)
                    .putBoolean(HELD, it.stillHeld).putString(PAIRING, it.pairing).apply()
            }
        }

        /** Closes and opens the port in the order it was asked for, off the UI thread. */
        val worker: ExecutorService by lazy {
            Executors.newSingleThreadExecutor { Thread(it, "OpenStreamObsPort").apply { isDaemon = true } }
        }
    }
}

/** What the main button does. While the port is closed it always offers Connect. */
internal fun mainAction(portOpen: Boolean, connected: Boolean, connecting: Boolean, knowsComputer: Boolean) = when {
    connected -> DeckMain.End
    !portOpen -> DeckMain.Connect
    connecting -> DeckMain.Cancel
    knowsComputer -> DeckMain.Connect
    else -> DeckMain.Setup
}
