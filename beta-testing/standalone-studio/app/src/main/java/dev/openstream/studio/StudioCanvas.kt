package dev.openstream.studio

import android.content.Context
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.view.Surface
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.max

internal class StudioCanvas(context: Context, private val report: (String) -> Unit) {
    private val thread = HandlerThread("Studio GPU").apply { start() }
    private val handler = Handler(thread.looper)
    private val manager = context.getSystemService(CameraManager::class.java)
    private val decoder = StingerDecoder(context)
    private var gl: StudioGl? = null
    private var cameras: StudioCameras? = null
    private var rebuilding = false
    private var closed = false
    private var selectedLens: StudioLensOption? = null
    private var torchRequested = false
    private var policy = ThermalPolicy.at(PowerManager.THERMAL_STATUS_NONE)
    private var thermalLevel = PowerManager.THERMAL_STATUS_NONE
    private var pendingCoolDown: Runnable? = null
    private var lastPreviewSwapNs = 0L
    private var previewing = false
    private var previewWindow: Surface? = null
    private var encoderWindow: Surface? = null
    private var redraw = true
    private var nextWindowRetryNs = 0L
    private var previewMuted = false
    private var encoding = false
    private var streamFps = 30
    private var streamHeight = STUDIO_HEIGHT
    private var mirror = false
    private var rotation = Surface.ROTATION_90
    private var scene = Scene.Main
    private var displayedScene = scene
    private var concurrentFailure = false
    private var concurrentPrimaryLimit = STUDIO_HEIGHT
    private val layouts = Scene.entries.associateWith(::starterScene).toMutableMap()
    private var animation: Animation? = null
    private var chat: ChatOverlayRenderer? = null
    private var chatPlacement: SourceRect? = null
    private var chatSlot: BitmapOverlaySlot? = null
    private var effective = starterScene(scene)
    @Volatile var editable = effective
        private set
    @Volatile var backLenses: List<StudioLensOption> = emptyList()
        private set
    @Volatile var currentZoom: Float = 1f
        private set
    @Volatile var zoomRange: ClosedFloatingPointRange<Float> = 1f..4f
        private set
    @Volatile var supportsNative1080p60: Boolean = false
        private set

    fun drainCapturedFrames(): Int = cameras?.drainCapturedFrames() ?: 0
    fun activeCaptureSize(): FrameSize? = cameras?.activeCaptureSize

    private data class Animation(
        val from: List<Source>,
        val effect: Effect,
        val stinger: Stinger?,
        val deadline: Long,
        var start: Long,
        var moved: List<Source> = from,
    )

    private fun ensureGl(): StudioGl = gl ?: StudioGl(handler).also { engine ->
        gl = engine
        cameras = StudioCameras(manager, handler,
            mapOf(SourceId.Back to engine.back, SourceId.Front to engine.front), engine::cameraSurface, report) { failedPrimaryHeight ->
            if (scene.dual) {
                if (failedPrimaryHeight > 720) {
                    concurrentPrimaryLimit = 720
                    report("Retrying dual cameras with 720p primary capture.")
                } else {
                    concurrentFailure = true
                    report("Could not start both cameras. Continuing with a single camera.")
                }
                updateSources()
            }
        }.also { cam ->
            selectedLens?.let(cam::selectBackLens)
            cam.setZoom(currentZoom)
            cam.setTorch(torchRequested)
            backLenses = cam.backLenses
            zoomRange = cam.zoomRangeFor(SourceId.Back)
            supportsNative1080p60 = cam.supportsNative1080p60()
        }
    }

    fun preview(surface: Surface?, displayRotation: Int) {
        handler.post {
            safely {
                rotation = displayRotation
                val previous = previewWindow
                previewWindow = surface?.takeIf { it.isValid }
                previewing = previewWindow != null
                if (previewing && !rebuilding && !closed) {
                    val engine = ensureGl()
                    if (previous !== previewWindow || !engine.hasPreview) engine.preview(previewWindow, mirror, rotation)
                    else engine.rotate(rotation)
                } else gl?.preview(null, mirror, rotation)
                redraw = true
                nextWindowRetryNs = 0L
                updateSources()
                schedule()
            }
        }
    }

    fun rotate(displayRotation: Int) {
        handler.post {
            rotation = displayRotation
            gl?.rotate(rotation)
            redraw = true
        }
    }

    fun mirror(value: Boolean) { handler.post { mirror = value; gl?.mirror(value); redraw = true } }

    /** Pauses GPU preview blits while keeping the stream encoder running at full quality (Cool/Pocket Mode). */
    fun setPreviewMuted(muted: Boolean) {
        handler.post {
            previewMuted = muted
            lastPreviewSwapNs = 0L
            redraw = true
        }
    }

    fun encoder(surface: Surface?, fps: Int = 30, height: Int = STUDIO_HEIGHT) {
        // Attach/detach before the session thread starts using or releases the codec surface.
        val task = FutureTask {
            if (!rebuilding && !closed) {
                if (surface == null) gl?.encode(null) else ensureGl().encode(surface)
            }
            encoderWindow = surface
            encoding = surface != null
            streamFps = fps
            streamHeight = if (surface != null) height else STUDIO_HEIGHT
            updateSources()
            schedule()
        }
        check(handler.post(task))
        try {
            task.get(5, TimeUnit.SECONDS)
        } catch (error: TimeoutException) {
            task.cancel(false)
            throw error
        }
    }

    fun thermal(status: Int) {
        handler.post {
            pendingCoolDown?.let { handler.removeCallbacks(it) }
            pendingCoolDown = null
            if (status >= thermalLevel) {
                applyThermalLevel(status)
            } else {
                // Recovery dwell (20s hysteresis) prevents reopening cameras on brief cooling dips.
                val cool = Runnable {
                    pendingCoolDown = null
                    applyThermalLevel(status)
                }
                pendingCoolDown = cool
                handler.postDelayed(cool, THERMAL_RECOVERY_DWELL_MS)
            }
        }
    }

    private fun applyThermalLevel(status: Int) {
        thermalLevel = status
        policy = ThermalPolicy.at(status)
        if (policy.warning) report("Device is warm. Throttling preview and reducing thermal load.")
        else report("")
        updateSources()
    }

    fun chat(renderer: ChatOverlayRenderer?) {
        handler.post {
            chat = renderer
            chatPlacement = null
        }
    }

    fun select(target: Scene, effect: Effect, stinger: Stinger?) {
        handler.post {
            safely {
                val previous = animation?.takeIf { it.effect == Effect.Move }?.moved ?: effective
                decoder.cancel()
                animation = null
                scene = target
                concurrentFailure = false
                concurrentPrimaryLimit = STUDIO_HEIGHT
                updateSources()
                cameras?.retrySelection()
                val engine = gl
                val now = System.nanoTime()
                if (engine != null && (stinger != null || effect != Effect.Cut)) {
                    val next = Animation(previous, effect, stinger, now + 5_000_000_000L,
                        if (stinger == null) now else 0)
                    animation = next
                    if (stinger != null) {
                        engine.stinger.latch()
                        engine.stinger.reset()
                        decoder.play(stinger, Surface(engine.stinger.texture), { start ->
                            handler.post { if (animation === next) next.start = start }
                        }, {
                            handler.post {
                                if (animation === next) {
                                    animation = null
                                    report("This stinger could not be played by a hardware decoder.")
                                }
                            }
                        })
                    }
                }
            }
        }
    }

    fun edit(id: SourceId, rect: SourceRect) {
        handler.post {
            if (id == SourceId.Chat) chatPlacement = rect
            else layouts[displayedScene] = layouts.getValue(displayedScene).map { if (it.id == id) it.copy(rect = rect) else it }
            updateSources()
        }
    }

    fun selectLens(option: StudioLensOption, onApplied: ((Float) -> Unit)? = null) {
        handler.post {
            val cam = cameras ?: return@post
            selectedLens = option
            currentZoom = cam.selectBackLens(option)
            zoomRange = cam.zoomRangeFor(SourceId.Back)
            updateSources()
            cam.retrySelection()
            onApplied?.invoke(currentZoom)
        }
    }

    fun setZoom(ratio: Float, onApplied: ((Float) -> Unit)? = null) {
        handler.post {
            val cam = cameras ?: return@post
            currentZoom = cam.setZoom(ratio, SourceId.Back)
            zoomRange = cam.zoomRangeFor(SourceId.Back)
            onApplied?.invoke(currentZoom)
        }
    }

    fun setTorch(enabled: Boolean, onApplied: ((Boolean) -> Unit)? = null) {
        handler.post {
            torchRequested = enabled
            val cam = cameras ?: return@post
            val applied = cam.setTorch(enabled)
            onApplied?.invoke(applied)
        }
    }

    fun swapPip() {
        handler.post {
            if (displayedScene == Scene.Pip && effective.count { it.id == SourceId.Front || it.id == SourceId.Back } == 2) {
                val previous = effective
                layouts[Scene.Pip] = layouts.getValue(Scene.Pip).map {
                    it.copy(id = if (it.id == SourceId.Back) SourceId.Front else SourceId.Back)
                }
                updateSources()
                val now = System.nanoTime()
                animation = Animation(previous, Effect.Move, null, now + 5_000_000_000L, now)
            }
        }
    }

    private fun updateSources() {
        val camera = cameras ?: return
        val dual = camera.supportsDual && policy.secondaryHeight != null && !concurrentFailure
        displayedScene = if (scene.dual && !dual) {
            if (layouts.getValue(scene).first().id == SourceId.Front) Scene.Front else Scene.Main
        } else scene
        val sources = layouts.getValue(displayedScene)
            .filter { camera.available(it.id) }
            .ifEmpty { starterScene(Scene.Pause) }
        effective = sources
        editable = withChat(sources)
        redraw = true
        camera.use(
            if (previewing || encoding) sources else emptyList(),
            policy,
            policy.frameRate(streamFps),
            concurrentPrimaryLimit,
            requestedHeight = if (encoding) streamHeight else STUDIO_HEIGHT,
        )
        if (scene.dual && !camera.supportsDual) report("Concurrent front and back cameras are unavailable on this device.")
    }

    private fun cleanCamera(): SourceId? {
        val ids = effective.map { it.id }
        return when {
            SourceId.Front in ids && gl?.front?.ready == true -> SourceId.Front
            SourceId.Back in ids -> SourceId.Back
            else -> null
        }
    }

    private fun withChat(sources: List<Source>): List<Source> {
        val slot = chatSlot ?: return sources
        if (sources.any { it.id == SourceId.Slate }) return sources
        return sources + Source(SourceId.Chat, chatPlacement ?: slot.rect)
    }

    private fun shouldRenderPreview(nowNs: Long): Boolean {
        if (!previewing || previewMuted) return false
        if (!encoding) return true
        // Proactively shed preview GPU/display load as thermal level rises, before ever
        // touching stream FPS or resolution. Direct-to-encoder fast path activates on skipped ticks!
        val targetPreviewFps = previewFpsForThermal(thermalLevel)
        val minIntervalNs = 1_000_000_000L / targetPreviewFps
        if (nowNs - lastPreviewSwapNs < minIntervalNs) return false
        lastPreviewSwapNs = nowNs
        return true
    }

    private var scheduled = false
    private val framePacer = StudioFramePacer()
    private val frame = Runnable {
        scheduled = false
        val begin = System.nanoTime()
        val timestamp = framePacer.frameAt(begin, policy.frameRate(streamFps))
        val renderPreview = shouldRenderPreview(begin)
        safely {
            if (rebuilding || closed) return@safely
            val engine = gl ?: run {
                if (begin < nextWindowRetryNs) return@safely
                nextWindowRetryNs = begin + 500_000_000L
                ensureGl().also { updateSources() }
            }
            if (begin >= nextWindowRetryNs &&
                ((previewWindow?.isValid == true && !engine.hasPreview) ||
                    (encoderWindow?.isValid == true && !engine.hasEncoder))
            ) {
                nextWindowRetryNs = begin + 500_000_000L
                if (!engine.hasPreview && previewWindow?.isValid == true) engine.preview(previewWindow, mirror, rotation)
                if (!engine.hasEncoder && encoderWindow?.isValid == true) engine.encode(encoderWindow)
                redraw = true
            }
            cameras?.recoverStalled(begin)
            val nextChat = chat?.frame()?.takeUnless { it.bitmap.isRecycled }
            val chatChanged = engine.updateChat(nextChat)
            if (chatChanged || (nextChat == null) != (chatSlot == null)) {
                chatSlot = nextChat
                editable = withChat(effective)
            }
            val current = animation
            // Idle framing thermal optimization: skip redundant GPU draws when only previewing
            // and no new camera/stinger/chat/transition frame has arrived.
            if (!encoding && !redraw && current == null && !chatChanged && !engine.hasDirtyInput()) {
                return@safely
            }
            if (current == null) {
                engine.draw(emptyList(), editable, Effect.Cut, 1f, null, timestamp, cleanCamera(), renderPreview = renderPreview)
            } else {
                drawTransition(engine, current, begin, timestamp, renderPreview)
            }
            if (renderPreview && engine.hasPreview) redraw = false
        }
        schedule(framePacer.delayMillis(System.nanoTime()))
    }

    private fun drawTransition(engine: StudioGl, current: Animation, now: Long, timestamp: Long, renderPreview: Boolean) {
        val stinger = current.stinger
        if (stinger != null) {
            val phase = if (current.start == 0L) {
                if (now >= current.deadline) StingerPhase.Complete else StingerPhase.BeforeCut
            } else stinger.timing.at(max(0, now - current.start) / 1_000_000)
            if (phase == StingerPhase.Complete) {
                if (current.start == 0L) report("Timed out while opening the stinger.")
                animation = null
                decoder.cancel()
            }
            val layers = if (phase == StingerPhase.BeforeCut) withChat(current.from) else editable
            engine.draw(emptyList(), layers, Effect.Cut, 1f,
                stinger.matte.takeIf { phase != StingerPhase.Complete && current.start != 0L }, timestamp, cleanCamera(), current.start, renderPreview = renderPreview)
        } else {
            val progress = ((now - current.start) / 520_000_000f).coerceIn(0f, 1f)
            if (progress >= 1f) animation = null
            if (current.effect == Effect.Move) {
                current.moved = smoothMove(current.from, effective, progress)
                engine.draw(emptyList(), withChat(current.moved), Effect.Cut, 1f, null, timestamp, cleanCamera(), renderPreview = renderPreview)
            } else engine.draw(withChat(current.from), editable, current.effect, easeOut(progress), null, timestamp, cleanCamera(), renderPreview = renderPreview)
        }
    }

    private fun schedule(delayMs: Long = 0L) {
        if (!closed && !scheduled && (previewing || encoding)) {
            scheduled = true
            handler.postDelayed(frame, max(0L, delayMs))
        }
    }

    private fun safely(block: () -> Unit) {
        try { block() } catch (_: StudioEglContextLost) {
            rebuildGl()
        } catch (t: Throwable) {
            android.util.Log.e("StudioCanvas", "Render/camera error", t)
            report("Studio render error: ${t.javaClass.simpleName}: ${t.message ?: ""}".trim())
        }
    }

    private fun rebuildGl() {
        val engine = gl ?: return
        if (rebuilding || closed) return
        rebuilding = true
        animation = null
        decoder.cancel()
        report("Recovering the studio renderer…")
        val finish: () -> Unit = {
            try {
                engine.close()
            } finally {
                gl = null
                cameras = null
                rebuilding = false
                nextWindowRetryNs = 0L
                if (closed) thread.quitSafely() else schedule()
            }
        }
        cameras?.close(finish) ?: finish()
    }

    fun close() {
        handler.post {
            closed = true
            pendingCoolDown?.let { handler.removeCallbacks(it) }
            pendingCoolDown = null
            handler.removeCallbacks(frame)
            decoder.close()
            if (rebuilding) return@post
            val finish: () -> Unit = {
                try { gl?.close() } finally { thread.quitSafely() }
            }
            cameras?.close(finish) ?: finish()
        }
    }

    companion object {
        private const val THERMAL_RECOVERY_DWELL_MS = 20_000L

        internal fun previewFpsForThermal(thermalStatus: Int): Int = when {
            thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE -> 15
            thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT -> 24
            else -> 30
        }
    }
}
