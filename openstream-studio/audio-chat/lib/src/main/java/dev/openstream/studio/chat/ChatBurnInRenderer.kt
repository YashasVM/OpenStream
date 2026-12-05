package dev.openstream.studio.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Producers update the feed. The compositor reads [snapshot] once per frame and uploads
 * only when its version changes. A null bitmap clears the overlay. Published bitmaps are
 * immutable and owned by the renderer. Consumers must never recycle them.
 */
class ChatBurnInRenderer(style: ChatStyle = ChatStyle()) : AutoCloseable {
    data class Snapshot(val version: Long, val bitmap: Bitmap?)

    private val state = ChatRenderState(style)
    private val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var pendingFade: ScheduledFuture<*>? = null
    private var closed = false
    private var fadeGeneration = 0L
    @Volatile private var current = Snapshot(0, null)
    val version: Long get() = current.version

    fun snapshot(): Snapshot = current

    @Synchronized fun append(messages: List<ChatMessage>) {
        if (closed || messages.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        state.append(messages, now)
        refresh(now)
    }

    @Synchronized fun setStyle(style: ChatStyle) {
        if (closed || state.style == style) return
        state.style = style
        refresh(SystemClock.elapsedRealtime())
    }

    @Synchronized fun clear() {
        if (closed) return
        state.clear()
        refresh(SystemClock.elapsedRealtime())
    }

    @Synchronized override fun close() {
        clear()
        closed = true
        worker.shutdownNow()
    }

    private fun refresh(now: Long) {
        if (state.update(now)) {
            current = Snapshot(state.version, state.frame.takeIf { it.rows.isNotEmpty() }?.let(::draw))
        }
        pendingFade?.cancel(false)
        val generation = ++fadeGeneration
        pendingFade = state.nextFadeDelay(now)?.let { delay ->
            worker.schedule({
                synchronized(this) {
                    if (!closed && generation == fadeGeneration) refresh(SystemClock.elapsedRealtime())
                }
            }, delay, TimeUnit.MILLISECONDS)
        }
    }

    private fun draw(frame: ChatRenderState.Frame): Bitmap {
        val style = frame.style
        val width = style.maxWidthPx
        val padding = (style.fontSizePx * 0.55f).roundToInt()
        val rowGap = padding / 2
        val innerWidth = width - 2 * padding
        val layouts = frame.rows.map { row ->
            val author = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = style.fontSizePx * 0.85f
                typeface = Typeface.DEFAULT_BOLD
                color = row.message.authorColor ?: Color.rgb(143, 211, 255)
                alpha = row.alpha
            }
            val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = style.fontSizePx.toFloat()
                color = Color.WHITE
                alpha = row.alpha
            }
            fun layout(text: String, paint: TextPaint, maxLines: Int): StaticLayout =
                StaticLayout.Builder.obtain(text, 0, text.length, paint, innerWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
                    .setMaxLines(maxLines).setEllipsize(TextUtils.TruncateAt.END).build()

            layout(row.message.author.replace('\n', ' ').replace('\r', ' '), author, 1) to
                layout(row.message.text.replace('\n', ' ').replace('\r', ' '), body, 2)
        }
        val height = 2 * padding + layouts.sumOf { (author, body) -> author.height + body.height } +
            rowGap * (layouts.size - 1)
        val writable = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(writable)
            val background = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(11, 14, 19)
                alpha = (style.opacity * frame.rows.maxOf { it.alpha }).roundToInt()
            }
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(),
                padding.toFloat(), padding.toFloat(), background)
            canvas.translate(padding.toFloat(), padding.toFloat())
            for ((author, body) in layouts) {
                author.draw(canvas)
                canvas.translate(0f, author.height.toFloat())
                body.draw(canvas)
                canvas.translate(0f, (body.height + rowGap).toFloat())
            }
            return checkNotNull(writable.copy(Bitmap.Config.ARGB_8888, false))
        } finally {
            writable.recycle()
        }
    }
}
