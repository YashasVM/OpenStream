package dev.openstream.studio.irl

import kotlin.math.pow
import kotlin.random.Random

enum class LiveFailure { TRANSIENT, AUTH, CONFIG }

object FailureClassifier {
    fun classify(reason: String): LiveFailure {
        val lower = reason.lowercase()
        return when {
            listOf("auth", "denied", "badname", "invalid stream", "invalid key", "rejected", "403", "401").any { it in lower } -> LiveFailure.AUTH
            listOf("endpoint malformed", "certificate", "sslhandshake", "hostname", "not supported").any { it in lower } -> LiveFailure.CONFIG
            else -> LiveFailure.TRANSIENT
        }
    }
}

class ReconnectPolicy(
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = { Random.nextDouble() },
) {
    private var attempts = 0
    var retryAtMs: Long = 0
        private set

    fun next(failure: LiveFailure): Long? {
        if (failure != LiveFailure.TRANSIENT) return null
        val base = minOf(15_000.0, 1000.0 * 2.0.pow(attempts.coerceAtMost(4))).toLong()
        attempts++
        val delay = (base * (0.8 + random().coerceIn(0.0, 1.0) * 0.4)).toLong()
        retryAtMs = clock() + delay
        return delay
    }

    fun reset() { attempts = 0; retryAtMs = 0 }
    fun remainingSeconds(): Long = ((retryAtMs - clock()).coerceAtLeast(0) + 999) / 1000
}

class AdaptiveBitratePolicy(val target: Int, private val clock: () -> Long = System::currentTimeMillis) {
    var current: Int = target
        private set
    private val minimum = target / 2
    private var healthySince: Long? = null
    private var lastAttempt: Long? = null
    private var congestedSamples = 0

    fun resetObservations() {
        healthySince = null
        lastAttempt = null
        congestedSamples = 0
    }

    fun sample(congested: Boolean, queuedFrames: Int, newDrops: Long, apply: (Int) -> Boolean): Int {
        val now = clock()
        val pressured = congested || newDrops > 0
        congestedSamples = if (pressured) (congestedSamples + 1).coerceAtMost(2) else 0
        if (pressured || queuedFrames > 5) healthySince = null
        else if (healthySince == null) healthySince = now

        val next = when {
            congestedSamples >= 2 ->
                (current * 85L / 100).toInt().coerceAtLeast(minimum)
            healthySince?.let { now - it >= 5_000 } == true ->
                (current + target / 10).coerceAtMost(target)
            else -> current
        }
        if (next != current && lastAttempt?.let { now - it < 3_000 } != true) {
            lastAttempt = now
            if (apply(next)) current = next
        }
        return current
    }
}
