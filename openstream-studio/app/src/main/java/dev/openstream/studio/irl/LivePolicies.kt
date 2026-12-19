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

class AdaptiveBitratePolicy(
    val target: Int,
    private val minimum: Int = target / 2,
    private val sustainSamples: Int = 2,
    private val stepCooldownMs: Long = 3_000L,
    private val recoveryHoldMs: Long = 5_000L,
    private val recoveryStepPercent: Int = 10,
    private val recoveryQueueLimit: Int = 5,
    private val audioAndOverheadBps: Long = 0L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    var current: Int = target
        private set
    private var healthySince: Long? = null
    private var lastAttempt: Long? = null
    private var congestedSamples = 0

    fun resetObservations() {
        healthySince = null
        lastAttempt = null
        congestedSamples = 0
    }

    fun sample(
        congested: Boolean,
        queuedFrames: Int,
        newDrops: Long,
        measuredSentBitrate: Long = 0L,
        awaitingChangeEvidence: Boolean = false,
        urgentDownshift: Boolean = false,
        apply: (Int) -> Boolean,
    ): Int {
        val now = clock()
        val pressured = congested || newDrops > 0
        congestedSamples = if (pressured) (congestedSamples + 1).coerceAtMost(sustainSamples) else 0
        if (pressured || queuedFrames > recoveryQueueLimit) healthySince = null
        else if (healthySince == null) healthySince = now

        val shouldStepDown = (!awaitingChangeEvidence && congestedSamples >= sustainSamples) ||
            (pressured && urgentDownshift)
        val shouldRecover = !awaitingChangeEvidence && healthySince?.let { now - it >= recoveryHoldMs } == true

        val next = when {
            shouldStepDown -> {
                val stepped = (current * 85L / 100).toInt()
                val usableVideoGoodput = (measuredSentBitrate - audioAndOverheadBps).coerceAtLeast(0L)
                val guided = if (usableVideoGoodput in minimum.toLong() until current.toLong()) {
                    // Target 85% of sustained video goodput so backlog can drain cleanly without cliff-dropping.
                    val throughputTarget = (usableVideoGoodput * 85L / 100).toInt()
                    val floorPerStep = (current * 70L / 100).toInt()
                    minOf(stepped, maxOf(throughputTarget, floorPerStep))
                } else {
                    stepped
                }
                guided.coerceAtLeast(minimum)
            }
            shouldRecover ->
                (current + (target.toLong() * recoveryStepPercent / 100).toInt()).coerceAtMost(target)
            else -> current
        }
        if (next != current && lastAttempt?.let { now - it < stepCooldownMs } != true) {
            lastAttempt = now
            val previous = current
            if (apply(next)) {
                current = next
                congestedSamples = 0
                if (next < previous) healthySince = null
            }
        }
        return current
    }
}
