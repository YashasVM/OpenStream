package dev.openstream.irl

/** A replacement preview waits for the previous foreground capture to finish writing and close. */
internal class CaptureHandoff(
    private val stopCapture: (() -> Unit) -> Unit,
    private val startPreview: () -> Unit,
) {
    private var attached = false
    private var stopping = false
    private val stopped = mutableListOf<() -> Unit>()
    val canStart: Boolean get() = attached && !stopping

    fun attach() {
        attached = true
        if (!stopping) startPreview()
    }

    fun detach() {
        attached = false
        stop()
    }

    fun stop(done: () -> Unit = {}) {
        stopped.add(done)
        if (stopping) return
        stopping = true
        stopCapture {
            stopping = false
            val callbacks = stopped.toList()
            stopped.clear()
            callbacks.forEach { it() }
            if (attached) startPreview()
        }
    }
}
