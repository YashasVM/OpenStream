package dev.openstream.irl

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import dev.openstream.irl.camera.Camera2Controller
import dev.openstream.irl.camera.CameraLens
import java.io.File

/** One process owns the queue and its writer/uploader, including while Activities are replaced. */
internal class IrlSession private constructor(context: Context) {
    private val ui = Handler(Looper.getMainLooper())
    private var observerOwner: Any? = null
    @Volatile private var preview: (() -> Surface)? = null
    private var observer: ((String, Boolean) -> Unit)? = null
    private var generation = 0L
    @Volatile var lens = CameraLens.Back
    val camera = Camera2Controller(context, { checkNotNull(preview).invoke() }, { lens })
    val queue = DiskQueue(File(context.filesDir, "segments"))
    private val capture = Capture(context, camera, queue, { report(it, false) }, { report(it, true) })
    private val uploader = RelayUploader(queue, { report(it, false) }, { report(it, true) })
    private val handoff = CaptureHandoff({ done ->
        capture.stop {
            camera.stop()
            ui.post { done() }
        }
    }, { camera.startPreview() })
    val canStart: Boolean get() = handoff.canStart

    fun attach(owner: Any, surface: () -> Surface, listener: (String, Boolean) -> Unit) {
        observerOwner = owner
        preview = surface
        observer = listener
        handoff.attach()
    }

    fun detach(owner: Any) {
        if (observerOwner !== owner) return
        observerOwner = null
        preview = null
        observer = null
        generation++
        handoff.detach()
    }

    fun start(pairing: Pairing, bitrate: Int, ready: () -> Unit, failed: (String) -> Unit) {
        if (!handoff.canStart) { failed("Wait for the previous capture to stop."); return }
        val expected = ++generation
        uploader.start(pairing, { ui.post {
            if (generation != expected || !handoff.canStart) {
                uploader.finishCancelledStart()
            } else capture.start(bitrate) { ui.post {
                if (generation == expected && handoff.canStart) ready()
            } }
        } }, { message -> ui.post {
            if (generation == expected) failed(message)
        } })
    }

    fun stop(done: () -> Unit = {}) {
        generation++
        handoff.stop(done)
    }

    fun retry() = uploader.retry()

    private fun report(message: String, failed: Boolean) {
        ui.post {
            if (failed) stop()
            observer?.invoke(message, failed)
        }
    }

    companion object {
        private var instance: IrlSession? = null
        @Synchronized fun get(context: Context): IrlSession = instance
            ?: IrlSession(context.applicationContext).also { instance = it }
    }
}
