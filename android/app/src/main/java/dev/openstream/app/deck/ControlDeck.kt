package dev.openstream.app.deck

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import dev.openstream.app.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Everything the thumb needs, in one flat panel over the picture. The panel is a single shape that
 * morphs between the dial's curve and a plain sheet, and can be pulled down to leave the picture
 * clear. It fills its parent but only takes touches that land on the panel.
 *
 * Held sideways, the same panel comes from the right edge, under the thumb. "Depth" is the distance
 * from the edge it grows out of: height when upright, width when [side].
 */
internal class ControlDeck @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    lateinit var actions: DeckActions
    val haptics = Haptics(context)

    val dial = DialView(context)
    private var state = DeckState()
    private var rendered = false
    private var rightInset = 0
    private var leftInset = 0
    private var bottomInset = 0
    /** Landscape: the dial stands along the right edge. */
    var side = false
        private set

    // ── Pages ──
    private val pages = HashMap<DeckPage, LinearLayout>()
    private val topPadding = HashMap<DeckPage, Int>()
    private val sources = mutableListOf<SegmentView>()
    private val note = text(14f, 500, R.color.deck_ink_soft).apply { gravity = Gravity.CENTER }
    private val emptyNote = text(14f, 500, R.color.deck_ink_soft).apply {
        gravity = Gravity.CENTER
        text = "Open it on the same Wi-Fi, hotspot or USB cable"
    }
    private val paramRow = LinearLayout(context)
    private val waves = mutableListOf<WaveView>()
    private val lostTitle = text(24f, 600, R.color.deck_ink)
    private val tools = HashMap<DeckTool, KeyView>()
    private val mutes = mutableListOf<KeyView>()
    private val rumbles = mutableListOf<KeyView>()
    private val limiters = mutableListOf<KeyView>()
    private val db = text(34f, 600, R.color.deck_ink).apply { letterSpacing = -0.02f; fontFeatureSettings = "tnum" }
    private val peak = text(14f, 500, R.color.deck_ink_soft).apply { fontFeatureSettings = "tnum" }
    private val inputValue = text(15f, 500, R.color.deck_ink_soft)

    // ── The row that never moves ──
    private val bar = LinearLayout(context)
    private val confirmBar = LinearLayout(context)
    private val levelBars = LevelBars(context)
    val toolsKey = key(R.drawable.deck_tools, "") { toggleSheet(DeckSheet.Tools) }.apply { contentDescription = "All tools" }
    val soundKey = key(0, "") { toggleSheet(DeckSheet.Sound) }.apply {
        contentDescription = "Sound"
        addView(levelBars, LinearLayout.LayoutParams(dp(27), dp(24)))
    }
    val mainKey = KeyView(context, text = "", textSp = 17f, main = true).apply {
        haptics = this@ControlDeck.haptics
        setOnClickListener { pressMain() }
    }
    private val viewKey = key(R.drawable.deck_grid, "View", vertical = true, size = 13f) { actions.onSheet(DeckSheet.View) }
    private var confirming = false

    // ── Panel geometry ──
    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.deck_panel) }
    private val outline = Path()
    private val panelBounds = Rect()
    private val lastPanelBounds = Rect()
    private var arcHeight = 0f
    private var radius = 1f
    private var panelHeight = 0f
    private var arc = 1f
    private var tuck = 0f
    private var morph: ValueAnimator? = null
    private var tuckMotion: ValueAnimator? = null
    var tucked = false
        private set

    // ── Dial ──
    private var params: List<DeckParam> = emptyList()
    private var param = 0
    private var dialPage: DeckPage? = null
    private var dialNames: List<String> = emptyList()

    val sheetOpen get() = state.page.sheet || confirming
    val busy get() = dial.touching || pulling || sheetOpen
    val page get() = state.page
    /** Kept valid in every state so the walkthrough always has something to point at. */
    val controlsRow: View get() = bar

    init {
        setWillNotDraw(false)
        clipChildren = false
        dial.haptics = haptics
        dial.onPick = ::dialPicked
        dial.onTuckedTap = { actions.onTuck(false) }
        dial.onTouchingChanged = { actions.onTouched() }
        addView(dial, LayoutParams(MATCH_PARENT, dp(82), Gravity.TOP))

        page(DeckPage.Empty) { add(emptyNote, WRAP_CONTENT) }
        page(DeckPage.Ready) { add(note, WRAP_CONTENT) }
        page(DeckPage.Live) { add(paramRow, WRAP_CONTENT) }
        page(DeckPage.Tools, top = 14) {
            add(segment(), dp(48))
            gap(12)
            add(row(8,
                tool(DeckTool.Flip, R.drawable.deck_flip, "Flip"), tool(DeckTool.Torch, R.drawable.deck_torch, "Torch"),
                tool(DeckTool.Mirror, R.drawable.deck_mirror, "Mirror"), tool(DeckTool.Rotate, R.drawable.deck_rotate, "Rotate")), dp(60))
            gap(8)
            // There is nothing to black out before the stream, but the picture can be set up.
            val lead = FrameLayout(context).apply {
                addView(tool(DeckTool.BlackOut, R.drawable.deck_black_out, "Black out"))
                addView(tool(DeckTool.Adjust, R.drawable.deck_settings, "Adjust"))
            }
            add(row(8, lead, tool(DeckTool.AeLock, R.drawable.deck_lock, "Lock light"), viewKey,
                tool(DeckTool.Reset, R.drawable.deck_reset, "Reset")), dp(60))
        }
        page(DeckPage.View, top = 14) {
            add(row(8,
                tool(DeckTool.Grid, R.drawable.deck_grid, "Grid"), tool(DeckTool.Center, R.drawable.deck_center, "Center"),
                tool(DeckTool.SafeZone, R.drawable.deck_safe_zone, "Safe zone"), tool(DeckTool.StayOn, R.drawable.deck_stay_on, "Stay on")), dp(60))
        }
        page(DeckPage.Sound, top = 14) {
            val reading = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), 0, dp(4), 0)
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(db); addView(peak)
                }, LinearLayout.LayoutParams(dp(122), WRAP_CONTENT))
                addView(wave(36, 3f, R.color.deck_ink), LinearLayout.LayoutParams(0, dp(56), 1f).apply { marginStart = dp(10) })
            }
            add(reading, WRAP_CONTENT)
            gap(12)
            add(key(R.drawable.deck_mic, "Input") { actions.onInput() }.apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), 0, dp(12), 0)
                addView(inputValue.apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
                addView(android.widget.ImageView(context).apply { setImageResource(R.drawable.deck_chevron_right) }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(6) })
            }, dp(48))
            gap(12)
            add(soundToggles(), dp(48))
        }
        page(DeckPage.Mic, top = 14) {
            add(key(R.drawable.deck_camera, "Turn the camera back on") { actions.onSource(0) }, dp(48))
            gap(12)
            add(soundToggles(), dp(48))
        }
        page(DeckPage.Lost, top = 20) {
            message(lostTitle, "Waiting for OBS to come back. You can leave this open, and the video will pick up by itself.")
            add(row(8, key(0, "Stop trying") { actions.onStopTrying() }, orange("Pick another") { actions.onPickAnother() }), dp(54))
        }

        bar.apply { addView(toolsKey); addView(mainKey); addView(soundKey) }
        confirmBar.apply {
            addView(key(0, "Stay live") { confirm(false) })
            addView(key(0, "End now") { confirm(false); actions.onMain(DeckMain.End) }.apply { on = true; pressEffect = Haptics.Effect.Edge })
            visibility = INVISIBLE
        }
        listOf(bar, confirmBar).forEach { addView(it, LayoutParams(MATCH_PARENT, dp(54), Gravity.BOTTOM)) }
        arrange()
    }

    // ── Building blocks ──

    private fun text(size: Float, weight: Int, colour: Int) = TextView(context).apply {
        textSize = size
        typeface = DeckStyle.face(context, weight)
        setTextColor(context.getColor(colour))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    private fun key(icon: Int, label: String, vertical: Boolean = false, size: Float = 15f, press: () -> Unit) =
        KeyView(context, icon, label, vertical, size).apply {
            haptics = this@ControlDeck.haptics
            setOnClickListener { press(); actions.onTouched() }
        }

    private fun orange(label: String, press: () -> Unit) = KeyView(context, text = label, main = true).apply {
        haptics = this@ControlDeck.haptics
        setOnClickListener { press() }
    }

    private fun tool(tool: DeckTool, icon: Int, label: String): KeyView =
        key(icon, label, vertical = true, size = 13f) { actions.onTool(tool) }.also {
            if (tool == DeckTool.Flip) it.spin = true
            // These flip something. The answer is played once the camera agreed.
            it.toggle = tool !in setOf(DeckTool.Flip, DeckTool.Reset, DeckTool.BlackOut, DeckTool.Adjust)
            tools[tool] = it
        }

    private fun soundToggles(): View {
        fun toggle(label: String, alert: Boolean, list: MutableList<KeyView>, change: (Boolean) -> Unit) =
            KeyView(context, text = label, alert = alert).apply {
                haptics = this@ControlDeck.haptics
                pressEffect = null
                toggle = true
                setOnClickListener {
                    haptics?.play(if (on) Haptics.Effect.Off else Haptics.Effect.On)
                    change(!on)
                }
                list += this
            }
        return row(8, toggle("Mute", true, mutes) { actions.onMute(it) },
            toggle("Rumble cut", false, rumbles) { actions.onRumbleCut(it) },
            toggle("Limiter", false, limiters) { actions.onLimiter(it) })
    }

    private fun wave(bars: Int, wide: Float, colour: Int) = WaveView(context, bars, wide, context.getColor(colour)).also { waves += it }

    private fun segment() = SegmentView(context, listOf("Camera", "Screen", "Mic only")) { actions.onSource(it); actions.onTouched() }
        .also { it.haptics = haptics; sources += it }

    private fun row(gap: Int, vararg views: View) = LinearLayout(context).apply {
        views.forEachIndexed { i, view ->
            addView(view, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { if (i > 0) marginStart = dp(gap) })
        }
    }

    private fun page(page: DeckPage, top: Int = 0, build: LinearLayout.() -> Unit) {
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            topPadding[page] = dp(top)
            build()
            visibility = INVISIBLE
        }
        pages[page] = view
        addView(view, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
    }

    private fun LinearLayout.add(view: View, height: Int) = addView(view, LinearLayout.LayoutParams(MATCH_PARENT, height))
    private fun LinearLayout.gap(height: Int) = addView(Space(context), LinearLayout.LayoutParams(1, dp(height)))
    private fun LinearLayout.message(title: TextView, body: String) {
        title.setPadding(dp(6), 0, dp(6), 0)
        title.letterSpacing = -0.02f
        title.isAccessibilityHeading = true
        add(title, WRAP_CONTENT)
        add(text(16f, 500, R.color.deck_ink_soft).apply {
            text = body
            maxLines = 6
            setLineSpacing(dp(3f), 1f)
            setPadding(dp(6), dp(10), dp(6), dp(22))
        }, WRAP_CONTENT)
    }

    // ── Rendering ──

    fun render(next: DeckState) {
        if (rendered && next == state) return
        val before = state
        val first = !rendered
        state = next
        rendered = true

        sources.forEach { it.select(next.source) }
        mainKey.text = next.main.text
        mainKey.available = next.mainEnabled
        toolsKey.on = next.page == DeckPage.Tools || next.page == DeckPage.View
        viewKey.on = next.grid || next.center || next.safeZone != "Safe zone"
        // A muted microphone stays visible from every page.
        soundKey.alert = next.muted
        soundKey.on = next.muted || next.page == DeckPage.Sound
        soundKey.contentDescription = if (next.muted) "Sound, muted" else "Sound"
        levelBars.colour = context.getColor(if (next.muted) R.color.deck_on_orange else if (soundKey.on) R.color.deck_key else R.color.deck_ink)
        if (confirming && next.main != DeckMain.End) confirm(false)
        note.setTextIfChanged(next.computerNote)
        lostTitle.setTextIfChanged(context.getString(R.string.deck_lost, next.lostName))

        fun show(tool: DeckTool, on: Boolean, available: Boolean = true, label: String? = null) = tools.getValue(tool).let {
            it.on = on
            it.available = available
            if (label != null) it.text = label
        }
        show(DeckTool.Torch, next.torch, next.torchAvailable && next.cameraOn)
        show(DeckTool.Flip, false, next.flipAvailable && next.cameraOn)
        show(DeckTool.Mirror, next.mirror, next.frameAvailable && next.cameraOn)
        show(DeckTool.Rotate, next.rotation != "Rotate", next.frameAvailable && next.cameraOn, next.rotation)
        show(DeckTool.Grid, next.grid)
        show(DeckTool.Center, next.center)
        show(DeckTool.SafeZone, next.safeZone != "Safe zone", label = next.safeZone)
        show(DeckTool.StayOn, next.stayOn)
        show(DeckTool.AeLock, next.aeLock, next.aeLockAvailable && next.cameraOn)
        show(DeckTool.Reset, false, next.cameraOn)
        show(DeckTool.Adjust, false, next.cameraOn)
        tools.getValue(DeckTool.BlackOut).visibility = if (next.connected || next.source == 2) VISIBLE else GONE
        tools.getValue(DeckTool.Adjust).visibility = if (next.connected || next.source == 2) GONE else VISIBLE
        mutes.forEach { it.on = next.muted }
        rumbles.forEach { it.on = next.rumbleCut }
        limiters.forEach { it.on = next.limiter }
        inputValue.setTextIfChanged(next.input)

        dial.valueRoom = dp(if (next.page == DeckPage.Live) 60f else 118f)
        if (first || next.page != before.page) changePage(if (first) null else before.page, next.page)
        updateDial(next)
        dial.scanning = next.page == DeckPage.Empty || next.page == DeckPage.Ready && next.main == DeckMain.Cancel
        if (!first && next.connected && !before.connected) dial.burst()
    }

    private fun changePage(from: DeckPage?, to: DeckPage) {
        val animate = from != null && DeckStyle.motion && isShown
        pages.forEach { (page, view) ->
            view.animate().cancel()
            if (page == to) {
                view.visibility = VISIBLE
                if (animate) {
                    view.alpha = 0f
                    view.slide(tuck + dp(18f))
                    view.animate().alpha(1f).run { if (side) translationX(tuck) else translationY(tuck) }
                        .setStartDelay(50).setDuration(240).setInterpolator(DeckStyle.ease).start()
                } else {
                    view.alpha = 1f
                    view.slide(tuck)
                }
            } else if (view.visibility == VISIBLE) {
                if (animate) {
                    view.animate().alpha(0f).setStartDelay(0).setDuration(110).withEndAction { view.visibility = INVISIBLE }.start()
                } else {
                    view.visibility = INVISIBLE
                }
            }
        }
        fade(bar, to.bar && !confirming, animate)
        fade(confirmBar, to.bar && confirming, animate)
        dial.isEnabled = to.dial
        if (to.dial) dial.visibility = VISIBLE
        requestLayout()
        doOnNextMeasure { movePanel(animate) }
        if (tucked && !to.dial) actions.onTuck(false)
    }

    private fun View.slide(by: Float) { if (side) translationX = by else translationY = by }

    private fun fade(view: View, show: Boolean, animate: Boolean) {
        if (show == (view.visibility == VISIBLE) && view.alpha == 1f) return
        view.animate().cancel()
        if (show) view.visibility = VISIBLE
        if (!animate) { view.alpha = if (show) 1f else 0f; if (!show) view.visibility = INVISIBLE; return }
        view.animate().alpha(if (show) 1f else 0f).setDuration(if (show) 200 else 110).setInterpolator(DeckStyle.ease)
            .withEndAction { if (!show) view.visibility = INVISIBLE }.start()
    }

    private var afterLayout: (() -> Unit)? = null
    private fun doOnNextMeasure(block: () -> Unit) { afterLayout = block }

    private fun depthOf(page: DeckPage): Float {
        val content = if (side) dp(sideDepth(page)) else pages.getValue(page).measuredHeight.toFloat()
        val bar = if (side) dp(SIDE_BAR) + dp(SIDE_GAP) else dp(54f) + dp(BAR_GAP)
        return content + edgeSpace() + (if (page.bar) bar else 0f) + if (page.dial) arcHeight else 0f
    }

    /** How far the panel reaches from the right edge in landscape, for placing things next to it. */
    fun sideDepth(inset: Int) = inset + dp(84f + 92f + SIDE_BAR + SIDE_GAP + 6f).roundToInt()
    fun sheetDepth(inset: Int) = inset + dp(SHEET_WIDTH + SIDE * 2 + SIDE_BAR + SIDE_GAP + 6f).roundToInt()

    private fun sideDepth(page: DeckPage): Float = when {
        page.dial -> 92f
        else -> SHEET_WIDTH + SIDE * 2
    }

    private fun movePanel(animate: Boolean) {
        val height = depthOf(state.page)
        val curve = if (state.page.dial) 1f else 0f
        morph?.cancel()
        if (!animate || panelHeight == 0f) {
            panelHeight = height
            arc = curve
            place()
            return
        }
        val fromHeight = panelHeight
        val fromCurve = arc
        if (fromHeight == height && fromCurve == curve) return
        morph = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DeckStyle.MOVE_MS
            interpolator = DeckStyle.ease
            addUpdateListener {
                val t = it.animatedValue as Float
                panelHeight = fromHeight + (height - fromHeight) * t
                arc = fromCurve + (curve - fromCurve) * t
                place()
            }
            start()
        }
    }

    /** Puts every moving part where the current height, curve and tuck say. */
    private fun place() {
        val front = depth - panelHeight + tuck - dp(DialView.OVERHANG)
        if (side) {
            // Turned about its middle, then moved so that its rim faces the picture.
            val half = (dial.width - dial.height) / 2f
            dial.rotation = -90f
            dial.translationX = front - half
            dial.translationY = half
        } else {
            dial.rotation = 0f
            dial.translationX = 0f
            dial.translationY = front
        }
        dial.alpha = arc
        if (arc == 0f && !state.page.dial) dial.visibility = INVISIBLE
        val most = tuckDistance()
        val open = if (most > 0) (1 - tuck / most).coerceIn(0f, 1f) else 1f
        dial.detail = ((open - 0.45f) / 0.55f).coerceIn(0f, 1f)
        val body = ((open - 0.25f) / 0.75f).coerceIn(0f, 1f)
        pages.getValue(state.page).let { it.slide(tuck); if (tuck > 0f || it.alpha == 1f || pullingOrTucking) it.alpha = body }
        bar.slide(tuck)
        if (bar.visibility == VISIBLE && (tuck > 0f || pullingOrTucking)) bar.alpha = body
        confirmBar.slide(tuck)
        if (confirmBar.visibility == VISIBLE && (tuck > 0f || pullingOrTucking)) confirmBar.alpha = body
        invalidatePanel()
    }

    private fun invalidatePanel() {
        val top = depth - panelHeight + tuck
        if (side) panelBounds.set(deckPanelDamageStart(top, width), 0, width, height)
        else panelBounds.set(0, deckPanelDamageStart(top, height), width, height)
        if (panelBounds.isEmpty) return
        if (lastPanelBounds.isEmpty) {
            invalidate(panelBounds.left, panelBounds.top, panelBounds.right, panelBounds.bottom)
        } else {
            invalidate(
                minOf(panelBounds.left, lastPanelBounds.left),
                minOf(panelBounds.top, lastPanelBounds.top),
                maxOf(panelBounds.right, lastPanelBounds.right),
                maxOf(panelBounds.bottom, lastPanelBounds.bottom),
            )
        }
        lastPanelBounds.set(panelBounds)
    }

    private val pullingOrTucking get() = pulling || tuckMotion?.isRunning == true

    private fun tuckDistance() = if (state.page.dial) (panelHeight - dp(PEEK) - if (side) rightInset else bottomInset).coerceAtLeast(0f) else 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // The curve rises as in the design on phones and stays that low on wider screens.
        val length = if (side) h else w
        arcHeight = minOf(length * 0.187f, dp(84f))
        radius = ((length / 2f) * (length / 2f) + arcHeight * arcHeight) / (2 * arcHeight)
        dial.setRadius(radius)
        // Whatever was moving belongs to the old shape.
        morph?.cancel()
        tuckMotion?.cancel()
        tuck = 0f
        lastPanelBounds.setEmpty()
        doOnNextMeasure { movePanel(false); if (tucked) setTucked(true, animate = false) }
    }

    private val length get() = if (side) height else width
    private val depth get() = if (side) width else height

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wide = MeasureSpec.getSize(widthMeasureSpec) > MeasureSpec.getSize(heightMeasureSpec)
        if (wide != side) { side = wide; arrange() }
        if (side) dial.layoutParams.width = MeasureSpec.getSize(heightMeasureSpec)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Sideways, the note starts right under the name on the dial however many lines it has.
        if (side) listOf(DeckPage.Empty, DeckPage.Ready).forEach { page ->
            pages.getValue(page).let { it.translationY = it.height / 2f + dp(18f) }
        }
        val run = afterLayout
        afterLayout = null
        if (run != null) run()
        else if (morph?.isRunning != true && panelHeight != depthOf(state.page)) movePanel(false)
    }

    override fun onDraw(canvas: Canvas) {
        val top = depth - panelHeight + tuck
        val w = length.toFloat()
        val far = depth.toFloat()
        val corner = dp(24f)
        fun y(x: Float): Float {
            val away = x - w / 2
            val curved = radius - sqrt((radius * radius - away * away).coerceAtLeast(0f))
            val edge = minOf(x, w - x)
            val flat = if (edge < corner) corner - sqrt((corner * corner - (corner - edge) * (corner - edge)).coerceAtLeast(0f)) else 0f
            return top + curved * arc + flat * (1 - arc)
        }
        outline.rewind()
        outline.moveTo(0f, far)
        // Closer points in the corners, where the sheet's outline bends most.
        for (i in 0..CORNER_POINTS) { val x = corner * (1 - sin(Math.PI / 2 * (1 - i / CORNER_POINTS.toDouble()))).toFloat(); outline.lineTo(x, y(x)) }
        for (i in 1..EDGE_POINTS) { val x = corner + (w - 2 * corner) * i / EDGE_POINTS; outline.lineTo(x, y(x)) }
        for (i in CORNER_POINTS downTo 0) { val x = w - corner * (1 - sin(Math.PI / 2 * (1 - i / CORNER_POINTS.toDouble()))).toFloat(); outline.lineTo(x, y(x)) }
        outline.lineTo(w, far)
        outline.close()
        canvas.save()
        if (side) { canvas.translate(0f, height.toFloat()); canvas.rotate(-90f) }
        canvas.drawPath(outline, panel)
        canvas.restore()
    }

    // ── Insets ──

    private fun edgeSpace() = if (side) maxOf(dp(12f), rightInset + dp(6f)) else maxOf(dp(18f), bottomInset + dp(8f))

    fun setInsets(left: Int, right: Int, bottom: Int) {
        if (left == leftInset && right == rightInset && bottom == bottomInset) return
        leftInset = left
        rightInset = right
        bottomInset = bottom
        arrange()
        doOnNextMeasure { movePanel(false); if (tucked) setTucked(true, animate = false) }
    }

    /** Lays the same parts out for the edge the panel grows from. */
    private fun arrange() {
        val space = edgeSpace().roundToInt()
        val barSpace = if (side) dp(SIDE_BAR + SIDE_GAP).roundToInt() else dp(54f + BAR_GAP).roundToInt()
        val turned = if (side) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL

        dial.upright = side
        dial.layoutParams = LayoutParams(MATCH_PARENT, dp(82), Gravity.TOP or Gravity.START)

        fun LinearLayout.fill(sizes: List<Int>) {
            orientation = turned
            gravity = Gravity.CENTER
            sizes.forEachIndexed { i, size ->
                val along = if (size == 0 && side) dp(100) else if (size == 0) 0 else size
                getChildAt(i).layoutParams = LinearLayout.LayoutParams(if (side) MATCH_PARENT else along, if (side) along else MATCH_PARENT, if (size == 0 && !side) 1f else 0f)
                    .apply { if (i > 0) if (side) topMargin = dp(8) else marginStart = dp(8) }
            }
            translationX = 0f
            translationY = 0f
            layoutParams = if (side) LayoutParams(dp(SIDE_BAR).roundToInt(), MATCH_PARENT, Gravity.END).apply { rightMargin = space }
            else LayoutParams(MATCH_PARENT, dp(54), Gravity.BOTTOM).apply { bottomMargin = space; leftMargin = leftInset + dp(SIDE); rightMargin = rightInset + dp(SIDE) }
        }
        bar.fill(listOf(dp(56), 0, dp(56)))
        confirmBar.fill(listOf(0, 0))
        (listOf(mainKey) + (0 until confirmBar.childCount).map { confirmBar.getChildAt(it) as KeyView }).forEach {
            it.label.maxLines = if (side) 2 else 1
            it.label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, if (side) dp(14f) else minOf(sp(17f), dp(19f)))
            val pad = if (side) dp(2) else dp(6)
            it.setPadding(pad, 0, pad, 0)
        }

        pages.forEach { (page, view) ->
            view.translationX = 0f
            view.translationY = 0f
            val named = page == DeckPage.Empty || page == DeckPage.Ready
            val after = space + if (page.bar) barSpace else 0
            view.layoutParams = if (side) {
                val wide = if (named) dp(128f) else dp(sideDepth(page))
                LayoutParams(wide.roundToInt(), WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = after }
            } else {
                LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = after; leftMargin = leftInset; rightMargin = rightInset }
            }
            val edge = if (side && page.dial) 0 else dp(SIDE)
            // The value stands between the marks and the list of controls.
            view.setPadding(if (side && page == DeckPage.Live) dp(26) else edge, if (side) 0 else view.paddingTop.coerceAtLeast(topPadding[page] ?: 0), edge, 0)
        }
        listOf(note, emptyNote).forEach {
            it.gravity = if (side) Gravity.START else Gravity.CENTER
            it.maxLines = if (side) 3 else 1
        }
        // Four tiles share a row, so large text stops growing where a label would be cut.
        (tools.values + viewKey).forEach {
            it.label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, minOf(sp(13f), dp(if (side) 13f else 15f)))
        }
        dial.valueShift = 0f
        arrangeParams()
        requestLayout()
    }

    private fun arrangeParams() {
        paramRow.orientation = if (side) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        for (i in 0 until paramRow.childCount) paramRow.getChildAt(i).layoutParams =
            if (side) LinearLayout.LayoutParams(MATCH_PARENT, dp(40)) else LinearLayout.LayoutParams(0, dp(44), 1f)
    }

    // ── Pull down to clear the picture ──

    fun setTucked(value: Boolean, animate: Boolean = true) {
        if (value && !state.page.dial) return
        tucked = value
        val goal = if (value) tuckDistance() else 0f
        // Hidden controls must also be hidden from screen readers.
        val spoken = if (value) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        (pages.values + bar + confirmBar).forEach { it.importantForAccessibility = spoken }
        tuckMotion?.cancel()
        if (tuck == goal) { place(); return }
        if (!animate || !DeckStyle.motion || !isShown) { tuck = goal; place(); return }
        tuckMotion = ValueAnimator.ofFloat(tuck, goal).apply {
            duration = DeckStyle.MOVE_MS
            interpolator = DeckStyle.ease
            addUpdateListener { tuck = it.animatedValue as Float; place() }
            start()
        }
    }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var tuckAtDown = 0f
    /** Distance along the way the panel is pulled, and across it. */
    private fun MotionEvent.pull() = if (side) x else y
    private fun MotionEvent.across() = if (side) height - y else x
    private var pulling = false
    private var tracker: VelocityTracker? = null

    private fun onPanel(event: MotionEvent): Boolean {
        val top = depth - panelHeight + tuck
        if (event.pull() < top) return false
        return arc < 0.5f || hypot(event.across() - length / 2f, event.pull() - top - radius) <= radius
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = event.across(); downY = event.pull(); tuckAtDown = tuck; pulling = false }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.across() - downX
                val dy = event.pull() - downY
                if (!pulling && abs(dy) > slop * 1.5f && abs(dy) > abs(dx) * 1.4f && canPull()) startPull(event)
            }
        }
        return pulling
    }

    private fun canPull() = !confirming && (state.page.dial || state.page.sheet)

    private fun startPull(event: MotionEvent) {
        pulling = true
        downY = event.pull()
        tuckMotion?.cancel()
        tuckAtDown = tuck
        tracker = VelocityTracker.obtain().apply { addMovement(event) }
        actions.onTouched()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility") // The gesture has buttons for the same thing.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return onPanel(event)
            MotionEvent.ACTION_MOVE -> {
                if (!pulling && abs(event.pull() - downY) > slop * 1.5f && canPull()) startPull(event)
                if (pulling) {
                    tracker?.addMovement(event)
                    val wanted = tuckAtDown + event.pull() - downY
                    val most = if (state.page.dial) tuckDistance() else dp(120f)
                    tuck = if (wanted < 0) wanted * 0.12f else if (wanted > most) most + (wanted - most) * 0.12f else wanted
                    place()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (pulling) {
                val speed = tracker?.run { computeCurrentVelocity(1000); if (side) xVelocity else yVelocity } ?: 0f
                tracker?.recycle()
                tracker = null
                pulling = false
                val most = if (state.page.dial) tuckDistance() else dp(120f)
                val down = if (abs(speed) > dp(500f)) speed > 0 else tuck > most / 2
                haptics.play(Haptics.Effect.Press)
                if (state.page.dial) {
                    if (down != tucked) actions.onTuck(down)
                    setTucked(down)
                } else {
                    setTucked(false)
                    if (down) actions.onSheet(DeckSheet.None)
                }
            }
        }
        return true
    }

    // ── Main key ──

    private fun toggleSheet(sheet: DeckSheet) {
        val next = when {
            sheet == DeckSheet.Tools && state.page == DeckPage.View -> DeckSheet.Tools
            sheet == DeckSheet.Tools && state.page == DeckPage.Tools || sheet == DeckSheet.Sound && state.page == DeckPage.Sound -> DeckSheet.None
            else -> sheet
        }
        actions.onSheet(next)
    }

    private fun pressMain() {
        if (state.main == DeckMain.End) confirm(true) else actions.onMain(state.main)
        actions.onTouched()
    }

    private val giveUpConfirm = Runnable { confirm(false) }

    private fun confirm(ask: Boolean) {
        removeCallbacks(giveUpConfirm)
        if (confirming == ask) return
        confirming = ask
        val animate = DeckStyle.motion && isShown
        fade(bar, !ask, animate)
        fade(confirmBar, ask, animate)
        if (ask) {
            postDelayed(giveUpConfirm, CONFIRM_MS)
            confirmBar.getChildAt(0).sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
        }
    }

    // ── Dial contents ──

    /** Only what this camera can really change is offered. */
    fun setParams(all: List<DeckParam>) {
        val chosen = params.getOrNull(param)?.name
        params = all.filter { it.supported }.ifEmpty { all.take(1) }
        param = params.indexOfFirst { it.name == chosen }.coerceAtLeast(0)
        if ((0 until paramRow.childCount).map { (paramRow.getChildAt(it) as ParamKey).name } != params.map { it.name }) {
            paramRow.removeAllViews()
            params.forEachIndexed { i, entry ->
                paramRow.addView(ParamKey(context, entry.name).apply {
                    haptics = this@ControlDeck.haptics
                    setOnClickListener { selectParam(i) }
                })
            }
            arrangeParams()
        }
        dialPage = null
        updateDial(state)
        syncParams(force = true)
    }

    /** Tapping the zoom key again walks through the lenses. */
    var onZoomAgain: (() -> Unit)? = null

    private fun selectParam(i: Int) {
        val entry = params[i]
        actions.onTouched()
        haptics.play(Haptics.Effect.Press)
        if (i == param) { if (entry.name == "Zoom") onZoomAgain?.invoke(); return }
        param = i
        dial.show(entry.name, entry.dial, entry.read(), animate = true)
        syncParams(force = true)
    }

    private fun updateDial(next: DeckState) {
        when (next.page) {
            DeckPage.Ready, DeckPage.Empty -> {
                val names = next.computers.map { it.name }.ifEmpty { listOf(if (next.page == DeckPage.Empty) "Looking for OBS" else "OBS") }
                if (dialPage != DeckPage.Ready || names != dialNames) {
                    dial.show("Choose a computer", DialScales.computers(names), next.computer, animate = dialPage != null)
                    dialNames = names
                } else {
                    dial.follow(next.computer)
                }
                dialPage = DeckPage.Ready
            }
            DeckPage.Live -> {
                val entry = params.getOrNull(param) ?: return
                if (dialPage != DeckPage.Live) dial.show(entry.name, entry.dial, entry.read(), animate = dialPage != null)
                dialPage = DeckPage.Live
            }
            else -> Unit
        }
    }

    private fun dialPicked(index: Int) {
        if (state.page == DeckPage.Live) {
            val entry = params.getOrNull(param) ?: return
            entry.write(index)
            (paramRow.getChildAt(param) as? ParamKey)
                ?.show(entry.dial.ticks[index].value, index != entry.home, selected = true)
        } else if (state.page == DeckPage.Ready) {
            actions.onComputer(index)
        }
        actions.onTouched()
    }

    /** Shows what the camera is really set to, including changes made from OBS. */
    fun syncParams(force: Boolean = false) {
        if (params.isEmpty() || paramRow.childCount != params.size) return
        params.forEachIndexed { i, entry ->
            if (i == param && !force && !dial.settled) return@forEachIndexed
            val at = entry.read().coerceIn(0, entry.dial.last)
            (paramRow.getChildAt(i) as ParamKey).show(entry.dial.ticks[at].value, at != entry.home, i == param)
            if (i == param && state.page == DeckPage.Live && dialPage == DeckPage.Live) dial.follow(at)
        }
    }

    // ── Sound ──

    fun level(rmsDb: Double?, peakDb: Double) {
        val level = if (rmsDb == null) 0f else ((60 + rmsDb) / 60).toFloat().coerceIn(0f, 1f)
        levelBars.level(level)
        // Room noise stays still. Speech fills most of the range.
        dial.level(if (rmsDb == null || state.muted) 0f else ((rmsDb + 50) / 38).toFloat().coerceIn(0f, 1f))
        if (state.page != DeckPage.Sound) return
        val top = if (rmsDb == null) 0f else ((60 + peakDb) / 60).toFloat().coerceIn(0f, 1f)
        waves.forEach { it.push(top) }
        db.setTextIfChanged(levelText(rmsDb))
        peak.setTextIfChanged(if (rmsDb == null) "No sound yet" else "Peak ${levelText(peakDb)}")
    }

    companion object {
        const val SIDE = 14
        const val BAR_GAP = 17f
        private const val PEEK = 40f
        private const val SIDE_BAR = 72f
        private const val SIDE_GAP = 10f
        private const val SHEET_WIDTH = 296f
        private const val CORNER_POINTS = 12
        private const val EDGE_POINTS = 40
        private const val CONFIRM_MS = 6_000L

        fun levelText(value: Double?): String {
            if (value == null || value <= -60) return "−∞ dB"
            val whole = value.roundToInt()
            return String.format(Locale.ROOT, if (whole < 0) "−%d dB" else "%d dB", abs(whole))
        }
    }
}

internal fun deckPanelDamageStart(top: Float, extent: Int): Int = top.toInt().coerceIn(0, extent)

internal fun shouldRefreshDeckCameraParams(page: DeckPage, controlsVisible: Boolean): Boolean =
    controlsVisible && page == DeckPage.Live

private fun TextView.setTextIfChanged(value: CharSequence) {
    if (!TextUtils.equals(text, value)) text = value
}

@Suppress("NOTHING_TO_INLINE")
private inline fun LinearLayout.addView(view: View, width: Int, height: Int) =
    addView(view, LinearLayout.LayoutParams(width, height) as ViewGroup.LayoutParams)
