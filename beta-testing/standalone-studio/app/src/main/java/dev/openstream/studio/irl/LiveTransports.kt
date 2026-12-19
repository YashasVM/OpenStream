package dev.openstream.studio.irl

import java.io.File

/** Picks the publisher implementation for a destination. */
object LiveTransports {
    fun forSettings(settings: LiveSettings, relayQueueDir: File? = null): LiveTransport = when (settings.platform) {
        LivePlatform.PC_RELAY -> PcRelayLiveTransport(
            requireNotNull(relayQueueDir) { "PC Relay requires a writable queue directory." },
        )
        LivePlatform.CUSTOM_SRT -> SrtLiveTransport()
        else -> RtmpLiveTransport()
    }
}
