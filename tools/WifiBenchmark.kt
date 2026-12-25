package dev.openstream.app.stream

import java.util.Locale

// Deterministic video-only fluid queue. Test the actual controller, with its
// requested rate fed back into the next tick. No codec, RF or SRT timing model.
private const val TARGET = 12_000_000
private const val STEP_MS = 20L
private const val START_MS = 4_000L
private const val END_MS = 24_000L

fun main(args: Array<String>) {
    val pollMs = args.single().toLong()
    require(pollMs > 0 && pollMs % STEP_MS == 0L)
    println("budget Mbps | first fit ms | excess Mbit | mean offered Mbps | back to 12 Mbps ms")
    for (budget in listOf(12, 8, 4, 2)) {
        val control = AdaptiveBitrateController(TARGET)
        val limit = budget * 1_000_000
        var sent = 0L
        var dropped = 0L
        var acks = 0L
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
            // Discard traffic beyond a 240 ms queue. Both policies observe
            // the same delay. Only the new one reads the sender drop counter.
            val overflow = maxOf(0, queuedBits - capacity * 240L / 1000)
            queuedBits -= overflow
            dropped += (overflow + 10_527) / 10_528
            sent += output / 10_528
            if (output > 0) acks++
            if (constrained) {
                offered += input
                excess += maxOf(0, input - capacity * STEP_MS / 1000)
            }
            if (ms % pollMs == 0L) {
                val delay = 15.0 + queuedBits * 1000.0 / capacity
                control.update(SrtTelemetry(1, sent, 0, 0, 15.0, delay, 0, 0, dropped, acks), ms)
            }
            if (ms >= START_MS && ms <= END_MS && fit == null && control.currentBitrate <= limit) {
                fit = ms - START_MS
            }
            if (ms >= END_MS && control.currentBitrate == TARGET) {
                recovered = ms - END_MS
                break
            }
        }
        println(String.format(Locale.ROOT, "%11d | %12s | %11.2f | %17.2f | %18s",
            budget, fit ?: "never", excess / 1e6, offered / 1e3 / (END_MS - START_MS), recovered ?: "never"))
    }
}
