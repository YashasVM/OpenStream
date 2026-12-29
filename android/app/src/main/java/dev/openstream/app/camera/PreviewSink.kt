package dev.openstream.app.camera

import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface

/** Discards preview frames, so the camera can keep streaming with no screen to draw on. */
internal class PreviewSink(size: Size) {
    private val thread = HandlerThread("OpenStreamPreviewSink").apply { start() }
    private val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.PRIVATE, 2).apply {
        setOnImageAvailableListener({ reader -> runCatching { reader.acquireLatestImage()?.close() } }, Handler(thread.looper))
    }
    val surface: Surface = reader.surface

    fun release() {
        runCatching { reader.close() }
        thread.quitSafely()
    }
}
