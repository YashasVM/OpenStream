package dev.openstream.app.stream

import java.util.Locale

// Deterministic video-only fluid queue. Test the actual controller, with its
// requested rate fed back into the next tick. No codec, RF or SRT timing model.
private const val TARGET = 12_000_000
private const val STEP_MS = 10L
private const val START_MS = 4_000L
private const val END_MS = 24_000L

fun main() {
    benchmarkBudgets()
    benchmarkRoaming()
}

private fun cameraController() = AdaptiveBitrateController(
    TARGET, baseWidth = 1920, baseHeight = 1080, lowFpsBitrateThreshold = 1_100_000,
)

private fun benchmarkBudgets() {
    val pollMs = 250L
    println("budget Mbps | first fit ms | excess Mbit | mean offered Mbps | 12 Mbps ms | full profile ms | swaps | min height")
    for (budget in listOf(12.0, 8.0, 4.0, 2.0, 1.0, 0.8, 0.5, 0.3)) {
        val control = cameraController()
        val limit = (budget * 1_000_000).toInt()
        var swaps = 0
        var minHeight = 1080
        var fullProfile: Long? = null
        var sentBits = 0L
        var dropped = 0L
        var queuedBits = 0L
        var excess = 0L
        var offered = 0L
        var fit: Long? = null
        var recovered: Long? = null
        for (ms in 0L..180_000L step STEP_MS) {
            val constrained = ms > START_MS && ms <= END_MS
            val capacity = if (constrained) limit else 20_000_000
            val input = control.currentBitrate * STEP_MS / 1000
            val output = minOf(queuedBits + input, capacity * STEP_MS / 1000)
            queuedBits += input - output
            // Discard traffic beyond a 240 ms queue and count late packets.
            val overflow = maxOf(0, queuedBits - capacity * 240L / 1000)
            queuedBits -= overflow
            dropped += (overflow + 10_527) / 10_528
            sentBits += output
            if (constrained) {
                offered += input
                excess += maxOf(0, input - capacity * STEP_MS / 1000)
            }
            if (ms % pollMs == 0L) {
                val delay = 15.0 + queuedBits * 1000.0 / capacity
                val decision = control.evaluate(
                    SrtTelemetry(1, sentBits / 10_528, 0, 0, 15.0, delay, 0, 0, srtDroppedPackets = dropped), ms,
                )
                decision.targetResolution?.let {
                    control.commitResolution(it.first, it.second, ms)
                    minHeight = minOf(minHeight, it.second)
                    swaps++
                }
            }
            if (ms >= START_MS && ms <= END_MS && fit == null && control.currentBitrate <= limit) {
                fit = ms - START_MS
            }
            if (ms >= END_MS && control.currentBitrate == TARGET) {
                if (recovered == null) recovered = ms - END_MS
                if (control.currentTargetFps == 30 && control.currentResolution?.second == 1080) {
                    fullProfile = ms - END_MS
                    break
                }
            }
        }
        println(String.format(Locale.ROOT, "%11.1f | %12s | %11.2f | %17.2f | %10s | %15s | %5d | %10d",
            budget, fit ?: "never", excess / 1e6, offered / 1e3 / (END_MS - START_MS),
            recovered ?: "never", fullProfile ?: "never", swaps, minHeight))
    }
}

// A 4 s healthy path followed by a longer path with the same spare capacity.
// A single sender drop at handover is optional. Replay a bounded jitter trace.
// Encode every decision into the next packet count, and accept tier changes
// immediately to isolate policy delays from codec/device latency.
private fun benchmarkRoaming() {
    println("new RTT | drop | estimate | min Mbps | min FPS | min height | back to full profile ms")
    for (rtt in listOf(15, 50, 90, 120)) {
        for (drop in listOf(false, true)) {
            for (estimate in listOf(0.0, 24.0)) {
                val controller = cameraController()
                var sentBits = 0L
                var minRate = TARGET
                var minFps = 30
                var minHeight = 1080
                var lastBelow: Long? = null
                val jitter = listOf(0, 2, -1, 1, -2)
                for (n in 0..800) {
                    val ms = n * 250L
                    val moved = ms >= START_MS
                    val delay = (if (moved) rtt else 15) + jitter[n % jitter.size].toDouble()
                    if (n > 0) sentBits += controller.currentBitrate / 4
                    val decision = controller.evaluate(SrtTelemetry(
                        1, sentBits / 10_528, 0, 0, delay, delay, 0, 0,
                        estimatedBandwidthMbps = estimate,
                        srtDroppedPackets = if (moved && drop) 1 else 0,
                    ), ms)
                    decision.targetResolution?.let { controller.commitResolution(it.first, it.second, ms) }
                    val height = checkNotNull(controller.currentResolution).second
                    minRate = minOf(minRate, controller.currentBitrate)
                    minFps = minOf(minFps, controller.currentTargetFps)
                    minHeight = minOf(minHeight, height)
                    if (controller.currentBitrate < TARGET || controller.currentTargetFps < 30 || height < 1080) {
                        lastBelow = ms
                    }
                }
                val recovery = when (lastBelow) {
                    null -> "held"
                    200_000L -> "never"
                    else -> (lastBelow + 250L - START_MS).toString()
                }
                println(String.format(Locale.ROOT, "%7d | %4s | %8.1f | %8.2f | %7d | %10d | %s",
                    rtt, drop, estimate, minRate / 1e6, minFps, minHeight, recovery))
            }
        }
    }
}
