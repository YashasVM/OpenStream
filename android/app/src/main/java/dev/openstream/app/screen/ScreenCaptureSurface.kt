package dev.openstream.app.screen

import android.graphics.SurfaceTexture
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

/**
 * EGL/GLES 2.0 surface bridge between MediaProjection's VirtualDisplay and MediaCodec's
 * fixed-size input Surface. Handles aspect-preserving letterboxing/pillarboxing on
 * onCapturedContentResize without recreating the encoder or VirtualDisplay, blanks to black
 * when a single shared app moves off-screen, redraws the latest clean visible frame on
 * visibility return or resize, and stamps frames in CLOCK_BOOTTIME.
 */
internal class ScreenCaptureSurface(
    private val outputWidth: Int,
    private val outputHeight: Int,
) {
    private val released = AtomicBoolean(false)
    private val visibilityState = ScreenFrameVisibilityState()
    @Volatile private var currentFit: ScreenCaptureFit = checkNotNull(
        ScreenCaptureGeometry.fit(outputWidth, outputHeight, outputWidth, outputHeight),
    )

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var releaseLatch: CountDownLatch? = null
    private var pendingJoinThread: HandlerThread? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesTextureId: Int = 0
    private var programId: Int = 0
    private var aPositionLoc: Int = -1
    private var aTexCoordLoc: Int = -1
    private var uTexMatrixLoc: Int = -1
    private val texMatrix = FloatArray(16)
    private var lastDrawnFit: ScreenCaptureFit? = null
    private var lastPtsNs: Long = 0L

    private var surfaceTexture: SurfaceTexture? = null
    @Volatile private var virtualDisplaySurface: Surface? = null

    fun start(encoderSurface: Surface): Surface {
        check(!released.get()) { "ScreenCaptureSurface already released" }
        val thread = HandlerThread("OpenStreamScreenGl").apply { start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        val latch = CountDownLatch(1)
        var startError: Throwable? = null
        handler.post {
            try {
                initEglAndShader(encoderSurface)
                val fit = currentFit
                val st = SurfaceTexture(oesTextureId).apply {
                    setDefaultBufferSize(fit.virtualWidth, fit.virtualHeight)
                    setOnFrameAvailableListener({ drawLatestFrameOnGlThread() }, handler)
                }
                surfaceTexture = st
                virtualDisplaySurface = Surface(st)
            } catch (t: Throwable) {
                startError = t
                cleanupOnGlThread()
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(2, TimeUnit.SECONDS)) {
            release()
            throw IllegalStateException("Timed out starting ScreenCaptureSurface GL thread")
        }
        startError?.let {
            release()
            throw it
        }
        return checkNotNull(virtualDisplaySurface) { "ScreenCaptureSurface did not create input surface" }
    }

    fun resizeInput(fit: ScreenCaptureFit) {
        if (released.get()) return
        currentFit = fit
        glHandler?.post {
            if (released.get()) return@post
            runCatching {
                surfaceTexture?.setDefaultBufferSize(fit.virtualWidth, fit.virtualHeight)
            }.onFailure { err ->
                Log.w(TAG, "Failed to update ScreenCaptureSurface buffer size", err)
            }
            if (visibilityState.onResize() == ScreenRenderAction.REDRAW_LATCHED) {
                drawLatchedFrameOnGlThread()
            }
        }
    }

    fun setContentVisible(visible: Boolean) {
        if (released.get()) return
        glHandler?.post {
            if (released.get()) return@post
            when (visibilityState.onVisibilityChanged(visible)) {
                ScreenRenderAction.DRAW_BLACK -> drawBlackFrameOnGlThread()
                ScreenRenderAction.REDRAW_LATCHED -> drawLatchedFrameOnGlThread()
                ScreenRenderAction.NONE, ScreenRenderAction.DRAW_NEW_FRAME -> Unit
            }
        }
    }

    /**
     * Phase 1 of teardown (non-blocking): signals the GL thread to clean up EGL/Surface
     * resources immediately so it runs concurrently while audio threads are also stopping.
     */
    fun beginRelease() {
        if (!released.compareAndSet(false, true)) return
        val handler = glHandler
        val thread = glThread
        glHandler = null
        glThread = null
        pendingJoinThread = thread
        if (handler != null) {
            val latch = CountDownLatch(1)
            releaseLatch = latch
            val posted = handler.post {
                cleanupOnGlThread()
                latch.countDown()
            }
            if (!posted) {
                latch.countDown()
            }
        }
    }

    /**
     * Phase 2 of teardown: waits up to [remainingMs] (part of a shared deadline) for
     * GL cleanup and thread exit.
     */
    fun awaitRelease(remainingMs: Long) {
        val deadlineNs = System.nanoTime() + remainingMs.coerceAtLeast(0L) * 1_000_000L
        val latch = releaseLatch
        releaseLatch = null
        if (latch != null) {
            val waitMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
            if (waitMs > 0L) {
                runCatching { latch.await(waitMs, TimeUnit.MILLISECONDS) }
                    .onFailure { Thread.currentThread().interrupt() }
            }
        }
        val thread = pendingJoinThread
        pendingJoinThread = null
        if (thread != null) {
            thread.quitSafely()
            if (Thread.currentThread() !== thread) {
                val joinMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
                if (joinMs > 0L) {
                    runCatching { thread.join(joinMs) }
                        .onFailure { Thread.currentThread().interrupt() }
                }
            }
        }
    }

    fun release(timeoutMs: Long = DEFAULT_RELEASE_TIMEOUT_MS) {
        beginRelease()
        awaitRelease(timeoutMs)
    }

    private fun initEglAndShader(encoderSurface: Surface) {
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

        val winAttribs = intArrayOf(EGL14.EGL_NONE)
        encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, encoderSurface, winAttribs, 0)
        check(encoderEglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
            "eglMakeCurrent(screen encoder) failed"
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
    }

    private fun nextMonotonicPtsNs(): Long {
        val nowNs = runCatching { SystemClock.elapsedRealtimeNanos() }.getOrElse { System.nanoTime() }
        val next = if (nowNs > lastPtsNs) nowNs else lastPtsNs + 1L
        lastPtsNs = next
        return next
    }

    private fun drawBlackFrameOnGlThread() {
        if (released.get() || encoderEglSurface == EGL14.EGL_NO_SURFACE) return
        try {
            GLES20.glViewport(0, 0, outputWidth, outputHeight)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, nextMonotonicPtsNs())
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            lastDrawnFit = null
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to render blank screen frame: ${t.message}")
        }
    }

    private fun drawLatchedFrameOnGlThread() {
        if (released.get() || encoderEglSurface == EGL14.EGL_NO_SURFACE) return
        try {
            val fit = currentFit
            if (fit != lastDrawnFit || fit.viewportWidth != outputWidth || fit.viewportHeight != outputHeight) {
                GLES20.glViewport(0, 0, outputWidth, outputHeight)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                lastDrawnFit = fit
            }

            GLES20.glViewport(fit.viewportX, fit.viewportY, fit.viewportWidth, fit.viewportHeight)
            GLES20.glUseProgram(programId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
            GLES20.glEnableVertexAttribArray(aPositionLoc)
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, QUAD_POSITIONS)
            GLES20.glEnableVertexAttribArray(aTexCoordLoc)
            GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, QUAD_TEX_COORDS)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, nextMonotonicPtsNs())
            if (!EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)) {
                val err = EGL14.eglGetError()
                Log.w(TAG, "Screen eglSwapBuffers failed: 0x${Integer.toHexString(err)}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Screen frame blit skipped: ${t.message}")
        }
    }

    private fun drawLatestFrameOnGlThread() {
        val st = surfaceTexture ?: return
        if (released.get()) return
        try {
            // Always consume incoming VirtualDisplay buffers so the producer never stalls.
            st.updateTexImage()
            if (encoderEglSurface == EGL14.EGL_NO_SURFACE) return
            when (visibilityState.onFrameAvailable()) {
                ScreenRenderAction.DRAW_BLACK -> drawBlackFrameOnGlThread()
                ScreenRenderAction.DRAW_NEW_FRAME -> {
                    st.getTransformMatrix(texMatrix)
                    drawLatchedFrameOnGlThread()
                }
                ScreenRenderAction.NONE, ScreenRenderAction.REDRAW_LATCHED -> Unit
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Screen frame blit skipped: ${t.message}")
        }
    }

    private fun cleanupOnGlThread() {
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { virtualDisplaySurface?.release() }
        virtualDisplaySurface = null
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
            error("Screen shader program link failed: $log")
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("Screen shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private const val TAG = "OpenStreamScreenGl"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val DEFAULT_RELEASE_TIMEOUT_MS = 250L

        private val QUAD_POSITIONS: FloatBuffer = floatBufferOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f,
        )

        private val QUAD_TEX_COORDS: FloatBuffer = floatBufferOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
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
    }
}
