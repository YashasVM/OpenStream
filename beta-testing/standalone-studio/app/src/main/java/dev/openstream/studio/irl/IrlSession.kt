package dev.openstream.studio.irl

import android.media.MediaCodec
import dev.openstream.studio.camera.CameraLens
import dev.openstream.studio.encoder.EncodedAccessUnit
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Serial executor for session state; every state change runs on it. */
interface SessionScheduler {
    fun execute(task: () -> Unit)

    /** Runs [task] after [delayMs]; the returned function cancels it. */
    fun schedule(delayMs: Long, task: () -> Unit): () -> Unit
}

class ExecutorSessionScheduler(private val executor: ScheduledExecutorService) : SessionScheduler {
    override fun execute(task: () -> Unit) {
        runCatching { executor.execute(task) }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
        val future = runCatching { executor.schedule(task, delayMs, TimeUnit.MILLISECONDS) }.getOrNull()
        return { future?.cancel(false) }
    }
}

/**
 * Capture + encoders feeding a session. Encoders keep running across transport
 * reconnects so a new connection only needs cached config and a fresh keyframe.
 */
interface IrlMediaPipeline {
    /**
     * Starts capture and encoding. Returns the audio parameters actually in use,
     * or null when audio is unavailable (e.g. microphone permission missing).
     * Throws when video cannot start.
     */
    fun start(
        video: LiveVideoParams,
        audio: LiveAudioParams,
        onVideo: (EncodedAccessUnit) -> Unit,
        onAudio: (EncodedAccessUnit) -> Unit,
    ): LiveAudioParams?

    fun stop()
    fun setVideoBitrate(bitrate: Int): Boolean
    fun requestKeyframe()
    fun setMuted(muted: Boolean)
}

/**
 * IRL publishing state machine: Idle -> Connecting -> Live <-> Reconnecting,
 * ending in Idle (user stop) or Error (auth/config/local failure).
 *
 * Every [start] is a run with its own id. [onRunEnded] fires once when a run
 * ends (stop or terminal error), after its final HUD; a run replaced by a newer
 * [start] never ends on its own and publishes no Idle in between. Lifecycle
 * owners (the foreground service) must key on these events, not on HUD status.
 *
 * Each transport instance gets a generation; callbacks from an older generation
 * are ignored, so a late failure from a replaced connection cannot tear down the
 * current one. Media is forwarded on encoder threads directly to the current
 * live transport, rebased onto that connection's [LiveTimeline]; everything else
 * is serialized on [scheduler].
 */
class IrlSession(
    private val transportFactory: (LiveSettings) -> LiveTransport,
    private val media: IrlMediaPipeline,
    private val scheduler: SessionScheduler,
    private val clock: () -> Long,
    private val mediaClock: () -> MediaClockSample,
    private val onHud: (LiveHud) -> Unit,
    private val onRunEnded: (run: Long) -> Unit = {},
    private val cameraMetrics: () -> Pair<Int, Int> = { 0 to 0 },
    random: () -> Double = { kotlin.random.Random.nextDouble() },
) {
    private val reconnect = ReconnectPolicy(clock, random)

    private val runs = AtomicLong()

    // Session-thread state.
    private var run = NO_RUN
    private var settings: LiveSettings? = null
    private var publishUrl: String? = null
    private var videoParams: LiveVideoParams? = null
    private var audioParams: LiveAudioParams = LiveAudioParams()
    private var transport: LiveTransport? = null
    private var generation = 0L
    private var bitrate: AdaptiveBitratePolicy? = null
    private var appliedBitrate = 0
    private var lastDropped = 0L
    private var liveSinceMs: Long? = null
    private var cancelRetry: (() -> Unit)? = null
    private var cancelConnectTimeout: (() -> Unit)? = null
    private var cancelTick: (() -> Unit)? = null
    private var cancelDrain: (() -> Unit)? = null
    private var deferredConnect = false
    private var deferredConnectDeadlineMs = 0L
    @Volatile private var delayCache: LiveDelayCache? = null
    private var lastCacheBacklogMs = 0L
    private var pendingBitrateChangePtsUs: Long? = null
    private var pendingBitrateReachedAtMs: Long? = null
    private var stalledTicks = 0
    private var lastFrameCount = 0L
    private var lastTickMs = 0L
    private var networkKnown = false
    private var networkId: Long? = null
    private var lastNetworkId: Long? = null
    private var hud = LiveHud()
    // Config units already handed to the current transport (identity compared).
    private var sentVideoConfig: EncodedAccessUnit? = null
    private var sentAudioConfig: EncodedAccessUnit? = null

    // Shared with encoder threads. Transport and timeline swap together.
    private class LiveLink(val transport: LiveTransport, val timeline: LiveTimeline)
    @Volatile private var link: LiveLink? = null
    private val liveTransport: LiveTransport? get() = link?.transport
    @Volatile private var videoConfig: EncodedAccessUnit? = null
    @Volatile private var audioConfig: EncodedAccessUnit? = null
    @Volatile private var mediaGeneration = 0L
    private val videoFrames = AtomicLong()

    private val active: Boolean
        get() = settings != null

    /** Starts a new run, replacing any active one; returns the run id passed to [onRunEnded]. */
    fun start(settings: LiveSettings): Long {
        val next = runs.incrementAndGet()
        scheduler.execute { startOnSession(settings, next) }
        return next
    }

    fun stop() = scheduler.execute { end(LiveStatus.Idle) }

    fun clearCache(onResult: (Boolean) -> Unit = {}) {
        val current = liveTransport ?: transport
        if (current == null) {
            onResult(false)
            return
        }
        Thread({
            val ok = runCatching { current.clearCache() }.getOrDefault(false)
            onResult(ok)
        }, "irl-clear-cache").start()
    }

    fun setMuted(muted: Boolean) = scheduler.execute {
        media.setMuted(muted)
        publish(hud.copy(muted = muted))
    }

    fun setLens(lens: CameraLens?) = scheduler.execute { publish(hud.copy(lens = lens)) }

    fun setThermalWarning(warning: Boolean) = scheduler.execute {
        if (hud.thermalWarning != warning) publish(hud.copy(thermalWarning = warning))
    }

    /**
     * Default network changed. [id] identifies the network (null: none). A new
     * network resets backoff and reconnects at once: the old socket is usually
     * bound to an interface that is going away.
     */
    fun onNetworkChanged(id: Long?, label: String) = scheduler.execute {
        val previous = networkId
        val wasKnown = networkKnown
        networkKnown = true
        networkId = id
        if (hud.network != label) publish(hud.copy(network = label))
        if (id == null || !wasKnown || !active) {
            if (id != null) lastNetworkId = id
            return@execute
        }
        val switched = id != lastNetworkId
        lastNetworkId = id
        val currentTransport = transport
        if (currentTransport?.handlesReconnectInternally == true && hud.status is LiveStatus.Live) {
            if (switched || previous == null) currentTransport.onNetworkChanged()
            return@execute
        }
        when (hud.status) {
            is LiveStatus.Live -> if (switched) reconnectNow("Network changed")
            is LiveStatus.Connecting, is LiveStatus.Reconnecting ->
                if (!deferredConnect && (switched || previous == null)) reconnectNow("Network changed")
            else -> Unit
        }
    }

    private fun startOnSession(next: LiveSettings, nextRun: Long) {
        // A replaced run is superseded, not ended: no Idle HUD or end event in between.
        teardown()
        run = nextRun
        val url = try {
            next.publishUrl()
        } catch (error: IllegalArgumentException) {
            end(LiveStatus.Error(error.message ?: "Invalid stream settings."))
            return
        }
        val quality = next.quality
        val isPcRelay = next.platform == LivePlatform.PC_RELAY
        // PC Relay uses its own durable on-disk segment queue + 45s Home PC playout buffer,
        // so skip the in-RAM LiveDelayCache and enable VBR for higher detail per megabit.
        val cacheSeconds = if (isPcRelay) 0 else next.normalizedCacheSeconds
        val video = LiveVideoParams(
            width = quality.width,
            height = quality.height,
            fps = quality.fps,
            bitrate = quality.bitrate(next.platform),
            keyframeIntervalSeconds = KEYFRAME_SECONDS,
            highQualityMode = cacheSeconds > 0 || isPcRelay,
            preferVbr = next.preferVbr || isPcRelay,
        )
        val requestedAudio = LiveAudioParams(sampleRate = 48_000, channelCount = 2, bitrate = 192_000)
        // Connecting replaces the previous status before media starts, so no
        // HUD of this run ever carries the old Idle/Error.
        publish(
            hud.copy(
                status = LiveStatus.Connecting,
                targetBitrate = video.bitrate,
                currentBitrate = video.bitrate,
                sentBitrate = 0,
                fps = 0,
                height = video.height,
                targetFps = video.fps,
                droppedFrames = 0,
                queuedFrames = 0,
                congested = false,
                droppedThisSample = 0,
                statsSampled = false,
                cacheTargetSeconds = cacheSeconds,
                cacheBufferedMs = 0,
                cacheBufferedBytes = 0,
                cacheDroppedGops = 0,
                cachePrimed = cacheSeconds == 0,
            ),
        )
        val mediaGen = ++mediaGeneration
        videoConfig = null
        audioConfig = null
        videoFrames.set(0)
        delayCache = if (cacheSeconds > 0) LiveDelayCache(targetDelayMs = cacheSeconds * 1_000L) else null
        val audio = try {
            media.start(
                video,
                requestedAudio,
                onVideo = { onVideoUnit(mediaGen, it) },
                onAudio = { onAudioUnit(mediaGen, it) },
            )
        } catch (_: Exception) {
            mediaGeneration++
            delayCache = null
            runCatching { media.stop() }
            // Fixed text: HUD errors are shown on screen and must never echo free-form exception text.
            end(LiveStatus.Error(START_FAILED))
            return
        }
        settings = next
        publishUrl = url
        videoParams = video
        audioParams = audio ?: requestedAudio.copy(enabled = false)
        // Cache mode uses delay-aware ABR: absorbs brief cellular dips at full bitrate
        // inside the 60s outage cache, steps down only on sustained deficit or near-overflow,
        // waits for the new bitrate to exit the cache before cutting again, and recovers smoothly.
        val mobileFloor = minOf(video.bitrate / 2, maxOf(1_500_000, video.bitrate / 6))
        val lowWatermark = rtmpQueueLowWatermark(rtmpQueueThreshold(video.fps, audioParams))
        val audioAndOverhead = (if (audioParams.enabled) audioParams.bitrate.toLong() else 0L) + 100_000L
        bitrate = if (cacheSeconds > 0) {
            AdaptiveBitratePolicy(
                target = video.bitrate,
                minimum = mobileFloor,
                sustainSamples = 12,
                stepCooldownMs = 6_000L,
                recoveryHoldMs = 15_000L,
                recoveryStepPercent = 10,
                recoveryQueueLimit = lowWatermark,
                audioAndOverheadBps = audioAndOverhead,
                clock = clock,
            )
        } else {
            AdaptiveBitratePolicy(
                target = video.bitrate,
                minimum = mobileFloor,
                recoveryStepPercent = 15,
                recoveryQueueLimit = lowWatermark,
                audioAndOverheadBps = audioAndOverhead,
                clock = clock,
            )
        }
        appliedBitrate = video.bitrate
        liveSinceMs = null
        reconnect.reset()
        lastNetworkId = networkId
        lastFrameCount = 0
        lastTickMs = clock()
        lastCacheBacklogMs = 0L
        pendingBitrateChangePtsUs = null
        pendingBitrateReachedAtMs = null
        stalledTicks = 0
        if (delayCache != null) {
            // Defer opening RTMP/SRT until the cache is ~2s away from primed so ingests
            // (YouTube/Twitch) never disconnect an idle publisher during a 10–20s fill.
            deferredConnect = true
            deferredConnectDeadlineMs = clock() + cacheSeconds * 1_000L + 5_000L
            scheduleDrain()
        } else {
            deferredConnect = false
            deferredConnectDeadlineMs = 0L
            connect()
        }
        scheduleTick()
    }

    /** Tears down, publishes the final [status] and reports the end of the active run. */
    private fun end(status: LiveStatus) {
        teardown()
        publish(hud.withoutTransportStats(status).copy(fps = 0))
        val ended = run
        run = NO_RUN
        if (ended != NO_RUN) onRunEnded(ended)
    }

    private fun teardown() {
        cancelRetry?.invoke(); cancelRetry = null
        cancelConnectTimeout?.invoke(); cancelConnectTimeout = null
        cancelTick?.invoke(); cancelTick = null
        cancelDrain?.invoke(); cancelDrain = null
        deferredConnect = false
        dropTransport()
        if (active) {
            mediaGeneration++
            runCatching { media.stop() }
        }
        delayCache?.clear()
        delayCache = null
        lastCacheBacklogMs = 0L
        pendingBitrateChangePtsUs = null
        pendingBitrateReachedAtMs = null
        stalledTicks = 0
        settings = null
        publishUrl = null
        videoParams = null
        bitrate = null
        liveSinceMs = null
        videoConfig = null
        audioConfig = null
    }

    private fun connect() {
        val url = publishUrl ?: return
        val video = videoParams?.copy(bitrate = appliedBitrate) ?: return
        val current = settings ?: return
        cancelRetry?.invoke(); cancelRetry = null
        dropTransport()
        val gen = ++generation
        val next = try {
            transportFactory(current)
        } catch (error: Exception) {
            fail(LiveFailure.CONFIG)
            return
        }
        transport = next
        sentVideoConfig = null
        sentAudioConfig = null
        lastDropped = 0
        val status = hud.status
        publish(hud.copy(status = if (status is LiveStatus.Reconnecting) status.copy(retryInSeconds = 0) else LiveStatus.Connecting))
        cancelConnectTimeout = scheduler.schedule(CONNECT_TIMEOUT_MS) {
            if (gen == generation && liveTransport == null) onTransportFailed(gen, LiveFailure.TRANSIENT)
        }
        val listener = object : LiveTransportListener {
            override fun onConnected() = scheduler.execute { onTransportConnected(gen) }
            override fun onFailed(reason: String, failure: LiveFailure) =
                scheduler.execute { onTransportFailed(gen, failure) }
            override fun onDisconnected() = Unit
        }
        try {
            next.connect(url, video, audioParams, listener)
        } catch (error: Exception) {
            onTransportFailed(gen, FailureClassifier.classify(error.message.orEmpty()))
            return
        }
        // RTMP needs codec info before its publish handshake completes; config
        // arriving later is delivered by deliverConfig().
        deliverConfig(next)
    }

    private fun onTransportConnected(gen: Long) {
        if (gen != generation || !active) return
        val connected = transport ?: return
        cancelConnectTimeout?.invoke(); cancelConnectTimeout = null
        reconnect.reset()
        bitrate?.resetObservations()
        pendingBitrateChangePtsUs = null
        pendingBitrateReachedAtMs = null
        stalledTicks = 0
        // Transports may drop units sent before they connect (SRT), so replay.
        replayConfig(connected)
        // Every connection starts its own timeline at the next keyframe.
        val cache = delayCache
        cache?.onTransportReconnected()
        link = LiveLink(connected, LiveTimeline(mediaClock))
        // Only request a fresh encoder keyframe if there is no cache or no cached IDR ready.
        if (cache == null || !cache.snapshot().hasKeyframe) {
            media.requestKeyframe()
        }
        val started = liveSinceMs ?: clock().also { liveSinceMs = it }
        publish(hud.copy(status = LiveStatus.Live(started)))
    }

    private fun onTransportFailed(gen: Long, failure: LiveFailure) {
        if (gen != generation || !active) return
        val delay = reconnect.next(failure) ?: return fail(failure)
        dropTransport()
        val label = if (hud.status is LiveStatus.Live) "Connection lost" else "Connection failed"
        val reason = if (networkKnown && networkId == null) "No network" else label
        publish(hud.withoutTransportStats(LiveStatus.Reconnecting(reconnect.remainingSeconds(), reason)))
        cancelRetry = scheduler.schedule(delay) {
            cancelRetry = null
            if (active && hud.status is LiveStatus.Reconnecting) connect()
        }
    }

    private fun fail(failure: LiveFailure) {
        // Server reasons can echo credentials; show only a classified message.
        val message = when (failure) {
            LiveFailure.AUTH -> "Stream key rejected. Check your key and try again."
            LiveFailure.CONFIG -> "Server settings rejected. Check the server URL."
            LiveFailure.TRANSIENT -> "Connection failed."
        }
        end(LiveStatus.Error(message))
    }

    private fun reconnectNow(reason: String) {
        reconnect.reset()
        dropTransport()
        publish(hud.withoutTransportStats(LiveStatus.Reconnecting(0, reason)))
        connect()
    }

    private fun dropTransport() {
        cancelConnectTimeout?.invoke(); cancelConnectTimeout = null
        stalledTicks = 0
        link = null
        val old = transport ?: return
        transport = null
        generation++
        runCatching { old.disconnect() }
    }

    private fun replayConfig(target: LiveTransport) {
        sentVideoConfig = null
        sentAudioConfig = null
        deliverConfig(target)
    }

    /** Sends cached config units [target] has not received yet; idempotent per unit. */
    private fun deliverConfig(target: LiveTransport) {
        val video = videoConfig
        if (video != null && video !== sentVideoConfig) {
            sentVideoConfig = video
            runCatching { target.sendVideo(video) }
        }
        val audio = audioConfig
        if (audio != null && audio !== sentAudioConfig) {
            sentAudioConfig = audio
            runCatching { target.sendAudio(audio) }
        }
    }

    /**
     * Config from encoder threads goes through the session so a pending
     * transport gets it too: RTMP cannot finish connecting without SPS/PPS.
     */
    private fun onConfigUnit(mediaGen: Long) = scheduler.execute {
        if (mediaGen != mediaGeneration || !active) return@execute
        transport?.let(::deliverConfig)
    }

    private fun onVideoUnit(mediaGen: Long, unit: EncodedAccessUnit) {
        if (mediaGen != mediaGeneration) return
        if (unit.encoderFailure) {
            scheduler.execute { if (mediaGen == mediaGeneration && active) end(LiveStatus.Error("Video encoder failed.")) }
            return
        }
        if (unit.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            videoConfig = unit
            onConfigUnit(mediaGen)
            return
        }
        videoFrames.incrementAndGet()
        val cache = delayCache
        if (cache != null) {
            cache.enqueue(unit, isVideo = true, nowMs = clock(), clockSample = mediaClock())
            return
        }
        val target = link ?: return
        val keyframe = unit.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (!target.timeline.started) {
            if (!keyframe) return
            if (!target.transport.trySendVideo(unit.copy(presentationTimeUs = 0L))) return
            target.timeline.video(unit.presentationTimeUs, keyframe = true)
            return
        }
        val pts = target.timeline.video(unit.presentationTimeUs, keyframe) ?: return
        target.transport.sendVideo(unit.copy(presentationTimeUs = pts))
    }

    private fun onAudioUnit(mediaGen: Long, unit: EncodedAccessUnit) {
        if (mediaGen != mediaGeneration) return
        if (unit.encoderFailure) {
            scheduler.execute { if (mediaGen == mediaGeneration && active) end(LiveStatus.Error("Microphone or audio encoder failed.")) }
            return
        }
        if (unit.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            audioConfig = unit
            onConfigUnit(mediaGen)
            return
        }
        val cache = delayCache
        if (cache != null) {
            cache.enqueue(unit, isVideo = false, nowMs = clock(), clockSample = mediaClock())
            return
        }
        val target = link ?: return
        val pts = target.timeline.audio(unit.presentationTimeUs) ?: return
        target.transport.sendAudio(unit.copy(presentationTimeUs = pts))
    }

    private fun scheduleDrain() {
        cancelDrain = scheduler.schedule(DRAIN_MS) {
            cancelDrain = null
            if (!active || delayCache == null) return@schedule
            drainCache()
            scheduleDrain()
        }
    }

    private fun drainCache() {
        val cache = delayCache ?: return
        val now = clock()
        if (deferredConnect) {
            val connectLeadMs = (cache.targetDelayMs - CONNECT_LEAD_MS).coerceAtLeast(0L)
            if (cache.snapshot().bufferedMs >= connectLeadMs || now >= deferredConnectDeadlineMs) {
                deferredConnect = false
                connect()
            }
            return
        }
        val target = link ?: return
        val congested = runCatching { target.transport.isCongested() }.getOrDefault(false)
        val ready = cache.drainReady(
            nowMs = now,
            transportConnected = true,
            transportCongested = congested,
            maxFrames = 16,
        )
        for (index in ready.indices) {
            val entry = ready[index]
            if (entry.isVideo) {
                val keyframe = entry.unit.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (!target.timeline.started) {
                    if (!keyframe) continue
                    // Confirm the sender actually accepted the opening IDR before committing
                    // the timeline (RootEncoder starts its sender right after onConnectionSuccess).
                    if (!target.transport.trySendVideo(entry.unit.copy(presentationTimeUs = 0L))) {
                        cache.requeueFront(ready.subList(index, ready.size))
                        return
                    }
                    target.timeline.video(entry.unit.presentationTimeUs, keyframe = true, entry.clockSample)
                    continue
                }
                if (entry.discontinuityUs > 0L) {
                    target.timeline.adjustForDiscontinuity(entry.discontinuityUs)
                }
                val pts = target.timeline.video(entry.unit.presentationTimeUs, keyframe, entry.clockSample) ?: continue
                target.transport.sendVideo(entry.unit.copy(presentationTimeUs = pts))
            } else {
                if (entry.discontinuityUs > 0L) {
                    target.timeline.adjustForDiscontinuity(entry.discontinuityUs)
                }
                val pts = target.timeline.audio(entry.unit.presentationTimeUs, entry.clockSample) ?: continue
                target.transport.sendAudio(entry.unit.copy(presentationTimeUs = pts))
            }
        }
    }

    private fun scheduleTick() {
        cancelTick = scheduler.schedule(TICK_MS) {
            cancelTick = null
            if (!active) return@schedule
            tick()
            scheduleTick()
        }
    }

    private fun tick() {
        val now = clock()
        val frames = videoFrames.get()
        val elapsed = (now - lastTickMs).coerceAtLeast(1)
        val fps = ((frames - lastFrameCount) * 1000 / elapsed).toInt()
        lastFrameCount = frames
        lastTickMs = now
        val (camFrames, camHeight) = runCatching { cameraMetrics() }.getOrDefault(0 to 0)
        val camFps = (camFrames * 1000L / elapsed).toInt()
        var next = hud.copy(
            fps = fps,
            cameraFps = camFps,
            cameraHeight = if (camHeight > 0) camHeight else hud.cameraHeight,
        )
        val cacheSnap = delayCache?.snapshot()
        val live = liveTransport
        if (live != null && hud.status is LiveStatus.Live) {
            val stats = runCatching { live.stats() }.getOrNull()
            if (stats != null) {
                val newDrops = (stats.droppedVideoFrames - lastDropped).coerceAtLeast(0)
                lastDropped = stats.droppedVideoFrames
                val backlogMs = cacheSnap?.backlogMs ?: 0L
                val cacheGrowing = cacheSnap != null && cacheSnap.primed &&
                    backlogMs >= 5_000L && backlogMs > lastCacheBacklogMs + 200L
                val nearTimeOverflow = cacheSnap != null && cacheSnap.maxBufferMs > 0L &&
                    (cacheSnap.maxBufferMs - cacheSnap.bufferedMs) <= 10_000L
                val nearByteOverflow = cacheSnap != null && cacheSnap.maxBufferBytes > 0L &&
                    cacheSnap.bufferedBytes >= (cacheSnap.maxBufferBytes * 85L) / 100L
                val nearOverflow = cacheSnap != null && cacheSnap.primed &&
                    (nearTimeOverflow || nearByteOverflow) &&
                    stats.sentBitrate > 0L
                lastCacheBacklogMs = backlogMs

                // Wait until a previous bitrate change exits the delay cache + 3s of fresh
                // measurements before allowing another ABR step, preventing lag-induced death spirals.
                val pendingPts = pendingBitrateChangePtsUs
                if (pendingPts != null && cacheSnap != null) {
                    if (cacheSnap.lastDrainedVideoPtsUs >= pendingPts) {
                        val reachedAt = pendingBitrateReachedAtMs ?: now.also { pendingBitrateReachedAtMs = it }
                        if (now - reachedAt >= ABR_EVIDENCE_SETTLE_MS) {
                            pendingBitrateChangePtsUs = null
                            pendingBitrateReachedAtMs = null
                        }
                    }
                } else if (cacheSnap == null) {
                    pendingBitrateChangePtsUs = null
                    pendingBitrateReachedAtMs = null
                }

                // Silent cellular TCP blackhole watchdog: if zero bytes leave the socket while
                // eligible media is waiting for STALL_RECONNECT_TICKS consecutive seconds,
                // reconnect now instead of hanging on Android's 60-120s TCP timeout.
                // Self-healing transports (PC Relay DiskQueue) manage retries internally.
                if (!live.handlesReconnectInternally) {
                    val eligibleWaiting = stats.queuedFrames > 0 || (cacheSnap?.hasEligibleMedia == true)
                    val stalled = stats.sentBitrate == 0L && eligibleWaiting
                    stalledTicks = if (stalled) stalledTicks + 1 else 0
                    if (stalledTicks >= STALL_RECONNECT_TICKS) {
                        reconnectNow("Upload stalled")
                        return
                    }
                } else {
                    stalledTicks = 0
                }

                val abrCongested = if (cacheSnap != null) {
                    (stats.congested && backlogMs >= 3_000L) || cacheGrowing || nearOverflow
                } else {
                    stats.congested
                }
                bitrate?.let { policy ->
                    appliedBitrate = policy.sample(
                        congested = abrCongested,
                        queuedFrames = stats.queuedFrames,
                        newDrops = newDrops,
                        measuredSentBitrate = stats.sentBitrate,
                        awaitingChangeEvidence = pendingBitrateChangePtsUs != null,
                        urgentDownshift = nearOverflow,
                    ) { nextRate ->
                        val ok = media.setVideoBitrate(nextRate)
                        if (ok && cacheSnap != null && cacheSnap.latestVideoPtsUs != Long.MIN_VALUE) {
                            pendingBitrateChangePtsUs = cacheSnap.latestVideoPtsUs
                            pendingBitrateReachedAtMs = null
                        }
                        ok
                    }
                }
                next = next.copy(
                    sentBitrate = stats.sentBitrate,
                    queuedFrames = stats.queuedFrames,
                    congested = stats.congested || cacheGrowing || nearOverflow,
                    droppedThisSample = newDrops,
                    statsSampled = true,
                    droppedFrames = next.droppedFrames + newDrops,
                    currentBitrate = appliedBitrate,
                )
            } else {
                next = next.withoutTransportStats()
                bitrate?.resetObservations()
                stalledTicks = 0
            }
        } else {
            next = next.withoutTransportStats()
            stalledTicks = 0
        }
        val status = next.status
        if (status is LiveStatus.Reconnecting && cancelRetry != null) {
            next = next.copy(status = status.copy(retryInSeconds = reconnect.remainingSeconds()))
        }
        if (cacheSnap != null) {
            next = next.copy(
                cacheBufferedMs = cacheSnap.bufferedMs,
                cacheBufferedBytes = cacheSnap.bufferedBytes,
                cacheDroppedGops = cacheSnap.droppedGops,
                cachePrimed = cacheSnap.primed,
            )
        } else if (live?.handlesReconnectInternally == true && hud.status is LiveStatus.Live) {
            val stats = runCatching { live.stats() }.getOrNull()
            next = next.copy(
                cacheTargetSeconds = stats?.viewerTargetSeconds ?: 45,
                cacheBufferedMs = stats?.pendingCacheMs ?: 0L,
                cachePrimed = true,
                viewerDelaySeconds = stats?.viewerDelaySeconds ?: -1,
                viewerTargetSeconds = stats?.viewerTargetSeconds ?: 45,
                viewerState = stats?.viewerState ?: "",
            )
        }
        publish(next)
    }

    private fun LiveHud.withoutTransportStats(status: LiveStatus = this.status) = copy(
        status = status, sentBitrate = 0, queuedFrames = 0, congested = false,
        droppedThisSample = 0, statsSampled = false,
    )

    private fun publish(next: LiveHud) {
        hud = next
        onHud(next)
    }

    companion object {
        const val NO_RUN = 0L
        const val KEYFRAME_SECONDS = 2
        const val TICK_MS = 1000L
        const val DRAIN_MS = 16L
        const val CONNECT_LEAD_MS = 2_000L
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val STALL_RECONNECT_TICKS = 8
        const val ABR_EVIDENCE_SETTLE_MS = 3_000L
        const val START_FAILED = "Could not start the camera or encoder."
    }
}
