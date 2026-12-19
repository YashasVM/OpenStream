package dev.openstream.studio.stream

/** Cumulative SRT counters, sampled without clearing the native statistics. */
data class SrtTelemetry(
    val sessionGeneration: Long,
    val sentPackets: Long,
    val lostPackets: Long,
    val retransmittedPackets: Long,
    val rttMs: Double,
    val sendBufferMs: Double,
    val queuedBytes: Long,
    val sendBufferPackets: Int,
)

