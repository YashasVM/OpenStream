package dev.openstream.studio.irl

import android.media.MediaCodec
import dev.openstream.studio.encoder.EncodedAccessUnit
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.PriorityQueue
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private object NativePcRelayMux {
    init {
        System.loadLibrary("openstream_irl_mux")
    }

    external fun create(): Long
    external fun destroy(handle: Long)
    external fun write(handle: Long, bytes: ByteArray, ptsUs: Long, flags: Int, audio: Boolean): ByteArray
}

/**
 * Disk-backed HTTPS segment transport targeting the self-hosted Home PC Relay (`beta-testing/pc-relay`).
 *
 * Cuts 2-second keyframe-aligned MPEG-TS segments onto [PcRelayDiskQueue] and burst-uploads
 * them over HTTPS (or Tailscale/LAN HTTP). Survives 15-60s+ cellular dead zones internally
 * without tearing down the session or degrading encoder quality.
 */
class PcRelayLiveTransport(
    private val queueDir: File,
) : LiveTransport {
    override val handlesReconnectInternally: Boolean = true

    private val captureStopped = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val connectionLock = Any()
    private val pumpLock = Any()
    private val runLock = Any()
    private val bytesAckedTotal = AtomicLong(0L)
    private val muxWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "pc-relay-mux") }
    private val uploadWorker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "pc-relay-upload") }
    private val deadlineWorker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "pc-relay-deadline") }

    @Volatile private var activeConnection: HttpURLConnection? = null
    private var scheduledPump: ScheduledFuture<*>? = null
    @Volatile private var queue: PcRelayDiskQueue? = null
    @Volatile private var segmenter: Segmenter? = null
    @Volatile private var listener: LiveTransportListener? = null
    @Volatile private var activeRunId: String? = null
    private var recoveryRunId: String? = null
    @Volatile private var activePairing: PcRelayPairing? = null
    @Volatile private var connected = false
    @Volatile private var viewerDelaySeconds = -1
    @Volatile private var viewerTargetSeconds = 45
    @Volatile private var viewerState = ""
    private var lastStatusPollNs = System.nanoTime() - STATUS_INTERVAL_NS

    private val statsLock = Any()
    private val bitrateWindow = ArrayDeque<Pair<Long, Long>>()
    private var lastSentBitrate = 0L

    override fun connect(
        publishUrl: String,
        video: LiveVideoParams,
        audio: LiveAudioParams,
        listener: LiveTransportListener,
    ) {
        if (closed.get()) return
        this.listener = listener
        val normalizedInput = try {
            PcRelayPairing.validateInput(publishUrl)
        } catch (error: Exception) {
            listener.onFailed(error.message ?: "Invalid PC Relay URL.", LiveFailure.CONFIG)
            return
        }
        val diskQueue = PcRelayDiskQueue(queueDir)
        queue = diskQueue
        segmenter = Segmenter(
            audioEnabled = audio.enabled,
            onSegment = { bytes, durationMs, captureTimeMs ->
                synchronized(runLock) {
                    val runId = activeRunId ?: return@Segmenter
                    diskQueue.append(bytes, durationMs, captureTimeMs, expectedRunId = runId)
                }
                triggerPumpNow()
            },
        )
        uploadWorker.execute {
            if (captureStopped.get() || closed.get()) return@execute
            val pairing = try {
                PcRelayPairing.resolve(normalizedInput)
            } catch (error: IllegalArgumentException) {
                listener.onFailed(error.message ?: "Invalid PC Relay URL.", LiveFailure.CONFIG)
                return@execute
            } catch (_: Exception) {
                if (!captureStopped.get()) {
                    listener.onFailed("Could not resolve PC Relay URL. Check internet and relay server.", LiveFailure.TRANSIENT)
                }
                return@execute
            }
            if (captureStopped.get()) return@execute
            val plannedRunId = UUID.randomUUID().toString()
            activePairing = pairing
            activeRunId = plannedRunId
            try {
                val path = "/start?runId=$plannedRunId"
                val response = try {
                    request(pairing, path, "POST")
                } catch (error: IOException) {
                    if (captureStopped.get()) throw error
                    request(pairing, path, "POST")
                }
                val runId = response.getString("runId")
                activeRunId = runId
                if (captureStopped.get()) return@execute
                synchronized(runLock) {
                    diskQueue.begin(pairing, runId)
                }
                connected = true
                listener.onConnected()
                schedulePump(0L)
            } catch (error: RelayRejected) {
                val failure = if (error.code == 401 || error.code == 403) LiveFailure.AUTH else LiveFailure.CONFIG
                listener.onFailed("PC Relay rejected connection (HTTP ${error.code}).", failure)
            } catch (_: Exception) {
                if (!captureStopped.get()) {
                    listener.onFailed("Could not reach Home PC Relay. Check Tailscale and relay server.", LiveFailure.TRANSIENT)
                }
            }
        }
    }

    override fun sendVideo(accessUnit: EncodedAccessUnit) {
        if (captureStopped.get()) return
        muxWorker.execute {
            if (!captureStopped.get()) segmenter?.push(accessUnit, audio = false)
        }
    }

    override fun sendAudio(accessUnit: EncodedAccessUnit) {
        if (captureStopped.get()) return
        muxWorker.execute {
            if (!captureStopped.get()) segmenter?.push(accessUnit, audio = true)
        }
    }

    override fun onNetworkChanged() {
        if (closed.get()) return
        // Immediately tear down any wedged socket on the old cellular/Wi-Fi interface
        // and retry the exact same segment on the new interface with 0ms delay.
        runCatching { activeConnection?.disconnect() }
        triggerPumpNow()
    }

    override fun stats(): LiveTransportStats {
        val nowNs = System.nanoTime()
        val totalBytes = bytesAckedTotal.get()
        // Smooth over a 4-second sliding window of acknowledged bytes so retries never
        // inflate goodput and bursty HTTP uploads display a steady sparkline.
        val bitrate = synchronized(statsLock) {
            bitrateWindow.addLast(nowNs to totalBytes)
            val cutoffNs = nowNs - 4_000_000_000L
            while (bitrateWindow.size > 2 && bitrateWindow.first().first < cutoffNs) {
                bitrateWindow.removeFirst()
            }
            val oldest = bitrateWindow.first()
            val elapsedNs = nowNs - oldest.first
            if (elapsedNs >= 500_000_000L) {
                val delta = (totalBytes - oldest.second).coerceAtLeast(0L)
                lastSentBitrate = (delta.toDouble() * 8_000_000_000.0 / elapsedNs).toLong()
            }
            lastSentBitrate
        }
        val pendingSegments = queue?.pendingCount() ?: 0
        val pendingMs = queue?.pendingDurationMs() ?: 0L
        return LiveTransportStats(
            sentBitrate = bitrate,
            queuedFrames = pendingSegments,
            droppedVideoFrames = 0L,
            // Flag congestion at 6s queued so ABR adapts before a 20s backlog builds up.
            congested = pendingMs >= 6_000L,
            pendingCacheMs = pendingMs,
            viewerDelaySeconds = viewerDelaySeconds,
            viewerTargetSeconds = viewerTargetSeconds,
            viewerState = viewerState,
        )
    }

    override fun clearCache(): Boolean {
        val pairing = activePairing ?: return false
        if (closed.get() || captureStopped.get()) return false
        return runCatching {
            val connection = URL(pairing.base + "/clear-cache").openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.useCaches = false
                connection.setRequestProperty("Authorization", "Bearer ${pairing.token}")
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(0)
                connection.outputStream.close()
                connection.responseCode in 200..299
            } finally {
                runCatching { connection.disconnect() }
            }
        }.getOrDefault(false)
    }

    private fun updatePlayerStateFromJson(response: JSONObject) {
        val player = response.optJSONObject("player") ?: return
        val delay = player.optInt("actualDelaySec", -1)
        val target = player.optInt("targetDelaySec", 45)
        val state = player.optString("state", "")
        if (delay >= 0) {
            viewerDelaySeconds = delay
            viewerTargetSeconds = target.coerceIn(5, 120)
            viewerState = state
        }
    }

    private fun pollStatus(pairing: PcRelayPairing): JSONObject? {
        val nowNs = System.nanoTime()
        if (nowNs - lastStatusPollNs < STATUS_INTERVAL_NS) return null
        lastStatusPollNs = nowNs
        return runCatching {
            val response = request(pairing, "/status", "GET")
            if (response.optString("runId") == activeRunId) {
                updatePlayerStateFromJson(response)
            }
            response
        }.getOrNull()
    }

    override fun isCongested(): Boolean = (queue?.pendingDurationMs() ?: 0L) >= 6_000L

    override fun disconnect() {
        if (!captureStopped.compareAndSet(false, true)) return
        connected = false
        synchronized(pumpLock) {
            scheduledPump?.cancel(false)
            scheduledPump = null
        }
        runCatching { activeConnection?.disconnect() }
        val diskQueue = queue
        // Flush the final segment on muxWorker, then drain + send run-scoped /end on uploadWorker.
        val flushTask = runCatching {
            muxWorker.submit {
                runCatching { segmenter?.finish() }
                runCatching { segmenter?.close() }
                segmenter = null
            }
        }.getOrNull()
        muxWorker.shutdown()
        // Hard 5s shutdown bound across any in-flight upload + drain + /end.
        val hardStop = runCatching {
            deadlineWorker.schedule({
                synchronized(connectionLock) {
                    closed.set(true)
                    runCatching { activeConnection?.disconnect() }
                }
            }, 5, TimeUnit.SECONDS)
        }.getOrNull()
        runCatching {
            uploadWorker.execute {
                runCatching { flushTask?.get(1_500L, TimeUnit.MILLISECONDS) }
                // Read activeRunId ON uploadWorker so any in-flight /start or rebase is visible.
                val myRunId = activeRunId
                if (myRunId != null && diskQueue != null) {
                    runCatching { diskQueue.finishCapture(myRunId) }
                    while (!closed.get()) {
                        val run = diskQueue.run()
                        if (run == null || run.id != myRunId) break
                        if (run.needsRebase) break
                        val chunk = diskQueue.head(myRunId) ?: break
                        val ok = runCatching {
                            val response = request(run.pairing, "/runs/${run.id}/segments/${chunk.sequence}", "PUT", chunk)
                            val nextSeq = response.optLong("nextSequence", -1L)
                            if (nextSeq <= chunk.sequence) throw IOException("Segment was not acknowledged")
                            diskQueue.acknowledge(chunk.sequence, myRunId)
                        }.isSuccess
                        if (!ok) break
                    }
                    val pairing = activePairing
                    if (!closed.get() && pairing != null) {
                        recoveryRunId?.let { runCatching { request(pairing, "/end?runId=$it", "POST") } }
                        runCatching {
                            request(pairing, "/end?runId=$myRunId", "POST")
                            diskQueue.clearFinished(myRunId)
                        }
                    }
                }
                hardStop?.cancel(false)
                closed.set(true)
                uploadWorker.shutdown()
                deadlineWorker.shutdownNow()
            }
        }.onFailure {
            hardStop?.cancel(false)
            closed.set(true)
            runCatching { activeConnection?.disconnect() }
            uploadWorker.shutdownNow()
            deadlineWorker.shutdownNow()
        }
        listener?.onDisconnected()
    }

    private fun triggerPumpNow() {
        if (!connected) return
        schedulePump(0L)
    }

    private fun schedulePump(delayMs: Long) = synchronized(pumpLock) {
        if (closed.get() || captureStopped.get() || uploadWorker.isShutdown) return@synchronized
        val pending = scheduledPump
        if (pending != null && pending.getDelay(TimeUnit.MILLISECONDS) <= delayMs) return@synchronized
        pending?.cancel(false)
        scheduledPump = runCatching {
            uploadWorker.schedule({
                synchronized(pumpLock) { scheduledPump = null }
                pump()
            }, delayMs, TimeUnit.MILLISECONDS)
        }.getOrNull()
    }

    private fun pump() {
        var nextDelayMs = 250L
        try {
            if (closed.get() || captureStopped.get() || !connected) return
            val diskQueue = queue ?: return
            val myRunId = activeRunId ?: return
            var uploaded = 0
            while (!closed.get() && !captureStopped.get() && uploaded < 12) {
                val run = diskQueue.run() ?: break
                if (run.id != myRunId) break
                if (run.needsRebase || recoveryRunId != null) {
                    val planned = recoveryRunId ?: UUID.randomUUID().toString().also { recoveryRunId = it }
                    val response = request(run.pairing, "/start?runId=$planned&previousRunId=$myRunId", "POST")
                    val newRunId = response.getString("runId")
                    synchronized(runLock) {
                        diskQueue.rebaseToNewRun(newRunId, expectedRunId = myRunId)
                        activeRunId = newRunId
                    }
                    recoveryRunId = null
                    schedulePump(0L)
                    return
                }
                val chunk = diskQueue.head(myRunId)
                if (chunk != null) {
                    val response = request(
                        pairing = run.pairing,
                        path = "/runs/${run.id}/segments/${chunk.sequence}",
                        method = "PUT",
                        chunk = chunk,
                    )
                    val nextSeq = response.optLong("nextSequence", -1L)
                    updatePlayerStateFromJson(response)
                    if (nextSeq >= chunk.sequence + 1L) {
                        bytesAckedTotal.addAndGet(chunk.file.length())
                        diskQueue.acknowledge(chunk.sequence, myRunId)
                    } else {
                        throw IOException("Unexpected relay nextSequence=$nextSeq")
                    }
                    uploaded++
                } else {
                    if (run.ended) {
                        request(run.pairing, "/end?runId=${run.id}", "POST")
                        diskQueue.clearFinished(myRunId)
                    }
                    break
                }
            }
            if (diskQueue.head(myRunId) != null) {
                nextDelayMs = 0L
            } else {
                activePairing?.let { pollStatus(it) }
            }
        } catch (error: RelayRejected) {
            if (!closed.get() && !captureStopped.get()) {
                if ((error.code == 409 || error.code == 410) && recoveryRunId == null) {
                    recoveryRunId = UUID.randomUUID().toString()
                    schedulePump(0L)
                    return
                }
                val failure = if (error.code == 401 || error.code == 403) LiveFailure.AUTH else LiveFailure.CONFIG
                listener?.onFailed("PC Relay rejected upload (HTTP ${error.code}).", failure)
            }
            return
        } catch (_: Exception) {
            // Transient cellular drop or socket cancel: retry the exact same segment shortly.
            nextDelayMs = 1_000L
            if (!captureStopped.get() && recoveryRunId == null) {
                val run = queue?.run()
                if (run != null && run.id == activeRunId) {
                    // A relay can close a rejected PUT before Android can read its HTTP status.
                    val status = pollStatus(run.pairing)
                    if (status != null && (status.optString("runId") != run.id ||
                            status.optBoolean("ended") || status.optLong("nextSequence", run.next) < run.next)
                    ) {
                        recoveryRunId = UUID.randomUUID().toString()
                        nextDelayMs = 0L
                    }
                }
            }
        }
        if (!closed.get() && !captureStopped.get()) {
            schedulePump(nextDelayMs)
        }
    }

    private class RelayRejected(val code: Int) : Exception()

    private fun request(
        pairing: PcRelayPairing,
        path: String,
        method: String,
        chunk: PcRelayDiskQueue.Chunk? = null,
    ): JSONObject {
        val connection = URL(pairing.base + path).openConnection() as HttpURLConnection
        synchronized(connectionLock) {
            if (closed.get()) {
                runCatching { connection.disconnect() }
                throw IOException("Transport closed")
            }
            activeConnection = connection
        }
        // Tight 15s hard cap per PUT so a wedged cellular socket never stalls the FIFO for 45s.
        val deadlineSeconds = if (chunk == null) 5L else 15L
        val deadline = deadlineWorker.schedule({ runCatching { connection.disconnect() } }, deadlineSeconds, TimeUnit.SECONDS)
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = if (chunk == null) 3_000 else 6_000
            connection.readTimeout = if (chunk == null) 4_000 else 12_000
            connection.useCaches = false
            connection.setRequestProperty("Authorization", "Bearer ${pairing.token}")
            connection.doOutput = method != "GET"
            var writeError: IOException? = null
            if (chunk != null) {
                connection.setRequestProperty("Content-Type", "video/mp2t")
                connection.setRequestProperty("X-Duration-Ms", chunk.durationMs.toString())
                connection.setRequestProperty("X-Capture-Time-Ms", chunk.captureTimeMs.toString())
                connection.setFixedLengthStreamingMode(chunk.file.length())
                try {
                    connection.outputStream.use { output ->
                        chunk.file.inputStream().use { input ->
                            val buf = ByteArray(65_536)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                            }
                        }
                    }
                } catch (e: IOException) {
                    // Server may return 409/4xx and close before reading the full body;
                    // still read responseCode below so 409 triggers rebase recovery!
                    writeError = e
                }
            } else if (method != "GET") {
                connection.setFixedLengthStreamingMode(0)
                try {
                    connection.outputStream.close()
                } catch (e: IOException) {
                    writeError = e
                }
            }
            val code = runCatching { connection.responseCode }.getOrElse {
                throw writeError ?: it
            }
            if (code !in 200..299) {
                if (code in 400..499 && code != 408 && code != 429) throw RelayRejected(code)
                throw IOException("Temporary relay error HTTP $code")
            }
            val body = connection.inputStream.use { it.readBytes() }.decodeToString()
            return if (body.isBlank()) JSONObject() else JSONObject(body)
        } finally {
            deadline.cancel(false)
            runCatching { connection.disconnect() }
            synchronized(connectionLock) {
                if (activeConnection === connection) activeConnection = null
            }
        }
    }

    /**
     * Interleaves video & audio access units in PTS order and emits 2-second
     * keyframe-aligned MPEG-TS segments into [onSegment].
     */
    private class Segmenter(
        private val audioEnabled: Boolean,
        private val onSegment: (bytes: ByteArray, durationMs: Long, captureTimeMs: Long) -> Unit,
    ) {
        private data class Pending(val unit: EncodedAccessUnit, val audio: Boolean, val order: Long)

        private var muxHandle = NativePcRelayMux.create()
        private var hasVideoConfig = false
        private var hasAudioConfig = !audioEnabled
        private var latestVideoPtsUs = Long.MIN_VALUE
        private var latestAudioPtsUs = Long.MIN_VALUE
        private var segmentStartPtsUs = Long.MIN_VALUE
        private var lastWrittenPtsUs = Long.MIN_VALUE
        private var segmentCaptureWallMs = 0L
        private var orderCounter = 0L
        private val segmentBuffer = ByteArrayOutputStream()
        private val pending = PriorityQueue<Pending>(compareBy<Pending> { it.unit.presentationTimeUs }.thenBy { it.order })

        fun push(unit: EncodedAccessUnit, audio: Boolean) {
            if (muxHandle == 0L || unit.encoderFailure || unit.data.isEmpty()) return
            val isConfig = (unit.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (isConfig) {
                NativePcRelayMux.write(muxHandle, unit.data, 0L, unit.flags, audio)
                if (audio) hasAudioConfig = true else hasVideoConfig = true
                return
            }
            if (audio) {
                latestAudioPtsUs = maxOf(latestAudioPtsUs, unit.presentationTimeUs)
            } else {
                latestVideoPtsUs = maxOf(latestVideoPtsUs, unit.presentationTimeUs)
            }
            pending.add(Pending(unit, audio, orderCounter++))
            drainOrdered(flushAll = false)
        }

        fun finish() {
            if (muxHandle == 0L) return
            drainOrdered(flushAll = true)
            emitCurrentSegment()
        }

        fun close() {
            val h = muxHandle
            muxHandle = 0L
            if (h != 0L) NativePcRelayMux.destroy(h)
        }

        private fun drainOrdered(flushAll: Boolean) {
            if (!hasVideoConfig || (!hasAudioConfig && !flushAll)) return
            val watermarkUs = when {
                flushAll -> Long.MAX_VALUE
                !audioEnabled -> latestVideoPtsUs
                latestVideoPtsUs == Long.MIN_VALUE || latestAudioPtsUs == Long.MIN_VALUE -> return
                else -> minOf(latestVideoPtsUs, latestAudioPtsUs)
            }
            while (pending.isNotEmpty()) {
                val head = pending.peek() ?: break
                if (head.unit.presentationTimeUs > watermarkUs) break
                pending.poll()
                writeItem(head)
            }
        }

        private fun writeItem(item: Pending) {
            val ptsUs = item.unit.presentationTimeUs
            val isVideoKey = !item.audio && (item.unit.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
            if (segmentStartPtsUs == Long.MIN_VALUE) {
                if (!isVideoKey) return
                segmentStartPtsUs = ptsUs
                segmentCaptureWallMs = System.currentTimeMillis()
            } else if (isVideoKey && ptsUs - segmentStartPtsUs >= MIN_SEGMENT_US) {
                emitCurrentSegment(endPtsUs = ptsUs)
                segmentStartPtsUs = ptsUs
                segmentCaptureWallMs = System.currentTimeMillis()
            } else if (ptsUs - segmentStartPtsUs >= MAX_SEGMENT_US) {
                // End the segment here and wait for an IDR before starting another.
                emitCurrentSegment()
                segmentStartPtsUs = Long.MIN_VALUE
                return
            }
            val tsBytes = NativePcRelayMux.write(muxHandle, item.unit.data, ptsUs, item.unit.flags, item.audio)
            if (tsBytes.isNotEmpty()) {
                segmentBuffer.write(tsBytes)
                lastWrittenPtsUs = maxOf(lastWrittenPtsUs, ptsUs)
            }
        }

        private fun emitCurrentSegment(endPtsUs: Long = lastWrittenPtsUs) {
            if (segmentStartPtsUs == Long.MIN_VALUE || segmentBuffer.size() == 0) return
            val durationMs = ((endPtsUs - segmentStartPtsUs) / 1_000L).coerceIn(200L, 6_000L)
            val bytes = segmentBuffer.toByteArray()
            segmentBuffer.reset()
            if (bytes.size >= 188 && bytes.size % 188 == 0) {
                onSegment(bytes, durationMs, segmentCaptureWallMs)
            }
        }

        companion object {
            private const val MIN_SEGMENT_US = 1_500_000L // ~2s segments (matches KEYFRAME_SECONDS = 2)
            private const val MAX_SEGMENT_US = 5_800_000L
        }
    }

    private companion object {
        const val STATUS_INTERVAL_NS = 2_500_000_000L
    }
}
