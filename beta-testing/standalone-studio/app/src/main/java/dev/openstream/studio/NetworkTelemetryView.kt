package dev.openstream.studio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.openstream.studio.irl.LiveHud
import dev.openstream.studio.irl.StreamLook
import dev.openstream.studio.irl.streamLook
import java.util.Locale

/**
 * Compact translucent HUD card displaying live upload bitrate sparkline,
 * dropped frame count, camera vs. encoder FPS, cache depth, and an explicit
 * "Looking Good / Degrading / Looking Bad" stream quality verdict.
 */
internal class NetworkTelemetryView(context: Context) : LinearLayout(context) {
    private data class Point(val bitrateBps: Long, val dropped: Boolean, val look: StreamLook)

    private val history = ArrayDeque<Point>(MAX_SAMPLES)
    private var targetBitrateBps: Long = 10_000_000L
    private var lastLook: StreamLook = StreamLook.BUFFERING

    private val lookBadge: TextView
    private val rateReadout: TextView
    private val graph: SparklineView
    private val dropsReadout: TextView
    private val metaReadout: TextView
    private val delaySection: LinearLayout
    private val delayHeader: TextView
    private val delayBar: DelayBarView
    private val clearCacheButton: TextView

    var onClearCacheClick: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = GradientDrawable().apply {
            setColor(0x880B0F17.toInt())
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), 0x2AFFFFFF)
        }

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lookBadge = TextView(context).apply {
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.04f
            setTextColor(0xFF38BDF8.toInt())
            text = "● BUFFERING"
        }
        rateReadout = TextView(context).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFE5E7EB.toInt())
            gravity = Gravity.END
            text = "— Mbps"
        }
        header.addView(lookBadge, LayoutParams(0, -2, 1f))
        header.addView(rateReadout, LayoutParams(-2, -2))
        addView(header, LayoutParams(-1, -2))

        graph = SparklineView(context)
        addView(graph, LayoutParams(-1, dp(36)).apply {
            topMargin = dp(5)
            bottomMargin = dp(5)
        })

        dropsReadout = TextView(context).apply {
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFD1D5DB.toInt())
            text = "Dropped: 0"
        }
        addView(dropsReadout, LayoutParams(-1, -2))

        metaReadout = TextView(context).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(0xB8E5E7EB.toInt())
            maxLines = 2
        }
        addView(metaReadout, LayoutParams(-1, -2).apply { topMargin = dp(2) })

        delaySection = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = GONE
        }
        delayHeader = TextView(context).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFF2F1EC.toInt())
            text = "Viewers behind: 45s"
        }
        delaySection.addView(delayHeader, LayoutParams(-1, -2).apply { topMargin = dp(6) })

        delayBar = DelayBarView(context)
        delaySection.addView(delayBar, LayoutParams(-1, dp(8)).apply {
            topMargin = dp(4)
            bottomMargin = dp(6)
        })

        clearCacheButton = TextView(context).apply {
            text = "⚡ Clear Cache → 20s"
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(0xD9EF5A00.toInt())
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), 0x44FF8A3D)
            }
            setOnClickListener {
                isEnabled = false
                text = "Clearing cache…"
                onClearCacheClick?.invoke()
                postDelayed({
                    isEnabled = true
                    text = "⚡ Clear Cache → 20s"
                }, 1400L)
            }
        }
        delaySection.addView(clearCacheButton, LayoutParams(-1, -2))
        addView(delaySection, LayoutParams(-1, -2))
    }

    fun reset() {
        history.clear()
        lastLook = StreamLook.BUFFERING
        delaySection.visibility = GONE
        graph.invalidate()
    }

    fun update(hud: LiveHud) {
        val look = hud.streamLook()
        lastLook = look
        if (hud.targetBitrate > 0) targetBitrateBps = hud.targetBitrate.toLong()

        if (hud.statsSampled) {
            if (history.size >= MAX_SAMPLES) history.removeFirst()
            history.addLast(
                Point(
                    bitrateBps = hud.sentBitrate,
                    dropped = hud.droppedThisSample > 0,
                    look = look,
                ),
            )
            graph.invalidate()
        }

        val accent = colorFor(look)
        val icon = when (look) {
            StreamLook.GOOD -> "●"
            StreamLook.DEGRADING -> "▲"
            StreamLook.BAD -> "✕"
            StreamLook.BUFFERING -> "◐"
        }
        lookBadge.text = "$icon ${look.label.uppercase(Locale.ROOT)}"
        lookBadge.setTextColor(accent)

        val sentMbps = if (hud.statsSampled) fmt1(hud.sentBitrate / 1_000_000.0) else "—"
        val targetMbps = fmt1(hud.targetBitrate / 1_000_000.0)
        rateReadout.text = "$sentMbps / ${targetMbps}M"

        val dropColor = when {
            hud.droppedThisSample > 0 || look == StreamLook.BAD -> 0xFFF87171.toInt()
            hud.droppedFrames > 0 || hud.cacheDroppedGops > 0 -> 0xFFFBBF24.toInt()
            else -> 0xFF86EFAC.toInt()
        }
        dropsReadout.setTextColor(dropColor)
        dropsReadout.text = buildString {
            append("Dropped: ${hud.droppedFrames}")
            if (hud.droppedThisSample > 0) append(" (+${hud.droppedThisSample}/s)")
            if (hud.cacheDroppedGops > 0) append(" · Skip ${hud.cacheDroppedGops} GOP")
            if (hud.queuedFrames > 0) append(" · Q ${hud.queuedFrames}")
        }

        val fpsText = if (hud.cameraFps > 0) {
            "Cam ${hud.cameraFps} / Enc ${hud.fps} fps"
        } else {
            "${hud.fps}/${hud.targetFps} fps"
        }
        val resText = if (hud.cameraHeight > 0 && hud.cameraHeight != hud.height) {
            "${hud.cameraHeight}p→${hud.height}p"
        } else {
            "${hud.height}p"
        }
        metaReadout.text = buildString {
            append("$resText · $fpsText")
            if (hud.network.isNotBlank()) append(" · ${hud.network}")
            if (hud.cacheTargetSeconds > 0 && hud.cacheBufferedBytes > 0L) {
                val phoneSec = hud.cacheBufferedMs / 1000.0
                val mb = fmt1(hud.cacheBufferedBytes / (1024.0 * 1024.0))
                append("\nCache ${fmt1(phoneSec)}s/${hud.cacheTargetSeconds}s (${mb}MB)")
            } else if (hud.currentBitrate != hud.targetBitrate) {
                append("\nEnc ${fmt1(hud.currentBitrate / 1_000_000.0)}M")
            }
        }

        val showPcRelayDelay = hud.cacheTargetSeconds > 0 && hud.cacheBufferedBytes == 0L
        if (showPcRelayDelay) {
            delaySection.visibility = VISIBLE
            val phoneSec = (hud.cacheBufferedMs / 1000.0).toInt()
            val hasPlayerTelemetry = hud.viewerDelaySeconds >= 0
            val totalBehindSec = if (hasPlayerTelemetry) {
                hud.viewerDelaySeconds + phoneSec
            } else {
                hud.cacheTargetSeconds + phoneSec
            }
            val targetSec = hud.viewerTargetSeconds.coerceAtLeast(20)
            delayHeader.text = when {
                hasPlayerTelemetry && hud.viewerState == "starting" ->
                    "Starting cache: ${hud.viewerDelaySeconds}s / ${targetSec}s"
                hasPlayerTelemetry && hud.viewerState == "brb" ->
                    "BRB caching: ${hud.viewerDelaySeconds}s / ${targetSec}s"
                hasPlayerTelemetry -> {
                    val queueTag = if (phoneSec >= 1) " (+${phoneSec}s phone)" else ""
                    "Viewers behind: ${totalBehindSec}s$queueTag"
                }
                else -> {
                    val queueTag = if (phoneSec >= 1) " (+${phoneSec}s phone)" else ""
                    "Viewers behind: ~${totalBehindSec}s$queueTag"
                }
            }
            delayBar.setDelay(seconds = totalBehindSec, targetSeconds = targetSec, state = hud.viewerState)
        } else {
            delaySection.visibility = GONE
        }
    }

    private fun colorFor(look: StreamLook): Int = when (look) {
        StreamLook.GOOD -> 0xFF4ADE80.toInt()
        StreamLook.DEGRADING -> 0xFFFBBF24.toInt()
        StreamLook.BAD -> 0xFFF87171.toInt()
        StreamLook.BUFFERING -> 0xFF38BDF8.toInt()
    }

    private fun fmt1(value: Double) = String.format(Locale.US, "%.1f", value)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private inner class DelayBarView(context: Context) : View(context) {
        private var delaySec = 0
        private var targetSec = 45
        private var viewerState = ""

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x26FFFFFF
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat().coerceAtLeast(1f)
            color = 0x66FFFFFF
        }

        fun setDelay(seconds: Int, targetSeconds: Int, state: String) {
            delaySec = seconds.coerceAtLeast(0)
            targetSec = targetSeconds.coerceIn(5, 60)
            viewerState = state
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val radius = h / 2f
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, trackPaint)

            val maxScale = 60f
            val frac = (delaySec / maxScale).coerceIn(0f, 1f)
            val fillW = (w * frac).coerceAtLeast(if (delaySec > 0) h else 0f)
            fillPaint.color = when {
                viewerState == "brb" -> 0xFFF87171.toInt()
                viewerState == "starting" -> 0xFF38BDF8.toInt()
                delaySec <= 25 -> 0xFF4ADE80.toInt()
                delaySec <= 48 -> 0xFFEF5A00.toInt()
                else -> 0xFFF87171.toInt()
            }
            if (fillW > 0f) {
                canvas.drawRoundRect(0f, 0f, fillW, h, radius, radius, fillPaint)
            }
            // Subtle markers at 20s (Clear Cache backup) and 45s (full quality target)
            val x20 = w * (20f / maxScale)
            val x45 = w * (45f / maxScale)
            canvas.drawLine(x20, 0f, x20, h, markerPaint)
            canvas.drawLine(x45, 0f, x45, h, markerPaint)
        }
    }

    private inner class SparklineView(context: Context) : View(context) {
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
            color = 0x44FFFFFF
            pathEffect = DashPathEffect(floatArrayOf(dp(4).toFloat(), dp(3).toFloat()), 0f)
        }
        private val dropDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFEF4444.toInt()
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x33000000
        }
        private val linePath = Path()
        private val fillPath = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val pad = dp(3).toFloat()
            canvas.drawRoundRect(0f, 0f, w, h, dp(6).toFloat(), dp(6).toFloat(), bgPaint)

            val maxBps = maxOf(
                targetBitrateBps * 1.2,
                (history.maxOfOrNull { it.bitrateBps } ?: 0L) * 1.15,
                1_000_000.0,
            )
            val usableH = (h - pad * 2).coerceAtLeast(1f)
            val targetY = (h - pad) - ((targetBitrateBps / maxBps).toFloat().coerceIn(0f, 1f) * usableH)
            canvas.drawLine(pad, targetY, w - pad, targetY, targetPaint)

            val count = history.size
            if (count < 2) return

            val accent = colorFor(lastLook)
            linePaint.color = accent
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                (accent and 0x00FFFFFF) or 0x55000000,
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )

            linePath.reset()
            fillPath.reset()
            val stepX = (w - pad * 2) / (MAX_SAMPLES - 1).coerceAtLeast(1)
            val startX = (w - pad) - (count - 1) * stepX

            history.forEachIndexed { i, point ->
                val x = startX + i * stepX
                val ratio = (point.bitrateBps / maxBps).toFloat().coerceIn(0f, 1f)
                val y = (h - pad) - ratio * usableH
                if (i == 0) {
                    linePath.moveTo(x, y)
                    fillPath.moveTo(x, h - pad)
                    fillPath.lineTo(x, y)
                } else {
                    linePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(startX + (count - 1) * stepX, h - pad)
            fillPath.close()

            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(linePath, linePaint)

            history.forEachIndexed { i, point ->
                if (!point.dropped) return@forEachIndexed
                val x = startX + i * stepX
                val ratio = (point.bitrateBps / maxBps).toFloat().coerceIn(0f, 1f)
                val y = (h - pad) - ratio * usableH
                canvas.drawCircle(x, y, dp(2).toFloat() + 1f, dropDotPaint)
            }
        }
    }

    companion object {
        private const val MAX_SAMPLES = 30
    }
}
