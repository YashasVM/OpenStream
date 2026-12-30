package dev.openstream.app.deck

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.openstream.app.R

/** Sinks a little under the finger and springs back. */
internal fun View.springPress(down: Boolean) {
    if (!DeckStyle.motion) { scaleX = 1f; scaleY = 1f; return }
    animate().scaleX(if (down) 0.955f else 1f).scaleY(if (down) 0.955f else 1f)
        .setDuration(if (down) 70L else 260L)
        .setInterpolator(if (down) DeckStyle.ease else OvershootInterpolator(2.2f)).start()
}

/** A flat key. [on] turns it black, or orange when [alert] is set. */
internal open class KeyView(
    context: Context,
    icon: Int = 0,
    text: String = "",
    vertical: Boolean = false,
    textSp: Float = 15f,
    alert: Boolean = false,
    private val main: Boolean = false,
    private val clear: Boolean = false,
) : LinearLayout(context) {
    var haptics: Haptics? = null
    var pressEffect: Haptics.Effect? = Haptics.Effect.Press
    /** Announced as a toggle rather than a button. */
    var toggle = false
    /** Turns the icon half a round on every press. */
    var spin = false

    val iconView = ImageView(context)
    val label = TextView(context)
    private val face = GradientDrawable().apply { cornerRadius = dp(12f) }
    private var shade = 0
    private var inkShade = 0
    private var colours: ValueAnimator? = null

    var on = false
        set(value) { if (field != value) { field = value; recolour(true) } }
    var alert = alert
        set(value) { if (field != value) { field = value; recolour(true) } }
    var available = true
        set(value) { if (field != value) { field = value; recolour(true) } }
    var text: CharSequence
        get() = label.text
        set(value) { if (!TextUtils.equals(label.text, value)) { label.text = value; label.visibility = if (value.isEmpty()) GONE else VISIBLE } }

    init {
        orientation = if (vertical) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER
        background = face
        isClickable = true
        isFocusable = true
        iconView.visibility = if (icon == 0) GONE else VISIBLE
        if (icon != 0) iconView.setImageResource(icon)
        iconView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(iconView, LayoutParams(dp(21), dp(21)))
        label.apply {
            typeface = DeckStyle.face(context, 600)
            // Keys have a fixed size, so their labels follow the system text size only part of the way.
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, minOf(sp(textSp), dp(textSp * 1.15f)))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        addView(label, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            if (icon != 0) if (vertical) topMargin = dp(5) else marginStart = dp(9)
        })
        label.visibility = GONE
        this.text = text
        val side = if (vertical) dp(2) else dp(6)
        setPadding(side, 0, side, 0)
        recolour(false)
    }

    protected open fun inkChanged(colour: Int) {
        label.setTextColor(colour)
        iconView.imageTintList = ColorStateList.valueOf(colour)
    }

    /** A fixed background, for keys that show their state in another way. */
    protected open fun backColour(): Int? = null

    fun recolour(animate: Boolean) {
        val back = context.getColor(backColour() ?: when {
            !available -> R.color.deck_key_disabled
            main -> R.color.deck_orange
            on && alert -> R.color.deck_orange
            on -> R.color.deck_ink
            clear -> R.color.os_transparent
            else -> R.color.deck_key
        }).let { if (clear && !on) context.getColor(R.color.deck_panel) and 0xFFFFFF else it }
        val front = context.getColor(when {
            !available -> R.color.deck_ink_disabled
            main || on && alert -> R.color.deck_on_orange
            on -> R.color.deck_key
            else -> R.color.deck_ink
        })
        colours?.cancel()
        if (!animate || !DeckStyle.motion || !isShown) { paint(back, front); return }
        val from = shade
        val fromInk = inkShade
        val blend = ArgbEvaluator()
        colours = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 170L
            interpolator = DeckStyle.ease
            addUpdateListener {
                val t = it.animatedFraction
                paint(blend.evaluate(t, from, back) as Int, blend.evaluate(t, fromInk, front) as Int)
            }
            start()
        }
    }

    private fun paint(back: Int, front: Int) {
        shade = back
        inkShade = front
        face.setColor(back)
        inkChanged(front)
    }

    override fun dispatchSetPressed(pressed: Boolean) = Unit

    override fun setPressed(pressed: Boolean) {
        if (pressed != isPressed) springPress(pressed)
        super.setPressed(pressed)
    }

    override fun performClick(): Boolean {
        pressEffect?.let { haptics?.play(it) }
        if (spin && DeckStyle.motion) iconView.animate().rotationBy(180f).setDuration(420L).setInterpolator(DeckStyle.ease).start()
        return super.performClick()
    }

    override fun getAccessibilityClassName(): CharSequence =
        if (toggle) "android.widget.ToggleButton" else "android.widget.Button"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (toggle) {
            info.isCheckable = true
            @Suppress("DEPRECATION")
            info.isChecked = on
        }
    }
}

/** A camera setting's name. The dial shows the value, so only a dot tells that it was changed. */
internal class ParamKey(context: Context, val name: String) : KeyView(context, textSp = 14f, clear = true) {
    private var changed = false
    private var lastValue: String? = null
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.deck_orange) }
    private var dotSize = 0f
    private var dotMotion: ValueAnimator? = null
    /** The base class paints itself before this one is built. */
    private var built = false

    init {
        built = true
        pressEffect = null
        setWillNotDraw(false)
        text = name
        // Seven names share one row.
        label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, minOf(sp(14f), dp(14f)))
        setPadding(0, 0, 0, 0)
        recolour(false)
    }

    fun show(value: String, changed: Boolean, selected: Boolean) {
        if (!TextUtils.equals(lastValue, value)) { lastValue = value; contentDescription = "$name, $value" }
        isSelected = selected
        on = selected
        if (this.changed == changed) return
        this.changed = changed
        val goal = if (changed) 1f else 0f
        dotMotion?.cancel()
        if (!DeckStyle.motion || !isShown) { dotSize = goal; invalidate(); return }
        dotMotion = ValueAnimator.ofFloat(dotSize, goal).apply {
            duration = 220L
            interpolator = DeckStyle.ease
            addUpdateListener { dotSize = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    // Chosen by weight and ink alone, so the row stays quiet.
    override fun backColour() = R.color.deck_panel

    override fun inkChanged(colour: Int) {
        if (!built) return
        label.setTextColor(context.getColor(if (on) R.color.deck_ink else R.color.deck_ink_auto))
        label.typeface = DeckStyle.face(context, if (on) 700 else 500)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dotSize > 0f) canvas.drawCircle(width / 2f, label.bottom + dp(6f), dp(2f) * dotSize, dot)
    }
}

/** Three choices with a black marker that slides between them. */
internal class SegmentView(context: Context, private val names: List<String>, private val pick: (Int) -> Unit) : FrameLayout(context) {
    var haptics: Haptics? = null
    var selected = 0
        private set
    private val marker = View(context).apply {
        background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(context.getColor(R.color.deck_ink)) }
    }
    private val row = LinearLayout(context)

    init {
        background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(context.getColor(R.color.deck_key)) }
        addView(marker, LayoutParams(0, MATCH_PARENT))
        addView(row, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        names.forEachIndexed { i, name ->
            row.addView(TextView(context).apply {
                text = name
                textSize = 15f
                typeface = DeckStyle.face(context, 600)
                gravity = Gravity.CENTER
                maxLines = 1
                isFocusable = true
                accessibilityDelegate = object : AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = "android.widget.RadioButton"
                        info.isCheckable = true
                        @Suppress("DEPRECATION")
                        info.isChecked = i == selected
                    }
                }
                setOnClickListener { if (i != selected) haptics?.play(Haptics.Effect.On); pick(i) }
            }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        paint()
    }

    fun select(index: Int) {
        if (index == selected) return
        selected = index
        paint()
        val x = index * width / names.size.toFloat()
        if (DeckStyle.motion && isShown) {
            marker.animate().translationX(x).setDuration(DeckStyle.MOVE_MS).setInterpolator(DeckStyle.ease).start()
        } else {
            marker.translationX = x
        }
    }

    private fun paint() {
        for (i in 0 until row.childCount) (row.getChildAt(i) as TextView)
            .setTextColor(context.getColor(if (i == selected) R.color.deck_key else R.color.deck_ink))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        marker.layoutParams = marker.layoutParams.apply { width = w / names.size }
        marker.translationX = selected * w / names.size.toFloat()
        post { marker.requestLayout() }
    }
}

/** Recent microphone levels as moving bars. Peaks near full scale turn orange. */
internal class WaveView(context: Context, private val bars: Int, private val barDp: Float, private val colour: Int) : View(context) {
    private val levels = FloatArray(bars + 1)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hot = context.getColor(R.color.deck_live)
    private val box = RectF()
    private var shift = 0f
    private val slide = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = LEVEL_MS
        interpolator = null
        addUpdateListener { shift = it.animatedValue as Float; invalidate() }
    }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun push(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        if (isIdleSilence(levels, clamped)) { pause(); return }
        System.arraycopy(levels, 1, levels, 0, levels.lastIndex)
        levels[levels.lastIndex] = clamped
        slide.cancel()
        if (!isShown) return
        if (!DeckStyle.motion) { shift = 1f; invalidate(); return }
        slide.setFloatValues(0f, 1f)
        slide.start()
    }

    fun pause() { if (slide.isRunning) slide.cancel() }

    override fun onVisibilityAggregated(isVisible: Boolean) { super.onVisibilityAggregated(isVisible); if (!isVisible) pause() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); pause() }

    fun clear() {
        if (levels.all { it == 0f }) return
        levels.fill(0f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pitch = (width - dp(barDp)) / (bars - 1)
        val half = dp(barDp) / 2
        levels.forEachIndexed { i, level ->
            val x = (i - shift) * pitch
            if (x < -half || x > width) return@forEachIndexed
            val tall = maxOf(dp(barDp), level * height)
            paint.color = if (level > HOT_LEVEL) hot else colour
            if (i == 0) paint.alpha = (255 * (1 - shift)).toInt()
            if (i == levels.lastIndex) paint.alpha = (255 * shift).toInt()
            box.set(x, (height - tall) / 2, x + half * 2, (height + tall) / 2)
            canvas.drawRoundRect(box, half, half, paint)
        }
    }

    companion object {
        const val LEVEL_MS = 80L
        /** About 5 dB below full scale on the 60 dB range shown. */
        const val HOT_LEVEL = 0.92f

        internal fun isIdleSilence(levels: FloatArray, next: Float): Boolean =
            next <= 0f && levels.all { it == 0f }
    }
}

/** The five small bars on the Sound key. They rise fast and fall slowly. */
internal class LevelBars(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shape = floatArrayOf(0.4f, 0.75f, 1f, 0.62f, 0.85f)
    private val box = RectF()
    private var shown = 0f
    private val ease = ValueAnimator.ofFloat(0f, 0f).apply {
        addUpdateListener { shown = it.animatedValue as Float; invalidate() }
    }
    var colour = context.getColor(R.color.deck_ink)
        set(value) { if (field != value) { field = value; invalidate() } }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun level(value: Float) {
        val next = value.coerceIn(0f, 1f)
        if (!isShown) { pause(); shown = next; return }
        if (kotlin.math.abs(next - shown) < 0.01f) return
        ease.cancel()
        if (!DeckStyle.motion) { shown = next; invalidate(); return }
        ease.setFloatValues(shown, next)
        ease.duration = if (next > shown) 60L else 220L
        ease.start()
    }

    fun pause() { if (ease.isRunning) ease.cancel() }

    override fun onVisibilityAggregated(isVisible: Boolean) { super.onVisibilityAggregated(isVisible); if (!isVisible) pause() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); pause() }

    override fun onDraw(canvas: Canvas) {
        val wide = dp(3f)
        shape.forEachIndexed { i, part ->
            // At rest the bars keep the icon's outline, so the key still reads as sound.
            val tall = height * (part * 0.55f + 0.45f * shown * part).coerceAtLeast(0.15f)
            val x = i * dp(6f)
            paint.color = if (i == shape.lastIndex && colour != context.getColor(R.color.deck_on_orange)) context.getColor(R.color.deck_orange) else colour
            box.set(x, (height - tall) / 2, x + wide, (height + tall) / 2)
            canvas.drawRoundRect(box, wide / 2, wide / 2, paint)
        }
    }
}

/** A switch drawn like the rest of the deck. Name on the left, slider on the right. */
internal class SwitchRow(context: Context, name: String) : LinearLayout(context) {
    var haptics: Haptics? = null
    var onChange: ((Boolean) -> Unit)? = null
    var isChecked = false
        set(value) {
            if (field == value) return
            field = value
            slider.move(value)
        }
    private val slider = Slider(context)

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        isClickable = true
        isFocusable = true
        contentDescription = name
        addView(TextView(context).apply {
            text = name
            textSize = 16f
            typeface = DeckStyle.face(context, 600)
            setTextColor(context.getColor(R.color.deck_ink))
            setPadding(0, dp(8), dp(12), dp(8))
        }, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(slider, LayoutParams(dp(46), dp(28)))
    }

    override fun performClick(): Boolean {
        super.performClick()
        isChecked = !isChecked
        haptics?.play(if (isChecked) Haptics.Effect.On else Haptics.Effect.Off)
        onChange?.invoke(isChecked)
        return true
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Switch"
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        @Suppress("DEPRECATION")
        info.isChecked = isChecked
    }

    private class Slider(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val blend = ArgbEvaluator()
        private var at = 0f
        private var slide: ValueAnimator? = null

        fun move(on: Boolean) {
            slide?.cancel()
            val end = if (on) 1f else 0f
            if (!DeckStyle.motion || !isShown) { at = end; invalidate(); return }
            slide = ValueAnimator.ofFloat(at, end).apply {
                duration = 220L
                interpolator = OvershootInterpolator(1.2f)
                addUpdateListener { at = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val t = at.coerceIn(0f, 1f)
            paint.color = blend.evaluate(t, context.getColor(R.color.deck_toggle_off), context.getColor(R.color.deck_ink)) as Int
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), height / 2f, height / 2f, paint)
            paint.color = context.getColor(R.color.deck_key)
            canvas.drawCircle(dp(14f) + dp(18f) * at, height / 2f, dp(10f), paint)
        }
    }
}
