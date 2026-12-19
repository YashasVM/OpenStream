package dev.openstream.studio.irl

import android.media.MediaCodec
import dev.openstream.studio.encoder.EncodedAccessUnit

/**
 * PTS-driven, GOP-aware recording cache sitting between the hardware encoders
 * and the outbound RTMP/SRT transport.
 *
 * - Primes on real encoded **video** PTS span (>= [targetDelayMs]) with at least
 *   one video keyframe so audio callbacks alone or a stalled encoder cannot falsely prime.
 * - Buffers up to [maxBufferMs] (default 60s: e.g. 10s startup + 50s network-drop
 *   headroom) or [maxBufferBytes] (160 MiB) so brief and moderate cellular drops are
 *   absorbed at full quality without degrading the encoder.
 * - Maintains entries in monotonic `mediaPtsUs` order so audio callbacks never block
 *   older eligible video frames.
 * - Paces draining across ticks with a persistent media-time cursor and capped credit
 *   (1.00x steady-state, 1.10x catch-up when backlog > 500ms), carrying debt across
 *   large frame gaps (e.g. 15fps thermal) so the long-run rate never exceeds 1.10x.
 * - Evicts complete GOPs on overflow, aligns audio to the next IDR (including late
 *   audio callbacks), and preserves discontinuity origin across full queue clears so
 *   the live timeline stays continuous without distorting AAC timestamps.
 */
internal class LiveDelayCache(
    val targetDelayMs: Long,
    val maxBufferMs: Long = maxOf(targetDelayMs + 50_000L, 60_000L),
    val maxBufferBytes: Long = 160L * 1024 * 1024,
) {
    data class Entry(
        val unit: EncodedAccessUnit,
        val isVideo: Boolean,
        val capturedAtMs: Long,
        val clockSample: MediaClockSample,
        val mediaPtsUs: Long = unit.presentationTimeUs,
        val discontinuityUs: Long = 0L,
    )

    data class Snapshot(
        val bufferedMs: Long,
        val bufferedBytes: Long,
        val primed: Boolean,
        val droppedGops: Long,
        val backlogMs: Long = 0L,
        val hasKeyframe: Boolean = false,
        val hasEligibleMedia: Boolean = false,
        val latestVideoPtsUs: Long = Long.MIN_VALUE,
        val lastDrainedVideoPtsUs: Long = Long.MIN_VALUE,
        val maxBufferMs: Long = 0L,
        val maxBufferBytes: Long = 0L,
    )

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    private var bufferedBytes = 0L
    private var primed = targetDelayMs <= 0L
    private var droppedGops = 0L
    private var needsKeyframe = false

    // Shared monotonic PTS normalization per track (computed once per track).
    private var videoOffsetUs: Long? = null
    private var audioOffsetUs: Long? = null
    private var latestVideoPtsUs = Long.MIN_VALUE
    private var lastDrainedVideoPtsUs = Long.MIN_VALUE
    private var lastEmittedPtsUs = Long.MIN_VALUE
    private var minAudioPtsUs = Long.MIN_VALUE

    // Persistent cross-tick pacer state.
    private var pacingAnchorPtsUs = Long.MIN_VALUE
    private var mediaCreditUs = 0L
    private var lastDrainWallMs = Long.MIN_VALUE
    private var pendingDiscontinuityUs = 0L
    private var discontinuityOriginPtsUs = Long.MIN_VALUE

    fun enqueue(unit: EncodedAccessUnit, isVideo: Boolean, nowMs: Long, clockSample: MediaClockSample) {
        synchronized(lock) {
            val offset = if (isVideo) {
                videoOffsetUs ?: LiveTimeline.monotonicOffsetUs(unit.presentationTimeUs, clockSample).also { videoOffsetUs = it }
            } else {
                audioOffsetUs ?: LiveTimeline.monotonicOffsetUs(unit.presentationTimeUs, clockSample).also { audioOffsetUs = it }
            }
            val mediaPtsUs = unit.presentationTimeUs + offset
            if (!isVideo && minAudioPtsUs != Long.MIN_VALUE && mediaPtsUs < minAudioPtsUs) {
                // Reject late-arriving audio older than the last retained/trimmed IDR.
                return
            }
            if (isVideo && (latestVideoPtsUs == Long.MIN_VALUE || mediaPtsUs > latestVideoPtsUs)) {
                latestVideoPtsUs = mediaPtsUs
            }
            val entry = Entry(
                unit = unit,
                isVideo = isVideo,
                capturedAtMs = nowMs,
                clockSample = clockSample,
                mediaPtsUs = mediaPtsUs,
            )
            insertOrderedLocked(entry)
            bufferedBytes += unit.data.size
            enforceBoundsLocked()
        }
    }

    fun onTransportReconnected() {
        synchronized(lock) {
            needsKeyframe = true
            pacingAnchorPtsUs = Long.MIN_VALUE
            mediaCreditUs = 0L
            lastDrainWallMs = Long.MIN_VALUE
            pendingDiscontinuityUs = 0L
            discontinuityOriginPtsUs = Long.MIN_VALUE
            lastEmittedPtsUs = Long.MIN_VALUE
            minAudioPtsUs = Long.MIN_VALUE
        }
    }

    /** Restores a drained batch at the front of the cache if the sender was not yet ready. */
    fun requeueFront(entries: List<Entry>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            for (index in entries.indices.reversed()) {
                val entry = entries[index]
                if (entry.discontinuityUs > 0L) {
                    pendingDiscontinuityUs += entry.discontinuityUs
                }
                queue.addFirst(entry.copy(discontinuityUs = 0L))
                bufferedBytes += entry.unit.data.size
            }
            pacingAnchorPtsUs = Long.MIN_VALUE
            mediaCreditUs = 0L
            lastDrainWallMs = Long.MIN_VALUE
            lastEmittedPtsUs = Long.MIN_VALUE
        }
    }

    /**
     * Returns frames ready to be handed to the live transport.
     *
     * Uses a persistent cross-tick media-time credit bucket so draining stays strictly
     * at 1.00x in steady state and [catchupRatePercent]/100 (default 1.10x) when
     * draining excess backlog after a network dip.
     */
    fun drainReady(
        nowMs: Long,
        transportConnected: Boolean,
        transportCongested: Boolean,
        maxFrames: Int = 16,
        catchupRatePercent: Int = DEFAULT_CATCHUP_RATE_PERCENT,
        maxCreditUs: Long = MAX_MEDIA_CREDIT_US,
    ): List<Entry> {
        synchronized(lock) {
            if (!transportConnected || queue.isEmpty()) {
                lastDrainWallMs = Long.MIN_VALUE
                mediaCreditUs = 0L
                return emptyList()
            }
            val spanMs = videoSpanMsLocked()
            if (!primed) {
                if (spanMs < targetDelayMs || !hasVideoKeyframeLocked()) return emptyList()
                primed = true
            }
            if (transportCongested) {
                // Pause cleanly without accumulating burst credit during congestion.
                lastDrainWallMs = nowMs
                mediaCreditUs = 0L
                return emptyList()
            }

            if (needsKeyframe) {
                if (!trimToNextKeyframeLocked()) return emptyList()
                needsKeyframe = false
                pacingAnchorPtsUs = Long.MIN_VALUE
                mediaCreditUs = 0L
                // If an overflow clear happened on the SAME live connection, compute the
                // splice discontinuity against the preserved origin now that we have an IDR.
                if (discontinuityOriginPtsUs != Long.MIN_VALUE && queue.isNotEmpty()) {
                    val gapUs = (queue.first().mediaPtsUs - discontinuityOriginPtsUs).coerceAtLeast(0L)
                    pendingDiscontinuityUs += gapUs
                    discontinuityOriginPtsUs = Long.MIN_VALUE
                }
            }

            val elapsedWallMs = if (lastDrainWallMs == Long.MIN_VALUE) {
                DEFAULT_TICK_MS
            } else {
                (nowMs - lastDrainWallMs).coerceIn(0L, MAX_WALL_STEP_MS)
            }
            lastDrainWallMs = nowMs

            val backlogMs = (spanMs - targetDelayMs).coerceAtLeast(0L)
            val ratePercent = if (backlogMs > CATCHUP_BACKLOG_THRESHOLD_MS) {
                catchupRatePercent.coerceIn(100, MAX_CATCHUP_RATE_PERCENT)
            } else {
                100
            }
            val effectiveMaxCreditUs = maxCreditUs.coerceAtLeast(1_000L)
            val addedCreditUs = (elapsedWallMs * 1_000L * ratePercent) / 100L
            mediaCreditUs = (mediaCreditUs + addedCreditUs).coerceAtMost(effectiveMaxCreditUs)

            val releaseCutoffPtsUs = if (latestVideoPtsUs != Long.MIN_VALUE) {
                latestVideoPtsUs - targetDelayMs * 1_000L
            } else {
                return emptyList()
            }

            val result = ArrayList<Entry>(minOf(maxFrames, queue.size))
            while (result.size < maxFrames && queue.isNotEmpty()) {
                val head = queue.first()
                if (head.mediaPtsUs > releaseCutoffPtsUs) break

                if (pacingAnchorPtsUs == Long.MIN_VALUE) {
                    pacingAnchorPtsUs = head.mediaPtsUs
                } else {
                    val advanceUs = (head.mediaPtsUs - pacingAnchorPtsUs).coerceAtLeast(0L)
                    if (advanceUs > 0L) {
                        if (advanceUs <= mediaCreditUs) {
                            mediaCreditUs -= advanceUs
                            pacingAnchorPtsUs = head.mediaPtsUs
                        } else if (advanceUs > effectiveMaxCreditUs && mediaCreditUs >= effectiveMaxCreditUs) {
                            // Allow a single large-gap frame (e.g. 15fps thermal) once full credit
                            // is saved, and carry the remaining debt so long-run rate stays <= 1.10x.
                            mediaCreditUs = (mediaCreditUs - advanceUs).coerceAtLeast(-MAX_PACER_DEBT_US)
                            pacingAnchorPtsUs = head.mediaPtsUs
                        } else {
                            break
                        }
                    }
                }

                queue.removeFirst()
                bufferedBytes = (bufferedBytes - head.unit.data.size).coerceAtLeast(0L)
                if (head.isVideo) {
                    lastDrainedVideoPtsUs = head.mediaPtsUs
                }
                if (lastEmittedPtsUs == Long.MIN_VALUE || head.mediaPtsUs > lastEmittedPtsUs) {
                    lastEmittedPtsUs = head.mediaPtsUs
                }
                val emitted = if (pendingDiscontinuityUs > 0L) {
                    val gap = pendingDiscontinuityUs
                    pendingDiscontinuityUs = 0L
                    head.copy(discontinuityUs = gap)
                } else {
                    head
                }
                result.add(emitted)
            }
            return result
        }
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        val buffered = videoSpanMsLocked()
        val releaseCutoffPtsUs = if (latestVideoPtsUs != Long.MIN_VALUE) {
            latestVideoPtsUs - targetDelayMs * 1_000L
        } else {
            Long.MIN_VALUE
        }
        val hasEligible = primed &&
            releaseCutoffPtsUs != Long.MIN_VALUE &&
            queue.isNotEmpty() &&
            queue.first().mediaPtsUs <= releaseCutoffPtsUs &&
            (!needsKeyframe || hasVideoKeyframeLocked())
        Snapshot(
            bufferedMs = buffered,
            bufferedBytes = bufferedBytes,
            primed = primed,
            droppedGops = droppedGops,
            backlogMs = (buffered - targetDelayMs).coerceAtLeast(0L),
            hasKeyframe = hasVideoKeyframeLocked(),
            hasEligibleMedia = hasEligible,
            latestVideoPtsUs = latestVideoPtsUs,
            lastDrainedVideoPtsUs = lastDrainedVideoPtsUs,
            maxBufferMs = maxBufferMs,
            maxBufferBytes = maxBufferBytes,
        )
    }

    fun clear() = synchronized(lock) {
        queue.clear()
        bufferedBytes = 0L
        primed = targetDelayMs <= 0L
        needsKeyframe = false
        videoOffsetUs = null
        audioOffsetUs = null
        latestVideoPtsUs = Long.MIN_VALUE
        lastDrainedVideoPtsUs = Long.MIN_VALUE
        lastEmittedPtsUs = Long.MIN_VALUE
        minAudioPtsUs = Long.MIN_VALUE
        pacingAnchorPtsUs = Long.MIN_VALUE
        mediaCreditUs = 0L
        lastDrainWallMs = Long.MIN_VALUE
        pendingDiscontinuityUs = 0L
        discontinuityOriginPtsUs = Long.MIN_VALUE
    }

    /** Inserts [entry] keeping the deque sorted by monotonic `mediaPtsUs` (O(1) fast path). */
    private fun insertOrderedLocked(entry: Entry) {
        if (queue.isEmpty() || queue.last().mediaPtsUs <= entry.mediaPtsUs) {
            queue.addLast(entry)
            return
        }
        var index = queue.size - 1
        while (index > 0 && queue[index - 1].mediaPtsUs > entry.mediaPtsUs) {
            index--
        }
        queue.add(index, entry)
    }

    private fun videoSpanMsLocked(): Long {
        var firstVideoPts = Long.MIN_VALUE
        var lastVideoPts = Long.MIN_VALUE
        for (entry in queue) {
            if (!entry.isVideo) continue
            if (firstVideoPts == Long.MIN_VALUE) firstVideoPts = entry.mediaPtsUs
            lastVideoPts = entry.mediaPtsUs
        }
        if (firstVideoPts == Long.MIN_VALUE || lastVideoPts <= firstVideoPts) return 0L
        return (lastVideoPts - firstVideoPts) / 1_000L
    }

    private fun hasVideoKeyframeLocked(): Boolean =
        queue.any { it.isVideo && (it.unit.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 }

    private fun enforceBoundsLocked() {
        while (queue.isNotEmpty() && (videoSpanMsLocked() > maxBufferMs || bufferedBytes > maxBufferBytes)) {
            if (!dropOldestGopLocked()) {
                // No second keyframe in queue: record splice origin before clearing so the
                // replacement IDR on this connection does not jump forward in FLV timestamps.
                if (primed && discontinuityOriginPtsUs == Long.MIN_VALUE) {
                    val headPts = queue.first().mediaPtsUs
                    discontinuityOriginPtsUs = if (lastEmittedPtsUs != Long.MIN_VALUE) {
                        maxOf(headPts, lastEmittedPtsUs)
                    } else {
                        headPts
                    }
                }
                queue.clear()
                bufferedBytes = 0L
                droppedGops++
                needsKeyframe = true
                pacingAnchorPtsUs = Long.MIN_VALUE
                mediaCreditUs = 0L
                return
            }
        }
    }

    /** Drops through the next video keyframe and aligns audio so playback stays decodable and in sync. */
    private fun dropOldestGopLocked(): Boolean {
        if (queue.isEmpty()) return false
        var firstVideoPtsUs = Long.MIN_VALUE
        var nextKeyIndex = -1
        for (index in 0 until queue.size) {
            val item = queue[index]
            if (item.isVideo && firstVideoPtsUs == Long.MIN_VALUE) {
                firstVideoPtsUs = item.mediaPtsUs
            }
            if (index >= 1 && item.isVideo && (item.unit.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                nextKeyIndex = index
                break
            }
        }
        if (nextKeyIndex <= 0) return false

        val firstEvictedPtsUs = if (firstVideoPtsUs != Long.MIN_VALUE) firstVideoPtsUs else queue.first().mediaPtsUs
        val originPtsUs = if (lastEmittedPtsUs != Long.MIN_VALUE) {
            maxOf(firstEvictedPtsUs, lastEmittedPtsUs)
        } else {
            firstEvictedPtsUs
        }
        repeat(nextKeyIndex) {
            val removed = queue.removeFirst()
            bufferedBytes = (bufferedBytes - removed.unit.data.size).coerceAtLeast(0L)
        }
        val nextKeyPtsUs = queue.first().mediaPtsUs
        minAudioPtsUs = maxOf(minAudioPtsUs, nextKeyPtsUs)
        // Remove any interleaved audio older than the new keyframe so A/V stays aligned.
        dropAudioBeforeLocked(nextKeyPtsUs)
        val gapUs = (nextKeyPtsUs - originPtsUs).coerceAtLeast(0L)
        if (primed && gapUs > 0L && discontinuityOriginPtsUs == Long.MIN_VALUE) {
            pendingDiscontinuityUs += gapUs
        }
        pacingAnchorPtsUs = Long.MIN_VALUE
        droppedGops++
        return true
    }

    /** Trims leading non-keyframe frames and pre-keyframe audio; returns false if no keyframe exists. */
    private fun trimToNextKeyframeLocked(): Boolean {
        var keyIndex = -1
        for (index in 0 until queue.size) {
            val item = queue[index]
            if (item.isVideo && (item.unit.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                keyIndex = index
                break
            }
        }
        if (keyIndex < 0) {
            queue.clear()
            bufferedBytes = 0L
            return false
        }
        if (keyIndex > 0) {
            repeat(keyIndex) {
                val removed = queue.removeFirst()
                bufferedBytes = (bufferedBytes - removed.unit.data.size).coerceAtLeast(0L)
            }
        }
        val keyPtsUs = queue.first().mediaPtsUs
        minAudioPtsUs = maxOf(minAudioPtsUs, keyPtsUs)
        dropAudioBeforeLocked(keyPtsUs)
        return true
    }

    private fun dropAudioBeforeLocked(minPtsUs: Long) {
        if (queue.size <= 1) return
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (!item.isVideo && item.mediaPtsUs < minPtsUs) {
                iterator.remove()
                bufferedBytes = (bufferedBytes - item.unit.data.size).coerceAtLeast(0L)
            } else if (item.mediaPtsUs >= minPtsUs + AUDIO_ALIGNMENT_SCAN_US) {
                break
            }
        }
    }

    companion object {
        const val DEFAULT_CATCHUP_RATE_PERCENT = 110
        const val MAX_CATCHUP_RATE_PERCENT = 120
        const val MAX_MEDIA_CREDIT_US = 50_000L
        const val MAX_PACER_DEBT_US = 2_000_000L
        const val CATCHUP_BACKLOG_THRESHOLD_MS = 500L
        private const val DEFAULT_TICK_MS = 16L
        private const val MAX_WALL_STEP_MS = 50L
        private const val AUDIO_ALIGNMENT_SCAN_US = 500_000L
    }
}
