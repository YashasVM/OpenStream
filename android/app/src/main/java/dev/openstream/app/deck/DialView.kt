package dev.openstream.app.deck

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.animation.AnimationUtils
import dev.openstream.app.R
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * The top of a large flat dial. Drag it, flick it, or tap a mark. It follows the finger, clicks
 * through its stops, and always comes to rest on one.
 */
internal class DialView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var haptics: Haptics? = null
    /** Called for every stop the person passes, on the UI thread. */
    var onPick: ((Int) -> Unit)? = null
    /** Tapped while the deck is tucked away. */
    var onTuckedTap: (() -> Unit)? = null
    var onTouchingChanged: ((Boolean) -> Unit)? = null

    var index = 0
        private set
    var touching = false
        private set
    val settled get() = !touching && !settling

    /** 1 shows labels and value, 0 leaves only ticks and needle. */
    var detail = 1f
        set(value) { if (field != value) { field = value; invalidate() } }

    /** Set when the dial stands on its side, so its words still read level. */
    var upright = false
        set(value) { if (field != value) { field = value; invalidate() } }
    /** Moves the value up to make room for a note, when [upright]. */
    var valueShift = 0f
    /** Room for the value in front of the controls, when [upright]. */
    var valueRoom = 0f

    /** Sends a slow wave out from the needle while something is being waited for. */
    var scanning = false
        set(value) {
            if (field == value) return
            field = value
            if (value) { scanStart = AnimationUtils.currentAnimationTimeMillis(); wake() }
        }
    private var scanStart = 0L
    private var burstStart = 0L
    var ambientPaused = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                heard.fill(0f); heardAt.fill(0L); burstStart = 0L
                removeCallbacks(frame); running = false
            } else if (isShown && (scanning || settling || needle != 0f || reveal < 1f)) {
                if (scanning) scanStart = AnimationUtils.currentAnimationTimeMillis()
                wake()
            }
        }
    private val active get() = isShown && !ambientPaused

    // The last few sound levels. Each one travels outwards along the marks.
    private val heardAt = LongArray(HEARD)
    private val heard = FloatArray(HEARD)
    private var heardNow = 0

    fun level(value: Float) {
        if (!active) return
        val next = if (DeckStyle.motion) value else 0f
        if (next < QUIET && heard.all { it < QUIET }) return
        heardNow = (heardNow + 1) % HEARD
        heardAt[heardNow] = AnimationUtils.currentAnimationTimeMillis()
        heard[heardNow] = if (next < QUIET) 0f else next
        wake()
    }

    /** One bright wave, for the moment the stream goes live. */
    fun burst() {
        if (!DeckStyle.motion || !active) return
        burstStart = AnimationUtils.currentAnimationTimeMillis()
        wake()
    }

    private fun heardAgo(at: Long): Float {
        var newer = heardNow
        for (step in 0 until HEARD - 1) {
            val older = (newer + HEARD - 1) % HEARD
            if (heardAt[newer] <= at) return heard[newer]
            if (heardAt[older] in 1..at) {
                val t = (at - heardAt[older]).toFloat() / (heardAt[newer] - heardAt[older]).coerceAtLeast(1)
                return heard[older] + (heard[newer] - heard[older]) * t.coerceIn(0f, 1f)
            }
            newer = older
        }
        return 0f
    }

    /** How much the mark [away] degrees from the needle is moved right now, from 0 to 1. */
    private fun energy(away: Float, now: Long): Float {
        var sum = heardAgo(now - WaveView.LEVEL_MS - (away * 14f).toLong()) * (1f - away / 60f)
        if (scanning) {
            val front = (now - scanStart) % SCAN_MS / SCAN_MS.toFloat() * 52f
            sum += 0.42f * bump((away - front) / 4.5f)
        }
        val since = now - burstStart
        if (since in 0 until BURST_MS) sum += bump((away - since / BURST_MS.toFloat() * 60f) / 7f)
        return sum.coerceIn(0f, 1f)
    }

    private fun bump(x: Float) = kotlin.math.exp(-x * x)

    private val restless get() = shouldRunAmbient(
        active, DeckStyle.motion, scanning, AnimationUtils.currentAnimationTimeMillis(),
        burstStart, heard.any { it >= QUIET }, heardAt[heardNow],
    )

    private var scale = DialScale(listOf(DialTick("", 0f)))
    private var title: CharSequence = ""

    private val ink = context.getColor(R.color.deck_ink)
    private val soft = context.getColor(R.color.deck_ink_soft)
    private val quiet = context.getColor(R.color.deck_tick)
    private val orange = context.getColor(R.color.deck_orange)
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = DeckStyle.face(context, 600); textSize = sp(13f); textAlign = Paint.Align.CENTER
    }
    private val valuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = DeckStyle.face(context, 600); textSize = sp(28f); textAlign = Paint.Align.CENTER
        letterSpacing = -0.02f; fontFeatureSettings = "tnum"
    }
    private val box = RectF()

    private var radius = 1f
    private val rim get() = dp(OVERHANG)

    // Everything below is in degrees of dial rotation.
    private var position = 0f
    private var target = 0f
    private var velocity = 0f
    private var settling = false
    private var fromPerson = false
    private var landed = false
    private var atEdge = false
    private var needle = 0f
    private var needleSpeed = 0f
    private var reveal = 1f
    private var running = false
    private var lastFrame = 0L

    init {
        isFocusable = true
        isClickable = true
    }

    fun setRadius(value: Float) {
        if (radius == value) return
        radius = value
        invalidate()
    }

    /** Swaps the marks. The new dial turns into place instead of appearing. */
    fun show(name: CharSequence, next: DialScale, at: Int, animate: Boolean) {
        val direction = if (at >= index) 1f else -1f
        title = name
        scale = next
        index = at.coerceIn(0, next.last)
        contentDescription = name
        touching = false
        fromPerson = false
        velocity = 0f
        target = next.angleOf(index)
        if (animate && DeckStyle.motion && isShown) {
            position = target - 16f * direction
            reveal = 0f
            settling = true
            landed = true
            wake()
        } else {
            position = target
            reveal = 1f
            settling = false
            invalidate()
        }
        describeState()
    }

    /** Follows a change made elsewhere, such as from OBS or a pinch. */
    fun follow(at: Int) {
        val next = at.coerceIn(0, scale.last)
        if (touching || next == index && settled) return
        if (settling && fromPerson) return
        settleTo(next, person = false)
    }

    private fun settleTo(next: Int, person: Boolean) {
        fromPerson = person
        target = scale.angleOf(next)
        landed = false
        if (!DeckStyle.motion || !isShown) {
            position = target
            settling = false
            velocity = 0f
            report(next)
            invalidate()
            return
        }
        settling = true
        wake()
    }

    private fun wake() {
        if (running || !active) return
        running = true
        lastFrame = AnimationUtils.currentAnimationTimeMillis()
        postOnAnimation(frame)
    }

    private val frame: Runnable = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || !active) { running = false; return }
            val now = AnimationUtils.currentAnimationTimeMillis()
            val dt = ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.034f)
            lastFrame = now
            if (settling) {
                val h = dt / SUBSTEPS
                repeat(SUBSTEPS) {
                    velocity += (-STIFFNESS * (position - target) - DAMPING * velocity) * h
                    position += velocity * h
                }
                val goal = scale.nearest(target)
                val near = scale.nearest(position)
                // Overshoot at the end of the spring must not count as another stop.
                if (near == goal) landed = true
                report(if (landed) goal else near)
                if (abs(position - target) < 0.02f && abs(velocity) < 0.6f) {
                    position = target
                    velocity = 0f
                    settling = false
                    if (fromPerson) sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
                    fromPerson = false
                }
            }
            val h = dt / SUBSTEPS
            repeat(SUBSTEPS) {
                needleSpeed += (-900f * needle - 26f * needleSpeed) * h
                needle += needleSpeed * h
            }
            if (abs(needle) < 0.02f && abs(needleSpeed) < 1f) { needle = 0f; needleSpeed = 0f }
            if (reveal < 1f) reveal = (reveal + dt / 0.22f).coerceAtMost(1f)
            invalidate()
            if (settling || needle != 0f || reveal < 1f || restless) postOnAnimation(this) else running = false
        }
    }

    private fun report(next: Int) {
        if (next == index) return
        val forward = next > index
        // A computer list has no neighbouring value, but every crossed mark still counts.
        val crossed = if (forward) index + 1..next else next until index
        index = next
        describeState()
        if (!fromPerson && !touching) return
        haptics?.play(if (crossed.any { scale.ticks[it].major }) Haptics.Effect.Major else Haptics.Effect.Step)
        if (DeckStyle.motion) {
            needleSpeed += if (forward) -90f else 90f
            needleSpeed = needleSpeed.coerceIn(-140f, 140f)
            wake()
        }
        onPick?.invoke(next)
    }

    // ── Touch ──

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var tracker: VelocityTracker? = null
    private var downX = 0f
    private var downRaw = 0f
    private var dragging = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // The corners above the curve belong to the picture.
                if (hypot(event.x - width / 2f, event.y - rim - radius) > radius + dp(14f)) return false
                tracker?.recycle()
                tracker = VelocityTracker.obtain().apply { addMovement(event) }
                downX = event.x
                downRaw = position
                dragging = false
                atEdge = false
                settling = false
                velocity = 0f
                setTouching(true)
                isPressed = true
            }
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(event)
                if (!dragging && abs(event.x - downX) > slop) {
                    dragging = true
                    downX = event.x
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging) turnTo(downRaw - Math.toDegrees(((event.x - downX) / radius).toDouble()).toFloat())
            }
            MotionEvent.ACTION_UP -> {
                isPressed = false
                if (dragging) release() else { setTouching(false); tapX = event.x; performClick() }
                tracker?.recycle()
                tracker = null
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                setTouching(false)
                tracker?.recycle()
                tracker = null
                settleTo(index, person = false)
            }
        }
        return true
    }

    private var tapX = Float.NaN

    override fun performClick(): Boolean {
        super.performClick()
        val x = tapX
        tapX = Float.NaN
        if (detail < 0.5f) { onTuckedTap?.invoke(); return true }
        if (!x.isNaN()) {
            val angle = Math.toDegrees(atan2(x - width / 2f, radius - dp(20f)).toDouble()).toFloat()
            settleTo(scale.nearest(position + angle), person = true)
        }
        return true
    }

    private fun turnTo(raw: Float) {
        val low = scale.ticks.first().angle
        val high = scale.ticks.last().angle
        val beyond = if (raw < low) raw - low else if (raw > high) raw - high else 0f
        position = if (beyond != 0f) {
            (if (beyond < 0) low else high) + beyond * 0.3f
        } else {
            detent(raw)
        }
        if (beyond != 0f && !atEdge) haptics?.play(Haptics.Effect.Edge)
        atEdge = beyond != 0f
        report(scale.nearest(position))
        invalidate()
    }

    /** Pulls the dial slightly towards the closest stop, like a sprung click wheel. */
    private fun detent(raw: Float): Float {
        val at = scale.nearest(raw)
        val centre = scale.angleOf(at)
        val away = raw - centre
        val neighbour = if (away >= 0) at + 1 else at - 1
        if (away == 0f || neighbour !in 0..scale.last) return raw
        val half = abs(scale.angleOf(neighbour) - centre) / 2
        return centre + sign(away) * half * (abs(away) / half).coerceAtMost(1f).pow(1.5f)
    }

    private fun release() {
        val speed = tracker?.run {
            computeCurrentVelocity(1000, ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat())
            xVelocity
        } ?: 0f
        velocity = -Math.toDegrees((speed / radius).toDouble()).toFloat()
        val coast = position + velocity * COAST_S
        setTouching(false)
        settleTo(scale.nearest(coast), person = true)
    }

    private fun setTouching(value: Boolean) {
        if (touching == value) return
        touching = value
        onTouchingChanged?.invoke(value)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) { removeCallbacks(frame); running = false; heard.fill(0f); heardAt.fill(0L); burstStart = 0L }
        else if (active && (scanning || settling || needle != 0f || reveal < 1f)) wake()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(frame)
        running = false
        if (settling) { position = target; velocity = 0f; settling = false }
        needle = 0f
        needleSpeed = 0f
        reveal = 1f
    }

    // ── Drawing ──

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = rim + radius
        val widest = Math.toDegrees(kotlin.math.asin((cx / radius).coerceAtMost(1f).toDouble())).toFloat()
        val from = minOf(scale.origin, index)
        val to = maxOf(scale.origin, index)
        val tickTop = rim + dp(8f)
        val halfTick = dp(1f)
        val labelBase = rim + dp(25f) - labelPaint.ascent()
        val now = AnimationUtils.currentAnimationTimeMillis()
        // Dots carry the rim on where the scale has no marks, so there is always something to move.
        var dot = ceil((position - widest) / DOT_GAP).toInt()
        while (dot * DOT_GAP <= position + widest) {
            val at = dot++ * DOT_GAP
            if (abs(scale.angleOf(scale.nearest(at)) - at) < DOT_GAP * 0.7f) continue
            val away = abs(at - position)
            val push = energy(away, now)
            canvas.save()
            canvas.rotate(at - position, cx, cy)
            mark.color = blend(quiet, ink, push)
            mark.alpha = (255 * ((widest - away) / 6f).coerceIn(0f, 1f) * (0.55f + 0.45f * push)).toInt()
            box.set(cx - halfTick, tickTop + dp(3f) - dp(3f) * push, cx + halfTick, tickTop + dp(5f) + dp(13f) * push)
            canvas.drawRoundRect(box, halfTick, halfTick, mark)
            canvas.restore()
        }
        scale.ticks.forEachIndexed { i, tick ->
            val angle = tick.angle - position
            if (abs(angle) > widest) return@forEachIndexed
            val rimFade = ((widest - abs(angle)) / 6f).coerceIn(0f, 1f) * reveal
            canvas.save()
            canvas.rotate(angle, cx, cy)
            val filled = scale.origin >= 0 && from != to && i in from..to
            val push = energy(abs(angle), now)
            mark.color = if (filled) orange else if (tick.major) ink else blend(quiet, ink, push)
            mark.alpha = (255 * rimFade).toInt()
            // Marked stops only grow outwards, clear of their own label.
            box.set(cx - halfTick, tickTop - dp(4f) * push, cx + halfTick, tickTop + if (tick.major) dp(14f) else dp(9f) + dp(9f) * push)
            canvas.drawRoundRect(box, halfTick, halfTick, mark)
            if (tick.major) {
                val clear = ((abs(angle) - scale.clearance * 0.75f) / (scale.clearance * 0.25f + 1f)).coerceIn(0f, 1f)
                val far = ((33f - abs(angle)) / 4f).coerceIn(0f, 1f)
                val alpha = clear * far * detail * reveal
                if (alpha > 0.01f) {
                    labelPaint.color = soft
                    labelPaint.alpha = (255 * alpha).toInt()
                    if (upright) {
                        labelPaint.textAlign = Paint.Align.LEFT
                        canvas.rotate(90f - angle, cx, rim + dp(28f))
                        canvas.drawText(tick.label, cx, rim + dp(28f) - (labelPaint.ascent() + labelPaint.descent()) / 2, labelPaint)
                    } else {
                        labelPaint.textAlign = Paint.Align.CENTER
                        canvas.drawText(tick.label, cx, labelBase, labelPaint)
                    }
                }
            }
            canvas.restore()
        }
        if (detail > 0.01f) {
            valuePaint.color = ink
            valuePaint.alpha = (255 * detail).toInt()
            val room = if (upright) valueRoom else radius * 0.62f
            // Long names get smaller before they get cut.
            valuePaint.textSize = sp(if (upright) 24f else 28f)
            val wide = valuePaint.measureText(scale.ticks[index].value)
            if (wide > room) valuePaint.textSize *= (room / wide * 0.99f).coerceAtLeast(0.6f)
            val text = TextUtils.ellipsize(scale.ticks[index].value, valuePaint, room, TextUtils.TruncateAt.END)
            if (upright) {
                valuePaint.textAlign = Paint.Align.LEFT
                canvas.save()
                canvas.rotate(90f, cx, rim + dp(VALUE_IN))
                canvas.drawText(text, 0, text.length, cx, rim + dp(VALUE_IN) - valueShift - (valuePaint.ascent() + valuePaint.descent()) / 2, valuePaint)
                canvas.restore()
            } else {
                valuePaint.textAlign = Paint.Align.CENTER
                canvas.drawText(text, 0, text.length, cx, rim + dp(42f) - valuePaint.ascent() * 0.94f, valuePaint)
            }
        }
        mark.color = orange
        mark.alpha = 255
        canvas.save()
        canvas.rotate(needle, cx, rim + dp(40f))
        box.set(cx - dp(2f), 0f, cx + dp(2f), dp(30f) + dp(6f) * energy(0f, now))
        canvas.drawRoundRect(box, dp(2f), dp(2f), mark)
        canvas.restore()
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        if (t <= 0f) return from
        fun part(shift: Int) = ((from ushr shift and 255) + ((to ushr shift and 255) - (from ushr shift and 255)) * t).toInt() shl shift
        return part(24) or part(16) or part(8) or part(0)
    }

    // ── Accessibility and keys ──

    private fun describeState() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) stateDescription = scale.ticks[index].value
        else contentDescription = "$title, ${scale.ticks[index].value}"
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.SeekBar"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        @Suppress("DEPRECATION")
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0f, scale.last.toFloat(), index.toFloat(),
        )
        if (index < scale.last) info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (index > 0) info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityAction.ACTION_SET_PROGRESS)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val next = when (action) {
            AccessibilityAction.ACTION_SCROLL_FORWARD.id -> index + 1
            AccessibilityAction.ACTION_SCROLL_BACKWARD.id -> index - 1
            AccessibilityAction.ACTION_SET_PROGRESS.id ->
                arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)?.toInt() ?: return false
            else -> return super.performAccessibilityAction(action, arguments)
        }
        return step(next)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> step(index - 1)
        KeyEvent.KEYCODE_DPAD_RIGHT -> step(index + 1)
        else -> false
    } || super.onKeyDown(keyCode, event)

    private fun step(next: Int): Boolean {
        if (next !in 0..scale.last || next == index) return false
        settleTo(next, person = true)
        return true
    }

    companion object {
        /** How far the needle stands above the rim, in dp. */
        const val OVERHANG = 8f
        /** From the rim to the value, when [upright]. */
        const val VALUE_IN = 42f
        private const val HEARD = 16
        private const val QUIET = 0.03f
        private const val SCAN_MS = 1_900L
        private const val BURST_MS = 900L
        private const val DOT_GAP = 3f
        private const val SUBSTEPS = 4
        private const val STIFFNESS = 230f
        private val DAMPING = 2 * 0.84f * sqrt(STIFFNESS)
        private const val COAST_S = 0.2f

        internal fun shouldRunAmbient(shown: Boolean, motion: Boolean, scanning: Boolean, nowMs: Long, burstStartMs: Long, hasLoud: Boolean, lastHeardMs: Long): Boolean =
            shown && motion && (scanning || burstStartMs > 0L && nowMs - burstStartMs in 0 until BURST_MS || hasLoud && nowMs - lastHeardMs < 1_200)
    }
}
