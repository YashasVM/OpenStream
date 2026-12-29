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
    private var consecutiveSwapErrors = 0
    private var lastOutputPtsNs = 0L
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
        val thread = HandlerThread("OpenStreamGlScaler").apply { start() }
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
                    setOnFrameAvailableListener({ drawLatestFrameOnGlThread() }, handler)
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

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        programId = GLES20.glCreateProgram()
        GLES20.glAttachShader(programId, vs)
        GLES20.glAttachShader(programId, fs)
        GLES20.glLinkProgram(programId)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix")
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
        try {
            // Always consume incoming camera buffer so Camera2 never stalls even while paused.
            st.updateTexImage()
            if (outputPaused.get() || encoderEglSurface == EGL14.EGL_NO_SURFACE) return
            val ptsNs = if (sensorUsesRealtimeClock && st.timestamp > 0L) {
                st.timestamp
            } else {
                SystemClock.elapsedRealtimeNanos()
            }
            // Camera2 may only offer a range whose upper bound exceeds the target.
            // Tolerate capture jitter so frames at the requested cadence still pass.
            val fpsLimit = maxOutputFps
            if (fpsLimit > 0 && ptsNs > lastOutputPtsNs &&
                ptsNs - lastOutputPtsNs < 900_000_000L / fpsLimit
            ) return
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
            if (viewportWidth != outputWidth || viewportHeight != outputHeight) {
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            GLES20.glViewport((outputWidth - viewportWidth) / 2, (outputHeight - viewportHeight) / 2,
                viewportWidth, viewportHeight)
            if (flashFramesRemaining.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                GLES20.glClearColor(1.0f, 1.0f, 1.0f, 1.0f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            } else {
                GLES20.glUseProgram(programId)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
                GLES20.glEnableVertexAttribArray(aPositionLoc)
                GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, QUAD_POSITIONS)
                GLES20.glEnableVertexAttribArray(aTexCoordLoc)
                GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, coordinates)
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
                lastOutputPtsNs = ptsNs
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GL scaler frame blit skipped: ${t.message}")
        }
    }

    private fun cleanupOnGlThread() {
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

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
    }
}
