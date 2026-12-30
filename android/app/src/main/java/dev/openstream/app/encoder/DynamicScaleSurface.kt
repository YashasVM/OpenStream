package dev.openstream.app.encoder

import android.graphics.SurfaceTexture
import dev.openstream.app.camera.FrameTransform
import kotlin.math.abs
import kotlin.math.roundToInt
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal data class DownscaleFilterParams(
    val useMultiTap: Boolean,
    val stepU: Float,
    val stepV: Float,
    val minU: Float,
    val minV: Float,
    val maxU: Float,
    val maxV: Float,
)

/**
 * Selects between the fast 1-tap passthrough shader and a 4-tap bilinear
 * prefilter when downscaling by more than 1.25x (e.g. 1080p -> 720p/480p/360p
 * or portrait-in-landscape). Offsets are computed in normalized sensor texture
 * coordinates and clamped to the producer crop bounds so padded camera buffers
 * (e.g. 1920x1088) never bleed edge pixels.
 */
internal fun computeDownscaleFilterParams(
    captureWidth: Int,
    captureHeight: Int,
    viewportWidth: Int,
    viewportHeight: Int,
    swapsAxes: Boolean,
    texScaleU: Float,
    texScaleV: Float,
    texOffsetU: Float,
    texOffsetV: Float,
): DownscaleFilterParams {
    val safeViewportW = viewportWidth.coerceAtLeast(1)
    val safeViewportH = viewportHeight.coerceAtLeast(1)
    val outSamplesAlongSensorX = if (swapsAxes) safeViewportH else safeViewportW
    val outSamplesAlongSensorY = if (swapsAxes) safeViewportW else safeViewportH
    val ratioX = captureWidth.toFloat() / outSamplesAlongSensorX
    val ratioY = captureHeight.toFloat() / outSamplesAlongSensorY
    val useMultiTap = maxOf(ratioX, ratioY) > DOWNSCALE_MULTITAP_THRESHOLD
    val stepU = if (useMultiTap) 0.25f * texScaleU / outSamplesAlongSensorX else 0f
    val stepV = if (useMultiTap) 0.25f * texScaleV / outSamplesAlongSensorY else 0f
    val minU = texOffsetU
    val minV = texOffsetV
    val maxU = texOffsetU + texScaleU
    val maxV = texOffsetV + texScaleV
    return DownscaleFilterParams(useMultiTap, stepU, stepV, minU, minV, maxU, maxV)
}

internal data class FrameDrainPlan(
    val skipCount: Int,
    val consumeCount: Int,
)

/**
 * Decides how many queued camera frames to skip before rendering one frame.
 *
 * A 2-frame burst is a normal single-frame scheduling hiccup: both frames are
 * preserved in order with their original sensor timestamps so downstream video
 * pacing stays smooth (no dropped-frame stutter). Only a real backlog (> 2
 * queued frames) drops stale intermediate frames to jump back to live.
 */
internal fun computeFrameDrainPlan(
    queuedFrames: Int,
    maxBufferedFrames: Int = MAX_BUFFERED_FRAMES,
): FrameDrainPlan {
    if (queuedFrames <= 0) return FrameDrainPlan(skipCount = 0, consumeCount = 0)
    return if (queuedFrames <= maxBufferedFrames) {
        FrameDrainPlan(skipCount = 0, consumeCount = 1)
    } else {
        FrameDrainPlan(skipCount = queuedFrames - 1, consumeCount = queuedFrames)
    }
}

private const val MAX_BUFFERED_FRAMES = 2
private const val DOWNSCALE_MULTITAP_THRESHOLD = 1.25f
private const val MONOTONIC_TRANSLATION_WINDOW_NS = 2_000_000_000L
private const val MIN_VIDEO_PTS_STEP_NS = 1_000L

/**
 * Normalizes a SurfaceTexture frame timestamp into the CLOCK_BOOTTIME domain.
 *
 * When the camera sensor reports REALTIME timestamps, rawTimestampNs is already
 * in CLOCK_BOOTTIME. When the sensor uses UNKNOWN (typically CLOCK_MONOTONIC),
 * translating by (boottimeNs - monotonicNs) preserves exact hardware frame
 * intervals instead of adding GL thread wakeup jitter.
 */
internal fun normalizeFrameTimestampNs(
    rawTimestampNs: Long,
    sensorUsesRealtimeClock: Boolean,
    monotonicNs: Long,
    boottimeNs: Long,
    lastSubmittedNs: Long,
): Long {
    val candidateNs = when {
        sensorUsesRealtimeClock && rawTimestampNs > 0L -> rawTimestampNs
        !sensorUsesRealtimeClock && rawTimestampNs > 0L &&
            abs(monotonicNs - rawTimestampNs) <= MONOTONIC_TRANSLATION_WINDOW_NS ->
            rawTimestampNs + (boottimeNs - monotonicNs)
        else -> boottimeNs
    }
    return if (lastSubmittedNs > 0L && candidateNs <= lastSubmittedNs) {
        lastSubmittedNs + MIN_VIDEO_PTS_STEP_NS
    } else {
        candidateNs
    }
}

/**
 * Feature #3: Thin EGL/GLES 2.0 surface bridge sitting between Camera2 and
 * MediaCodec so the encoder can switch resolution live (1080p -> 720p -> 480p
 * -> 360p) over the exact same SRT session without restarting Camera2 or
 * dropping OIS/preview.
 *
 * Normalizes every frame presentation timestamp to CLOCK_BOOTTIME
 * (SystemClock.elapsedRealtimeNanos) so per-frame Capture-Timestamp SEI and
 * /clock-sync always share one exact clock domain, and supports injecting
 * in-band white optical sync flash frames for Feature #1 External Mic Auto-Sync.
 */
class DynamicScaleSurface(
    private val captureWidth: Int,
    private val captureHeight: Int,
    private val sensorUsesRealtimeClock: Boolean = true,
    private val frameTransform: () -> FrameTransform = { FrameTransform() },
) {
    private val released = AtomicBoolean(false)
    private val outputPaused = AtomicBoolean(false)
    private val flashFramesRemaining = AtomicInteger(0)
    private val pendingFrames = AtomicInteger(0)
    private val frameRateLimiter = FrameRateLimiter()
    private val drainFramesRunnable = Runnable { drawLatestFrameOnGlThread() }
    private var consecutiveSwapErrors = 0
    private var lastSubmittedPtsNs = 0L
    @Volatile var maxOutputFps = 0
    @Volatile var onFatalOutputError: ((String) -> Unit)? = null
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outputWidth: Int = captureWidth
    private var outputHeight: Int = captureHeight

    private var oesTextureId: Int = 0
    private var programId: Int = 0
    private var aPositionLoc: Int = -1
    private var aTexCoordLoc: Int = -1
    private var uTexMatrixLoc: Int = -1
    private var downscaleProgramId: Int = 0
    private var dsPositionLoc: Int = -1
    private var dsTexCoordLoc: Int = -1
    private var dsTexMatrixLoc: Int = -1
    private var dsTexStepLoc: Int = -1
    private var dsTexBoundsLoc: Int = -1
    private var activeProgramId: Int = 0
    private val texMatrix = FloatArray(16)
    private var appliedTransform: FrameTransform? = null
    private val coordinates = floatBufferOf(*FloatArray(8))
    private var viewportWidth = 0
    private var viewportHeight = 0

    private var surfaceTexture: SurfaceTexture? = null
    @Volatile private var cameraInputSurface: Surface? = null

    fun inputSurface(): Surface = checkNotNull(cameraInputSurface) {
        "DynamicScaleSurface is not started"
    }

    fun start(initialEncoderSurface: Surface, initialWidth: Int, initialHeight: Int) {
        if (released.get()) error("DynamicScaleSurface already released")
        val thread = HandlerThread("OpenStreamGlScaler", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        val latch = CountDownLatch(1)
        var startError: Throwable? = null
        handler.post {
            try {
                initEglAndShader()
                bindOutputSurfaceOnGlThread(initialEncoderSurface, initialWidth, initialHeight)
                val st = SurfaceTexture(oesTextureId).apply {
                    setDefaultBufferSize(captureWidth, captureHeight)
                    setOnFrameAvailableListener({
                        // Coalesce burst arrivals so stale camera buffers are dropped before
                        // spending GPU draw or MediaCodec encode work on them.
                        if (pendingFrames.getAndIncrement() == 0 && !released.get()) {
                            handler.post(drainFramesRunnable)
                        }
                    }, handler)
                }
                surfaceTexture = st
                cameraInputSurface = Surface(st)
            } catch (t: Throwable) {
                startError = t
                cleanupOnGlThread()
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(2, TimeUnit.SECONDS)) {
            release()
            throw IllegalStateException("Timed out starting DynamicScaleSurface GL thread")
        }
        startError?.let {
            release()
            throw it
        }
    }

    /**
     * Feature #1: Injects [frameCount] solid white optical sync marker frames
     * directly into the encoded video stream so OBS detects the exact flash
     * frame even on rear-facing cameras or darkened scenes.
     */
    fun triggerOpticalFlashFrames(frameCount: Int = 3) {
        if (!released.get() && frameCount > 0) {
            flashFramesRemaining.set(frameCount.coerceIn(1, 6))
        }
    }

    /**
     * Synchronously pauses GL rendering and detaches the current MediaCodec
     * EGLSurface BEFORE calling MediaCodec.stop(), preventing BufferQueue
     * disconnect / EGL_BAD_SURFACE errors during mid-stream resolution changes.
     */
    fun pauseAndDetachOutput(): Boolean {
        val handler = glHandler ?: return false
        if (released.get()) return false
        outputPaused.set(true)
        val latch = CountDownLatch(1)
        var ok = false
        val posted = handler.post {
            try {
                if (!released.get() && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                        check(EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext))
                        check(EGL14.eglDestroySurface(eglDisplay, encoderEglSurface))
                        encoderEglSurface = EGL14.EGL_NO_SURFACE
                    }
                    ok = true
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to detach scaler output surface", t)
            } finally {
                latch.countDown()
            }
        }
        return posted && latch.await(1, TimeUnit.SECONDS) && ok
    }

    /**
     * Atomically binds a new MediaCodec input surface and resumes blitting
     * on the GL thread (<2 ms) without disturbing the upstream Camera2 Surface.
     */
    fun swapOutputSurface(newEncoderSurface: Surface, newWidth: Int, newHeight: Int): Boolean {
        val handler = glHandler ?: return false
        if (released.get()) return false
        val latch = CountDownLatch(1)
        var ok = false
        handler.post {
            try {
                if (!released.get()) {
                    bindOutputSurfaceOnGlThread(newEncoderSurface, newWidth, newHeight)
                    outputPaused.set(false)
                    ok = true
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to swap scaler output surface to ${newWidth}x${newHeight}", t)
            } finally {
                latch.countDown()
            }
        }
        return latch.await(1, TimeUnit.SECONDS) && ok
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val handler = glHandler
        val thread = glThread
        glHandler = null
        glThread = null
        if (handler != null) {
            val latch = CountDownLatch(1)
            handler.post {
                cleanupOnGlThread()
                latch.countDown()
            }
            runCatching { latch.await(1, TimeUnit.SECONDS) }
        }
        thread?.quitSafely()
        if (thread != null && Thread.currentThread() !== thread) {
            runCatching { thread.join(500) }
        }
    }

    private fun initEglAndShader() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "No recordable EGL2 config"
        }
        eglConfig = checkNotNull(configs[0])
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufAttribs, 0)
        check(pbufferSurface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed" }
        check(EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            "eglMakeCurrent(pbuffer) failed"
        }

        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDisable(GLES20.GL_DITHER)

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        programId = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix")

        downscaleProgramId = linkProgram(VERTEX_SHADER, DOWNSCALE_FRAGMENT_SHADER)
        dsPositionLoc = GLES20.glGetAttribLocation(downscaleProgramId, "aPosition")
        dsTexCoordLoc = GLES20.glGetAttribLocation(downscaleProgramId, "aTexCoord")
        dsTexMatrixLoc = GLES20.glGetUniformLocation(downscaleProgramId, "uTexMatrix")
        dsTexStepLoc = GLES20.glGetUniformLocation(downscaleProgramId, "uTexStep")
        dsTexBoundsLoc = GLES20.glGetUniformLocation(downscaleProgramId, "uTexBounds")
        activeProgramId = 0
    }

    private fun bindOutputSurfaceOnGlThread(surface: Surface, width: Int, height: Int) {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
        val winAttribs = intArrayOf(EGL14.EGL_NONE)
        encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, winAttribs, 0)
        check(encoderEglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
            "eglMakeCurrent(encoder) failed"
        }
        appliedTransform = null
        activeProgramId = 0
        consecutiveSwapErrors = 0
        outputWidth = width
        outputHeight = height
    }

    private fun updateGeometry(transform: FrameTransform) {
        if (transform == appliedTransform) return
        val (w, h) = transform.fit(captureWidth.toFloat() / captureHeight, outputWidth.toFloat() / outputHeight)
        viewportWidth = (outputWidth * w).roundToInt()
        viewportHeight = (outputHeight * h).roundToInt()
        coordinates.clear()
        // GL triangle strip starts at bottom left. Sensor coordinates start at top left.
        for (y in 1 downTo 0) for (x in 0..1) {
            val (u, v) = checkNotNull(transform.sensorPoint(x.toFloat(), y.toFloat()))
            coordinates.put(u).put(v)
        }
        coordinates.rewind()
        appliedTransform = transform
    }

    private fun drawLatestFrameOnGlThread() {
        val st = surfaceTexture ?: return
        if (released.get()) return
        if (outputPaused.get() || encoderEglSurface == EGL14.EGL_NO_SURFACE) {
            // While output is paused (e.g. mid-stream resolution switch), drain all
            // queued buffers immediately so Camera2 never stalls.
            val queued = pendingFrames.getAndSet(0)
            try {
                for (i in 0 until queued) {
                    st.updateTexImage()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "GL scaler paused drain skipped: ${t.message}")
            }
            return
        }

        var plan: FrameDrainPlan
        var remainingAfterClaim: Int
        while (true) {
            val current = pendingFrames.get()
            if (current <= 0) return
            plan = computeFrameDrainPlan(current)
            val next = current - plan.consumeCount
            if (pendingFrames.compareAndSet(current, next)) {
                remainingAfterClaim = next
                break
            }
        }

        try {
            // Drop stale frames only when a real backlog (> 2 queued) exists; a
            // 2-frame scheduling hiccup renders both frames with their own sensor PTS.
            for (i in 0 until plan.skipCount) {
                st.updateTexImage()
            }
            st.updateTexImage()
            if (outputPaused.get() || encoderEglSurface == EGL14.EGL_NO_SURFACE) return
            val rawTimestampNs = st.timestamp
            val ptsNs = if (sensorUsesRealtimeClock && rawTimestampNs > 0L) {
                normalizeFrameTimestampNs(rawTimestampNs, true, 0L, 0L, lastSubmittedPtsNs)
            } else {
                normalizeFrameTimestampNs(
                    rawTimestampNs = rawTimestampNs,
                    sensorUsesRealtimeClock = sensorUsesRealtimeClock,
                    monotonicNs = System.nanoTime(),
                    boottimeNs = SystemClock.elapsedRealtimeNanos(),
                    lastSubmittedNs = lastSubmittedPtsNs,
                )
            }
            if (!frameRateLimiter.shouldRender(ptsNs, maxOutputFps)) return
            lastSubmittedPtsNs = ptsNs
            st.getTransformMatrix(texMatrix)
            // Preserve the producer crop and remove any HAL rotation, reflection and GL Y flip.
            // The quad already samples in raw top-left sensor coordinates.
            for (axis in 0..1) {
                val dx = texMatrix[axis]
                val dy = texMatrix[axis + 4]
                texMatrix[12 + axis] += minOf(0f, dx) + minOf(0f, dy)
                texMatrix[axis] = if (axis == 0) abs(dx) + abs(dy) else 0f
                texMatrix[axis + 4] = if (axis == 1) abs(dx) + abs(dy) else 0f
            }
            updateGeometry(frameTransform())
            val swapsAxes = appliedTransform?.swapsAxes == true
            val isFlashFrame = flashFramesRemaining.get() > 0 &&
                flashFramesRemaining.getAndUpdate { if (it > 0) it - 1 else 0 } > 0
            if (isFlashFrame) {
                GLES20.glViewport(0, 0, outputWidth, outputHeight)
                GLES20.glClearColor(1.0f, 1.0f, 1.0f, 1.0f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            } else {
                if (viewportWidth != outputWidth || viewportHeight != outputHeight) {
                    GLES20.glClearColor(0f, 0f, 0f, 1f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                }
                GLES20.glViewport(
                    (outputWidth - viewportWidth) / 2,
                    (outputHeight - viewportHeight) / 2,
                    viewportWidth,
                    viewportHeight,
                )
                val filter = computeDownscaleFilterParams(
                    captureWidth = captureWidth,
                    captureHeight = captureHeight,
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight,
                    swapsAxes = swapsAxes,
                    texScaleU = texMatrix[0],
                    texScaleV = texMatrix[5],
                    texOffsetU = texMatrix[12],
                    texOffsetV = texMatrix[13],
                )
                val targetProgram = if (filter.useMultiTap) downscaleProgramId else programId
                if (activeProgramId != targetProgram) {
                    GLES20.glUseProgram(targetProgram)
                    activeProgramId = targetProgram
                }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                if (filter.useMultiTap) {
                    GLES20.glUniformMatrix4fv(dsTexMatrixLoc, 1, false, texMatrix, 0)
                    GLES20.glUniform2f(dsTexStepLoc, filter.stepU, filter.stepV)
                    GLES20.glUniform4f(dsTexBoundsLoc, filter.minU, filter.minV, filter.maxU, filter.maxV)
                    GLES20.glEnableVertexAttribArray(dsPositionLoc)
                    GLES20.glVertexAttribPointer(dsPositionLoc, 2, GLES20.GL_FLOAT, false, 0, QUAD_POSITIONS)
                    GLES20.glEnableVertexAttribArray(dsTexCoordLoc)
                    GLES20.glVertexAttribPointer(dsTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, coordinates)
                } else {
                    GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
                    GLES20.glEnableVertexAttribArray(aPositionLoc)
                    GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, QUAD_POSITIONS)
                    GLES20.glEnableVertexAttribArray(aTexCoordLoc)
                    GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, coordinates)
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, ptsNs)
            if (!EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)) {
                val err = EGL14.eglGetError()
                Log.w(TAG, "eglSwapBuffers failed: 0x${Integer.toHexString(err)}")
                consecutiveSwapErrors += 1
                if (consecutiveSwapErrors >= MAX_CONSECUTIVE_SWAP_ERRORS) {
                    outputPaused.set(true)
                    onFatalOutputError?.invoke("EGL output failed (${Integer.toHexString(err)})")
                }
            } else {
                consecutiveSwapErrors = 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GL scaler frame blit skipped: ${t.message}")
        } finally {
            if (remainingAfterClaim > 0 && !released.get()) {
                glHandler?.post(drainFramesRunnable)
            }
        }
    }

    private fun cleanupOnGlThread() {
        pendingFrames.set(0)
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { cameraInputSurface?.release() }
        cameraInputSurface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (programId != 0) {
                GLES20.glDeleteProgram(programId)
                programId = 0
            }
            if (downscaleProgramId != 0) {
                GLES20.glDeleteProgram(downscaleProgramId)
                downscaleProgramId = 0
            }
            activeProgramId = 0
            if (oesTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                oesTextureId = 0
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fs = try {
            compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        } catch (t: Throwable) {
            GLES20.glDeleteShader(vs)
            throw t
        }
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            error("Program link failed: $log")
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }

    companion object {
        private const val TAG = "OpenStreamScaler"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val MAX_CONSECUTIVE_SWAP_ERRORS = 5

        private val QUAD_POSITIONS: FloatBuffer = floatBufferOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f,
        )

        private fun floatBufferOf(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(values)
                    position(0)
                }

        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        // Use highp texture coordinates when available: mediump (fp16) has only
        // 1024 steps across [0.5, 1.0], which quantizes texel positions on 1080p/4K.
        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            varying highp vec2 vTexCoord;
            #else
            varying vec2 vTexCoord;
            #endif
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        // 4-tap hardware-bilinear box/tent filter for >1.25x downscaling.
        // Clamps tap coordinates to uTexBounds (minU, minV, maxU, maxV) so
        // stride-padded camera buffers (e.g. 1920x1088) never bleed edge pixels.
        private const val DOWNSCALE_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            varying highp vec2 vTexCoord;
            uniform highp vec2 uTexStep;
            uniform highp vec4 uTexBounds;
            #else
            varying vec2 vTexCoord;
            uniform vec2 uTexStep;
            uniform vec4 uTexBounds;
            #endif
            uniform samplerExternalOES sTexture;
            void main() {
                vec4 c0 = texture2D(sTexture, clamp(vTexCoord + vec2(-uTexStep.x, -uTexStep.y), uTexBounds.xy, uTexBounds.zw));
                vec4 c1 = texture2D(sTexture, clamp(vTexCoord + vec2( uTexStep.x, -uTexStep.y), uTexBounds.xy, uTexBounds.zw));
                vec4 c2 = texture2D(sTexture, clamp(vTexCoord + vec2(-uTexStep.x,  uTexStep.y), uTexBounds.xy, uTexBounds.zw));
                vec4 c3 = texture2D(sTexture, clamp(vTexCoord + vec2( uTexStep.x,  uTexStep.y), uTexBounds.xy, uTexBounds.zw));
                gl_FragColor = (c0 + c1 + c2 + c3) * 0.25;
            }
        """
    }
}
