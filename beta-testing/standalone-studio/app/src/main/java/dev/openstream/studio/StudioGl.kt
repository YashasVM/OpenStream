package dev.openstream.studio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.opengl.EGL14.*
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.view.Surface

data class BitmapOverlaySlot(val rect: SourceRect, val bitmap: Bitmap, val revision: Long)
fun interface ChatOverlayRenderer {
    /** Increment revision after changing pixels. Keep the published bitmap readable and stable. */
    fun frame(): BitmapOverlaySlot?
}

internal class StudioEglContextLost : IllegalStateException("The studio EGL context was lost")

internal class ExternalInput(private var name: Int, private val unit: Int, private val handler: Handler) {
    var texture: SurfaceTexture = newTexture()
        private set
    val matrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    val cameraMatrix = FloatArray(9)
    var dirty = false
        private set
    var ready = false
        private set
    var width = 1
    var height = 1
    var rotation = 0
    var front = false

    var lastFrameNs = 0L
        private set

    private fun newTexture(): SurfaceTexture = SurfaceTexture(name).apply {
        setOnFrameAvailableListener({ if (it === texture) dirty = true }, handler)
    }

    fun renew(width: Int, height: Int, rotation: Int, front: Boolean) {
        texture.setOnFrameAvailableListener(null)
        texture.release()
        glDeleteTextures(1, intArrayOf(name), 0)
        val names = IntArray(1)
        glGenTextures(1, names, 0)
        name = names[0]
        glActiveTexture(GL_TEXTURE0 + unit)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, name)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        texture = newTexture()
        configure(width, height, rotation, front)
    }

    private fun configure(width: Int, height: Int, rotation: Int, front: Boolean) {
        reset()
        this.width = width
        this.height = height
        this.rotation = rotation
        this.front = front
        texture.setDefaultBufferSize(width, height)
    }

    fun latch() {
        if (!dirty) return
        dirty = false
        glActiveTexture(GL_TEXTURE0 + unit)
        texture.updateTexImage()
        texture.getTransformMatrix(matrix)
        lastFrameNs = System.nanoTime()
        ready = true
    }

    fun reset() {
        dirty = false
        ready = false
        lastFrameNs = 0L
    }
}

internal class StudioGl(handler: Handler) {
    private val display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: android.opengl.EGLContext
    private val anchor: EGLSurface
    private var preview = EGL_NO_SURFACE
    private var encoder = EGL_NO_SURFACE
    private var currentSurface = EGL_NO_SURFACE
    private var mirror = false
    private var rotation = Surface.ROTATION_90
    private val dimensions = IntArray(2)
    private val program: Int
    private val fastProgram: Int
    private val outputs = IntArray(2)
    private val framebuffer: Int
    private val names = IntArray(5)
    val back: ExternalInput
    val front: ExternalInput
    val stinger: ExternalInput
    private val uniforms = mutableMapOf<String, Int>()
    private val fastUniforms = mutableMapOf<String, Int>()
    private val drawBuffers = intArrayOf(GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1)
    private val rects = FloatArray(16)
    private val crops = FloatArray(16)
    private val styles = FloatArray(16)
    private var chatRevision: Long? = null
    private var chatBitmap: Bitmap? = null

    init {
        check(eglInitialize(display, null, 0, null, 0))
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(eglChooseConfig(display, intArrayOf(
            EGL_RENDERABLE_TYPE, 0x40, EGL_SURFACE_TYPE, EGL_WINDOW_BIT or EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_SAMPLE_BUFFERS, 0,
            0x3142, 1, EGL_NONE
        ), 0, configs, 0, 1, count, 0) && count[0] == 1)
        config = checkNotNull(configs[0])
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE), 0)
        check(context != EGL_NO_CONTEXT)
        anchor = eglCreatePbufferSurface(display, config, intArrayOf(EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE), 0)
        makeCurrent(anchor)
        glGenTextures(names.size, names, 0)
        names.forEachIndexed { index, name -> bindTexture(index, name, target(index)) }
        back = ExternalInput(names[0], 0, handler)
        front = ExternalInput(names[1], 1, handler)
        stinger = ExternalInput(names[4], 4, handler)
        val slate = pauseSlate()
        upload(2, slate)
        slate.recycle()
        framebuffer = IntArray(1).also { glGenFramebuffers(1, it, 0) }[0]
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        glGenTextures(outputs.size, outputs, 0)
        outputs.forEachIndexed { index, name ->
            bindTexture(5, name, GL_TEXTURE_2D)
            glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, STUDIO_WIDTH, STUDIO_HEIGHT)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0 + index, GL_TEXTURE_2D, name, 0)
        }
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE)
        program = linkProgram(VERTEX, FRAGMENT)
        glUseProgram(program)
        listOf("backTex", "frontTex", "slateTex", "chatTex", "stingerTex").forEachIndexed { i, uniform ->
            glUniform1i(location(uniform), i)
        }
        fastProgram = linkProgram(VERTEX, FAST_FRAGMENT)
        glUseProgram(fastProgram)
        glUniform1i(fastLocation("camTex"), 0)
        glUseProgram(program)
    }

    private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
        val prog = glCreateProgram()
        val vertex = compile(GL_VERTEX_SHADER, vertexSource)
        val fragment = compile(GL_FRAGMENT_SHADER, fragmentSource)
        glAttachShader(prog, vertex)
        glAttachShader(prog, fragment)
        glLinkProgram(prog)
        val linked = IntArray(1)
        glGetProgramiv(prog, GL_LINK_STATUS, linked, 0)
        check(linked[0] == GL_TRUE) { glGetProgramInfoLog(prog) }
        glDeleteShader(vertex)
        glDeleteShader(fragment)
        return prog
    }

    fun hasDirtyInput(): Boolean = back.dirty || front.dirty || stinger.dirty

    fun cameraSurface(source: SourceId, size: FrameSize, rotation: Int): Surface {
        makeCurrent(anchor)
        val input = if (source == SourceId.Back) back else front
        input.renew(size.width, size.height, rotation, source == SourceId.Front)
        return Surface(input.texture)
    }

    val hasPreview get() = preview != EGL_NO_SURFACE
    val hasEncoder get() = encoder != EGL_NO_SURFACE

    private fun target(index: Int) = if (index == 2 || index == 3) GL_TEXTURE_2D else GL_TEXTURE_EXTERNAL_OES
    private fun bindTexture(index: Int, name: Int, target: Int) {
        glActiveTexture(GL_TEXTURE0 + index)
        glBindTexture(target, name)
        glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    }

    private fun upload(index: Int, bitmap: Bitmap) {
        glActiveTexture(GL_TEXTURE0 + index)
        glBindTexture(GL_TEXTURE_2D, names[index])
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
    }

    fun updateChat(slot: BitmapOverlaySlot?): Boolean {
        if (slot == null || slot.bitmap.isRecycled) {
            val changed = chatRevision != null || chatBitmap != null
            chatRevision = null
            chatBitmap = null
            return changed
        } else if (chatRevision != slot.revision || chatBitmap !== slot.bitmap) {
            upload(3, slot.bitmap)
            chatRevision = slot.revision
            chatBitmap = slot.bitmap
            return true
        }
        return false
    }

    fun preview(surface: Surface?, mirror: Boolean, rotation: Int) {
        this.mirror = mirror
        this.rotation = rotation
        preview = replace(preview, surface)
    }

    fun rotate(rotation: Int) { this.rotation = rotation }

    fun mirror(enabled: Boolean) { mirror = enabled }

    fun encode(surface: Surface?) {
        encoder = replace(encoder, surface)
        check(surface == null || encoder != EGL_NO_SURFACE) { "Could not attach the hardware encoder EGL surface" }
    }

    private fun replace(old: EGLSurface, surface: Surface?): EGLSurface {
        makeCurrent(anchor)
        if (old != EGL_NO_SURFACE) eglDestroySurface(display, old)
        if (surface?.isValid != true) return EGL_NO_SURFACE
        return eglCreateWindowSurface(display, config, surface, intArrayOf(EGL_NONE), 0).also {
            if (it == EGL_NO_SURFACE) checkContextLoss()
        }
    }

    private fun makeCurrent(surface: EGLSurface) {
        if (currentSurface == surface && surface != EGL_NO_SURFACE) return
        check(surface != EGL_NO_SURFACE)
        if (!eglMakeCurrent(display, surface, surface, context)) {
            checkContextLoss()
            error("Could not make the studio EGL surface current")
        }
        currentSurface = surface
    }

    private fun checkContextLoss() {
        if (eglGetError() == EGL_CONTEXT_LOST) throw StudioEglContextLost()
    }

    private fun discardWindow(window: EGLSurface): EGLSurface {
        checkContextLoss()
        makeCurrent(anchor)
        eglDestroySurface(display, window)
        return EGL_NO_SURFACE
    }

    private fun singleFullCamera(
        b: List<Source>,
        effect: Effect,
        matte: Matte?,
        clean: Boolean,
    ): ExternalInput? {
        if (clean || effect != Effect.Cut || matte != null || b.size != 1) return null
        val s = b[0]
        if (s.rect != SourceRect.Full || s.crop != SourceRect.Full || s.radius != 0f || s.alpha != 1f) return null
        return when (s.id) {
            SourceId.Back -> back
            SourceId.Front -> front
            else -> null
        }
    }

    fun draw(
        a: List<Source>,
        b: List<Source>,
        effect: Effect,
        progress: Float,
        matte: Matte?,
        now: Long,
        cameraOnly: SourceId?,
        stingerStart: Long = 0,
        renderPreview: Boolean = true,
    ) {
        if (currentSurface == EGL_NO_SURFACE) makeCurrent(anchor)
        for (input in listOf(back, front, stinger)) {
            try {
                input.latch()
            } catch (error: RuntimeException) {
                android.util.Log.w("StudioGl", "Could not latch compositor input", error)
            }
        }
        if (preview == EGL_NO_SURFACE && encoder == EGL_NO_SURFACE) return
        val drawPreview = renderPreview && preview != EGL_NO_SURFACE
        if (!drawPreview && encoder == EGL_NO_SURFACE) return
        val clean = mirror && drawPreview
        val activeMatte = if (stinger.ready && stinger.texture.timestamp >= stingerStart) matte else null
        val fastCam = singleFullCamera(b, effect, activeMatte, clean)

        // Zero-copy direct-to-encoder fast path: when preview is throttled/off, render
        // directly into the encoder EGLSurface and skip the 1080p offscreen FBO + blit.
        if (!drawPreview && encoder != EGL_NO_SURFACE && !clean) {
            encoder = drawDirectToEncoder(encoder, now, fastCam, a, b, effect, progress, activeMatte)
            return
        }

        makeCurrent(anchor)
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        glViewport(0, 0, STUDIO_WIDTH, STUDIO_HEIGHT)
        glDrawBuffers(if (clean) 2 else 1, drawBuffers, 0)
        if (fastCam != null) {
            renderFastCamera(fastCam)
        } else {
            renderScene(a, b, effect, progress, activeMatte, if (clean) cameraOnly?.ordinal ?: -1 else -1)
        }
        encoder = output(encoder, now, false)
        if (drawPreview) preview = output(preview, null, mirror)
    }

    private fun drawDirectToEncoder(
        window: EGLSurface,
        timestamp: Long,
        fastCam: ExternalInput?,
        a: List<Source>,
        b: List<Source>,
        effect: Effect,
        progress: Float,
        activeMatte: Matte?,
    ): EGLSurface {
        if (!eglMakeCurrent(display, window, window, context)) {
            return discardWindow(window)
        }
        currentSurface = window
        if (!eglQuerySurface(display, window, EGL_WIDTH, dimensions, 0) ||
            !eglQuerySurface(display, window, EGL_HEIGHT, dimensions, 1)
        ) {
            return discardWindow(window)
        }
        val (width, height) = dimensions
        if (width <= 0 || height <= 0) return window
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, width, height)
        if (fastCam != null) {
            renderFastCamera(fastCam)
        } else {
            renderScene(a, b, effect, progress, activeMatte, -1)
        }
        EGLExt.eglPresentationTimeANDROID(display, window, timestamp)
        val swapped = eglSwapBuffers(display, window)
        if (swapped) return window
        return discardWindow(window)
    }

    private fun renderFastCamera(input: ExternalInput) {
        glUseProgram(fastProgram)
        val texUnit = if (input === back) 0 else 1
        glUniform1i(fastLocation("camTex"), texUnit)
        val turns = cameraQuarterTurns(input.rotation, displayDegrees(), input.front)
        cameraUvMatrix(input.matrix, turns, input.cameraMatrix, mirrorX = input.front)
        glUniformMatrix3fv(fastLocation("camMatrix"), 1, false, input.cameraMatrix, 0)
        glUniform2f(fastLocation("camInfo"), orientedCameraAspect(input.width, input.height, turns),
            if (input.ready) 1f else 0f)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    private fun renderScene(
        a: List<Source>,
        b: List<Source>,
        effect: Effect,
        progress: Float,
        activeMatte: Matte?,
        cleanSourceOrdinal: Int,
    ) {
        glUseProgram(program)
        layers("a", a)
        layers("b", b)
        camera("back", back)
        camera("front", front)
        glUniformMatrix4fv(location("stingerMatrix"), 1, false, stinger.matrix, 0)
        glUniform1i(location("cleanSource"), cleanSourceOrdinal)
        glUniform1i(location("effect"), effect.ordinal)
        glUniform1f(location("progress"), progress)
        glUniform1i(location("matte"), activeMatte?.ordinal ?: -1)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    private fun displayDegrees() = when (rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun layers(prefix: String, sources: List<Source>) {
        sources.forEachIndexed { index, source ->
            val i = index * 4
            val r = source.rect
            val c = source.crop
            rects[i] = r.x
            rects[i + 1] = r.y
            rects[i + 2] = r.w
            rects[i + 3] = r.h
            crops[i] = c.x
            crops[i + 1] = c.y
            crops[i + 2] = c.w
            crops[i + 3] = c.h
            styles[i] = source.id.ordinal.toFloat()
            styles[i + 1] = source.radius
            styles[i + 2] = source.alpha
        }
        glUniform1i(location(prefix + "Count"), sources.size)
        glUniform4fv(location(prefix + "Rects[0]"), 4, rects, 0)
        glUniform4fv(location(prefix + "Crops[0]"), 4, crops, 0)
        glUniform4fv(location(prefix + "Styles[0]"), 4, styles, 0)
    }

    private fun camera(prefix: String, input: ExternalInput) {
        val turns = cameraQuarterTurns(input.rotation, displayDegrees(), input.front)
        cameraUvMatrix(input.matrix, turns, input.cameraMatrix, mirrorX = input.front)
        glUniformMatrix3fv(location(prefix + "Matrix"), 1, false, input.cameraMatrix, 0)
        glUniform2f(location(prefix + "Info"), orientedCameraAspect(input.width, input.height, turns),
            if (input.ready) 1f else 0f)
    }

    private fun output(window: EGLSurface, timestamp: Long?, flipped: Boolean): EGLSurface {
        if (window == EGL_NO_SURFACE) return window
        if (!eglMakeCurrent(display, window, window, context)) {
            return discardWindow(window)
        }
        currentSurface = window
        if (!eglQuerySurface(display, window, EGL_WIDTH, dimensions, 0) ||
            !eglQuerySurface(display, window, EGL_HEIGHT, dimensions, 1)
        ) {
            return discardWindow(window)
        }
        val (width, height) = dimensions
        if (width <= 0 || height <= 0) {
            return window
        }
        // Preview windows can briefly report an intermediate size during relayout.
        val size = if (timestamp == null) studioFit(width, height) else FrameSize(width, height)
        val left = (width - size.width) / 2
        val bottom = (height - size.height) / 2
        glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer)
        glReadBuffer(if (flipped) GL_COLOR_ATTACHMENT1 else GL_COLOR_ATTACHMENT0)
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
        if (size.width != width || size.height != height) {
            glClearColor(0f, 0f, 0f, 1f)
            glClear(GL_COLOR_BUFFER_BIT)
        }
        glBlitFramebuffer(
            0, 0, STUDIO_WIDTH, STUDIO_HEIGHT,
            left, bottom, left + size.width, bottom + size.height, GL_COLOR_BUFFER_BIT, GL_LINEAR
        )
        if (timestamp != null) EGLExt.eglPresentationTimeANDROID(display, window, timestamp)
        val swapped = eglSwapBuffers(display, window)
        if (swapped) return window
        return discardWindow(window)
    }

    fun close() {
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
        listOf(back, front, stinger).forEach { it.texture.release() }
        if (preview != EGL_NO_SURFACE) eglDestroySurface(display, preview)
        if (encoder != EGL_NO_SURFACE) eglDestroySurface(display, encoder)
        eglDestroySurface(display, anchor)
        currentSurface = EGL_NO_SURFACE
        eglDestroyContext(display, context)
        eglReleaseThread()
        eglTerminate(display)
    }

    private fun location(name: String) = uniforms.getOrPut(name) { glGetUniformLocation(program, name) }
    private fun fastLocation(name: String) = fastUniforms.getOrPut(name) { glGetUniformLocation(fastProgram, name) }

    private fun compile(kind: Int, source: String): Int {
        val shader = glCreateShader(kind)
        glShaderSource(shader, source)
        glCompileShader(shader)
        val compiled = IntArray(1)
        glGetShaderiv(shader, GL_COMPILE_STATUS, compiled, 0)
        check(compiled[0] == GL_TRUE) { glGetShaderInfoLog(shader) }
        return shader
    }

    private fun pauseSlate() = Bitmap.createBitmap(STUDIO_WIDTH, STUDIO_HEIGHT, Bitmap.Config.ARGB_8888).apply {
        val canvas = Canvas(this)
        canvas.drawColor(Color.rgb(18, 21, 33))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 72f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("Be right back", width / 2f, height / 2f, paint)
    }

    private companion object {
        const val VERTEX = """#version 300 es
            out vec2 uv;
            void main() {
                vec2 corner = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);
                uv = vec2(corner.x, 1.0 - corner.y);
            }
        """
        const val FAST_FRAGMENT = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES camTex;
            uniform highp mat3 camMatrix;
            uniform highp vec2 camInfo;
            const highp float canvasAspect = $STUDIO_ASPECT;
            in highp vec2 uv;
            layout(location = 0) out vec4 pixel;
            void main() {
                if (camInfo.y <= 0.0) {
                    pixel = vec4(0.035, 0.045, 0.075, 1.0);
                    return;
                }
                highp float ratio = canvasAspect / camInfo.x;
                highp vec2 sampleUv = abs(ratio - 1.0) < 0.002
                    ? uv
                    : (uv - 0.5) * max(vec2(ratio, 1.0 / ratio), vec2(1.0)) + 0.5;
                if (any(lessThan(sampleUv, vec2(0.0))) || any(greaterThan(sampleUv, vec2(1.0)))) {
                    pixel = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                pixel = vec4(texture(camTex, (camMatrix * vec3(sampleUv, 1.0)).xy).rgb, 1.0);
            }
        """
        const val FRAGMENT = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES backTex, frontTex, stingerTex;
            uniform sampler2D slateTex, chatTex;
            uniform highp mat3 backMatrix, frontMatrix;
            uniform highp mat4 stingerMatrix;
            uniform highp vec2 backInfo, frontInfo;
            const highp float canvasAspect = $STUDIO_ASPECT;
            uniform int aCount, bCount, effect, matte;
            uniform float progress;
            uniform highp vec4 aRects[4], aCrops[4];
            uniform vec4 aStyles[4];
            uniform highp vec4 bRects[4], bCrops[4];
            uniform vec4 bStyles[4];
            in highp vec2 uv;
            uniform int cleanSource;
            layout(location = 0) out vec4 pixel;
            layout(location = 1) out vec4 cleanPixel;

            highp vec2 cameraUv(highp vec2 p, highp float boxAspect, highp float cameraAspect, bool fit) {
                // Fit a full-frame camera. PiP and split panes use a centered cover crop.
                highp float ratio = boxAspect / cameraAspect;
                if (abs(ratio - 1.0) < 0.002) return p;
                highp vec2 scale = fit ? max(vec2(ratio, 1.0 / ratio), vec2(1.0))
                                       : min(vec2(ratio, 1.0 / ratio), vec2(1.0));
                return (p - 0.5) * scale + 0.5;
            }

            vec4 sampleBack(highp vec2 p, highp float boxAspect, bool fit) {
                highp vec2 sampleUv = cameraUv(p, boxAspect, backInfo.x, fit);
                if (any(lessThan(sampleUv, vec2(0.0))) || any(greaterThan(sampleUv, vec2(1.0)))) {
                    return vec4(0.0);
                }
                return texture(backTex, (backMatrix * vec3(sampleUv, 1.0)).xy);
            }

            vec4 sampleFront(highp vec2 p, highp float boxAspect, bool fit) {
                highp vec2 sampleUv = cameraUv(p, boxAspect, frontInfo.x, fit);
                if (any(lessThan(sampleUv, vec2(0.0))) || any(greaterThan(sampleUv, vec2(1.0)))) {
                    return vec4(0.0);
                }
                return texture(frontTex, (frontMatrix * vec3(sampleUv, 1.0)).xy);
            }

            vec3 sceneAt(highp vec2 samplePos, int count, highp vec4 rects[4], highp vec4 crops[4], vec4 styles[4]) {
                vec3 color = vec3(0.035, 0.045, 0.075);
                for (int i = 0; i < count; i++) {
                    highp vec2 p = (samplePos - rects[i].xy) / rects[i].zw;
                    if (any(lessThan(p, vec2(0.0))) || any(greaterThan(p, vec2(1.0)))) continue;
                    float radius = styles[i].y;
                    highp vec2 box = vec2(rects[i].z * canvasAspect, rects[i].w);
                    float coverage = 1.0;
                    if (radius > 0.0) {
                        highp vec2 q = abs(p - 0.5) * box / min(box.x, box.y);
                        q -= 0.5 * box / min(box.x, box.y) - radius;
                        float edge = radius - length(max(q, 0.0));
                        if (edge < -0.003) continue;
                        coverage = smoothstep(-0.003, 0.003, edge);
                    }
                    p = crops[i].xy + p * crops[i].zw;
                    bool fit = all(equal(rects[i], vec4(0.0, 0.0, 1.0, 1.0)));
                    float id = styles[i].x;
                    vec4 layer = vec4(0.0);
                    if (id == 0.0 && backInfo.y > 0.0) {
                        layer = sampleBack(p, box.x / box.y, fit);
                    } else if (id == 1.0 && frontInfo.y > 0.0) {
                        layer = sampleFront(p, box.x / box.y, fit);
                    } else if (id == 2.0) {
                        layer = texture(slateTex, p);
                    } else if (id == 3.0) {
                        layer = texture(chatTex, p);
                    }
                    float opacity = styles[i].z * coverage;
                    color = color * (1.0 - layer.a * opacity) + layer.rgb * opacity;
                }
                return color;
            }

            vec4 stinger(highp vec2 p) {
                return texture(stingerTex, (stingerMatrix * vec4(p.x, 1.0 - p.y, 0.0, 1.0)).xy);
            }

            void main() {
                vec3 color;
                if (effect == 1) {
                    float t = smoothstep(0.0, 1.0, progress);
                    color = mix(sceneAt(uv, aCount, aRects, aCrops, aStyles),
                        sceneAt(uv, bCount, bRects, bCrops, bStyles), t);
                } else if (effect == 2) {
                    if (uv.x < progress) {
                        highp vec2 inUv = vec2(uv.x + (1.0 - progress), uv.y);
                        color = sceneAt(inUv, bCount, bRects, bCrops, bStyles);
                    } else {
                        highp vec2 outUv = vec2(uv.x - progress, uv.y);
                        color = sceneAt(outUv, aCount, aRects, aCrops, aStyles);
                    }
                } else {
                    color = sceneAt(uv, bCount, bRects, bCrops, bStyles);
                }
                if (matte >= 0) {
                    vec4 clip = stinger(matte == 3 ? vec2(uv.x * 0.5, uv.y) : uv);
                    vec3 weights = vec3(0.2126, 0.7152, 0.0722);
                    float alpha = clip.a;
                    if (matte == 0) alpha = dot(clip.rgb, weights);
                    if (matte == 1) alpha = 1.0 - smoothstep(0.08, 0.32, clip.g - max(clip.r, clip.b));
                    if (matte == 3) alpha = dot(stinger(vec2(0.5 + uv.x * 0.5, uv.y)).rgb, weights);
                    color = mix(color, clip.rgb, alpha);
                }
                pixel = vec4(color, 1.0);
                if (cleanSource >= 0) {
                    if (cleanSource == 1 && frontInfo.y > 0.0) {
                        cleanPixel = sampleFront(uv, canvasAspect, true);
                    } else if (cleanSource == 0 && backInfo.y > 0.0) {
                        cleanPixel = sampleBack(uv, canvasAspect, true);
                    } else {
                        cleanPixel = vec4(0.035, 0.045, 0.075, 1.0);
                    }
                }
            }
        """
    }
}
