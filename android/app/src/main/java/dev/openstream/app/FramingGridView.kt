package dev.openstream.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Preview-only sibling of the camera SurfaceView. No encoder surface is involved. */
class FramingGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = density
        style = Paint.Style.STROKE
    }
    private var thirds = false
    private var safeZone = SafeZone.OFF
    private var crosshair = false

    internal fun configure(grid: Boolean, zone: SafeZone, center: Boolean) {
        thirds = grid
        safeZone = zone
        crosshair = center
        invalidate()
    }

    internal val enabledGuides get() = thirds || safeZone != SafeZone.OFF || crosshair

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (thirds) {
            paint.color = 0x24F2F1EC
            for (i in 1..2) {
                val x = w * i / 3
                val y = h * i / 3
                canvas.drawLine(x, 0f, x, h, paint)
                canvas.drawLine(0f, y, w, y, paint)
            }
        }
        paint.color = 0xCCFFFFFF.toInt()
        safeZone.bounds(w, h)?.let {
            val inset = density / 2
            canvas.drawRect(it.left + inset, it.top + inset, it.right - inset, it.bottom - inset, paint)
        }
        if (crosshair) {
            val radius = 10 * density
            canvas.drawLine(w / 2 - radius, h / 2, w / 2 + radius, h / 2, paint)
            canvas.drawLine(w / 2, h / 2 - radius, w / 2, h / 2 + radius, paint)
        }
    }
}
