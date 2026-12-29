package dev.openstream.app.stream

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveBitrateTraceTest {
    private data class Link(val mbps: Double, val rttMs: Double = 20.0, val estimate: Double = mbps)
    private data class Trace(
        val name: String,
        val link: (Int) -> Link,
    )
    private data class Output(val bitrate: Int, val height: Int, val fps: Int, val keyframe: Boolean)

    @Test fun linkTraces() {
        val traces = listOf(
            Trace("Good") { Link(18.0) },
            Trace("Jitter, no loss") { i ->
                Link(18.0, listOf(18.0, 96.0, 31.0, 170.0, 22.0, 64.0)[i % 6], estimate = 3.0)
            },
            Trace("2 s outage") { i -> Link(if (i in 24..31) 0.0 else 18.0) },
            Trace("Steady 3 Mbps") { Link(3.0) },
            Trace("Recovers at 15 s") { i ->
                if (i < 60) Link(3.0)
                else Link(18.0, estimate = if (i < 108) 3.0 else 18.0)
            },
        )
        for (trace in traces) {
            val output = simulate(trace)
            val bitrate = output.map { it.bitrate }.average() / 1_000_000.0
            val height = output.map { it.height }.average()
            val last = output.last()
            println(String.format(Locale.ROOT, "%s | %.2f Mbps | %.0f rows | %dp%d",
                trace.name, bitrate, height, last.height, last.fps))
            when (trace.name) {
                "Good", "Jitter, no loss" -> {
                    assertTrue(trace.name, output.all { it.bitrate == TARGET && it.height == 1080 && it.fps == 60 })
                }
                "2 s outage" -> {
                    assertTrue(output.subList(24, 32).any { it.keyframe })
                    assertTrue(output.subList(24, 32).any { it.bitrate <= 1_500_000 })
                    assertEquals(TARGET, output[76].bitrate)
                    assertEquals(1080, last.height)
                }
                "Steady 3 Mbps" -> {
                    val settled = output.drop(48)
                    assertTrue(settled.all { it.height == 720 && it.fps == 30 })
                    assertTrue(settled.map { it.bitrate }.average() in 2_200_000.0..3_000_000.0)
                    assertTrue(output.indexOfFirst { it.fps == 30 } < output.indexOfFirst { it.height == 720 })
                }
                "Recovers at 15 s" -> {
                    assertEquals(720, output[59].height)
                    assertEquals(TARGET, last.bitrate)
                    assertEquals(1080, last.height)
                    assertEquals(60, last.fps)
                }
            }
        }
    }

    // Deterministic fluid queue. Each 250 ms interval sends at the previous
    // target plus 200 kbps for audio/mux overhead, serves up to the link rate,
    // and discards excess older than 180 ms. The receiver sees no loss on the
    // jitter trace. ACK delay is represented in SRT's send-buffer duration.
    private fun simulate(trace: Trace): List<Output> {
        val controller = AdaptiveBitrateController(
            TARGET, baseWidth = 1920, baseHeight = 1080, baseFps = 60,
            lowFpsBitrateThreshold = 1_100_000,
        )
        var sentPackets = 0L
        var droppedPackets = 0L
        var backlogBits = 0.0
        return (0 until 160).map { i ->
            val link = trace.link(i)
            val rate = link.mbps * 1_000_000
            val demand = backlogBits + (controller.currentBitrate + 200_000) * 0.25
            val delivered = minOf(demand, rate * 0.25)
            sentPackets += (delivered / PACKET_BITS).toLong()
            val unsent = demand - delivered
            // Keep a bounded queue while the link is down, too.
            backlogBits = minOf(unsent, maxOf(500_000.0, rate) * 0.18)
            droppedPackets += ((unsent - backlogBits) / PACKET_BITS).toLong()
            val queueMs = if (rate > 0) backlogBits * 1000 / rate else 180.0
            val decision = controller.evaluate(
                SrtTelemetry(
                    sessionGeneration = 1, sentPackets = sentPackets, lostPackets = 0,
                    retransmittedPackets = 0, rttMs = link.rttMs,
                    sendBufferMs = link.rttMs + queueMs, queuedBytes = 0,
                    sendBufferPackets = (backlogBits / PACKET_BITS).toInt(),
                    estimatedBandwidthMbps = link.estimate, sendRateMbps = delivered / 250_000,
                    srtDroppedPackets = droppedPackets,
                ),
                i * 250L,
            )
            decision.targetResolution?.let { (w, h) -> controller.commitResolution(w, h) }
            Output(controller.currentBitrate, requireNotNull(controller.currentResolution).second,
                controller.currentTargetFps, decision.requestKeyframe)
        }
    }

    private companion object {
        const val TARGET = 12_000_000
        const val PACKET_BITS = 1316 * 8
    }
}
