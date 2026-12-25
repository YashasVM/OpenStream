package dev.openstream.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/**
 * In-app interactive spotlight walkthrough overlay.
 * Highlights live UI elements with a smoothly animated rounded cutout and floating tooltip card.
 */
class SpotlightTourOverlay(context: Context) : FrameLayout(context) {

    data class Step(
        val targetView: () -> View?,
        val title: String,
        val description: String,
        val nextLabel: String = "Next →",
        val paddingDp: Float = 8f,
        val cornerRadiusDp: Float = 16f,
        val onBeforeShow: (() -> Unit)? = null,
    )

    private val density = resources.displayMetrics.density
    private val smoothOut = PathInterpolator(0.16f, 1f, 0.3f, 1f)
    private val morphInterp = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC070709")
    }
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#44EF5A00")
        strokeWidth = 5f * density
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#EF5A00")
        strokeWidth = 1.6f * density
    }

    private val currentRect = RectF()
    private val targetRect = RectF()
    private var currentRadius = 16f * density
    private var hasCutout = false
    private var morphAnimator: ValueAnimator? = null

    private var steps: List<Step> = emptyList()
    private var currentIndex = 0
    private var globalOffset = 0
    private var globalTotal = 0
    private var onComplete: (() -> Unit)? = null
    private var onSkip: (() -> Unit)? = null

    private val tooltipCard: LinearLayout
    private val bodyScroll: ScrollView
    private val badgeText: TextView
    private val skipBtn: TextView
    private val titleText: TextView
    private val descText: TextView
    private val dotsRow: LinearLayout
    private val backBtn: TextView
    private val nextBtn: TextView
    private val dotViews = mutableListOf<View>()

    init {
        setWillNotDraw(false)
        setLayerType(LAYER_TYPE_HARDWARE, null)
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true

        val monoFont = resources.getFont(R.font.geist_mono)
        val sansFont = resources.getFont(R.font.geist_sans)
        val pixelFont = resources.getFont(R.font.geist_pixel)

        tooltipCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F5151517"))
                cornerRadius = 20f * density
                setStroke((1f * density).toInt(), Color.parseColor("#323238"))
            }
            elevation = 16f * density
            val p = dp(18)
            setPadding(p, dp(16), p, dp(16))
        }

        // Top row: Step badge + Skip
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        badgeText = TextView(context).apply {
            typeface = monoFont
            textSize = 10.5f
            letterSpacing = 0.08f
            setTextColor(Color.parseColor("#FF8A3D"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#24EF5A00"))
                cornerRadius = 99f * density
                setStroke((1f * density).toInt(), Color.parseColor("#55EF5A00"))
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        topRow.addView(badgeText)

        topRow.addView(
            View(context),
            LinearLayout.LayoutParams(0, 1, 1f),
        )

        skipBtn = TextView(context).apply {
            text = "Skip"
            typeface = sansFont
            textSize = 12.5f
            setTextColor(Color.parseColor("#8C8981"))
            setPadding(dp(10), dp(4), dp(4), dp(4))
            setOnClickListener { dismiss(skipped = true) }
        }
        topRow.addView(skipBtn)
        tooltipCard.addView(topRow)

        // Scrollable body (title + description) so Skip and Next stay pinned and reachable
        // even on compact windows, split-screen, or 200% accessibility font scale.
        val bodyContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Title
        titleText = TextView(context).apply {
            typeface = pixelFont
            textSize = 18f
            letterSpacing = -0.02f
            setTextColor(Color.parseColor("#F2F1EC"))
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        bodyContainer.addView(titleText)

        // Description
        descText = TextView(context).apply {
            typeface = sansFont
            textSize = 13f
            setTextColor(Color.parseColor("#B5B2A8"))
            setLineSpacing(dp(3).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        bodyContainer.addView(descText)

        bodyScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                bodyContainer,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
            )
        }
        tooltipCard.addView(bodyScroll)

        // Bottom row: dots + Back + Next
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16) }
        }

        dotsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bottomRow.addView(dotsRow)

        bottomRow.addView(
            View(context),
            LinearLayout.LayoutParams(0, 1, 1f),
        )

        backBtn = TextView(context).apply {
            text = "Back"
            typeface = sansFont
            textSize = 12.5f
            setTextColor(Color.parseColor("#B5B2A8"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                if (currentIndex > 0) {
                    currentIndex--
                    renderStep(animated = true)
                }
            }
        }
        applySpringPress(backBtn)
        bottomRow.addView(backBtn)

        nextBtn = TextView(context).apply {
            typeface = sansFont
            textSize = 13f
            setTextColor(Color.parseColor("#0B0B0C"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EF5A00"))
                cornerRadius = 12f * density
            }
            setPadding(dp(16), dp(9), dp(16), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(4) }
            setOnClickListener {
                if (currentIndex < steps.lastIndex) {
                    currentIndex++
                    renderStep(animated = true)
                } else {
                    dismiss(skipped = false)
                }
            }
        }
        applySpringPress(nextBtn)
        bottomRow.addView(nextBtn)

        tooltipCard.addView(bottomRow)

        addView(
            tooltipCard,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
            },
        )
    }

    fun start(
        activity: Activity,
        steps: List<Step>,
        globalOffset: Int = 0,
        globalTotal: Int = steps.size,
        onComplete: () -> Unit,
        onSkip: () -> Unit = onComplete,
    ) {
        if (steps.isEmpty()) return
        this.steps = steps
        this.currentIndex = 0
        this.globalOffset = globalOffset
        this.globalTotal = globalTotal
        this.onComplete = onComplete
        this.onSkip = onSkip

        buildDots(globalTotal)

        val root = activity.window.decorView as ViewGroup
        if (parent != null) (parent as ViewGroup).removeView(this)
        alpha = 0f
        root.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        requestFocus()
        animate().alpha(1f).setDuration(220L).setInterpolator(smoothOut).start()

        post { renderStep(animated = false) }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            if (currentIndex > 0) {
                currentIndex--
                renderStep(animated = true)
            } else {
                dismiss(skipped = true)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun safeInsets(): IntArray {
        val insets = rootWindowInsets
        if (insets == null) {
            return intArrayOf(dp(16), dp(48), dp(16), dp(40))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return intArrayOf(
                bars.left + dp(16),
                bars.top + dp(12),
                bars.right + dp(16),
                bars.bottom + dp(12),
            )
        }
        @Suppress("DEPRECATION")
        val cutout = insets.displayCutout
        @Suppress("DEPRECATION")
        val left = max(insets.systemWindowInsetLeft, cutout?.safeInsetLeft ?: 0) + dp(16)
        @Suppress("DEPRECATION")
        val top = max(insets.systemWindowInsetTop, cutout?.safeInsetTop ?: 0) + dp(12)
        @Suppress("DEPRECATION")
        val right = max(insets.systemWindowInsetRight, cutout?.safeInsetRight ?: 0) + dp(16)
        @Suppress("DEPRECATION")
        val bottom = max(insets.systemWindowInsetBottom, cutout?.safeInsetBottom ?: 0) + dp(12)
        return intArrayOf(left, top, right, bottom)
    }

    private fun buildDots(total: Int) {
        dotsRow.removeAllViews()
        dotViews.clear()
        for (i in 0 until total) {
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#3A3A40"))
                    cornerRadius = 99f * density
                }
                layoutParams = LinearLayout.LayoutParams(dp(5), dp(5)).apply {
                    marginEnd = dp(4)
                }
            }
            dotsRow.addView(dot)
            dotViews.add(dot)
        }
    }

    private fun renderStep(animated: Boolean) {
        val step = steps.getOrNull(currentIndex) ?: return
        step.onBeforeShow?.invoke()

        // Slight delay if onBeforeShow scrolled a ScrollView
        postDelayed({
            if (parent == null) return@postDelayed
            val globalStep = globalOffset + currentIndex + 1
            badgeText.text = "STEP $globalStep OF $globalTotal"
            titleText.text = step.title
            descText.text = step.description
            nextBtn.text = step.nextLabel
            backBtn.visibility = if (currentIndex > 0) View.VISIBLE else View.GONE
            updateDots(globalOffset + currentIndex, animated)

            val target = step.targetView()
            if (target != null && target.isAttachedToWindow && target.width > 0 && target.height > 0) {
                val overlayLoc = IntArray(2)
                val targetLoc = IntArray(2)
                getLocationInWindow(overlayLoc)
                target.getLocationInWindow(targetLoc)
                val pad = step.paddingDp * density
                targetRect.set(
                    targetLoc[0] - overlayLoc[0] - pad,
                    targetLoc[1] - overlayLoc[1] - pad,
                    targetLoc[0] - overlayLoc[0] + target.width + pad,
                    targetLoc[1] - overlayLoc[1] + target.height + pad,
                )
                val endRadius = step.cornerRadiusDp * density
                if (!animated || !hasCutout) {
                    currentRect.set(targetRect)
                    currentRadius = endRadius
                    hasCutout = true
                    invalidate()
                } else {
                    morphSpotlight(RectF(currentRect), RectF(targetRect), currentRadius, endRadius)
                }
                positionTooltipCard(targetRect, animated)
            } else {
                hasCutout = false
                invalidate()
                positionTooltipCard(null, animated)
            }
        }, if (step.onBeforeShow != null) 120L else 0L)
    }

    private fun morphSpotlight(from: RectF, to: RectF, fromR: Float, toR: Float) {
        morphAnimator?.cancel()
        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = morphInterp
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                currentRect.set(
                    from.left + (to.left - from.left) * t,
                    from.top + (to.top - from.top) * t,
                    from.right + (to.right - from.right) * t,
                    from.bottom + (to.bottom - from.bottom) * t,
                )
                currentRadius = fromR + (toR - fromR) * t
                hasCutout = true
                invalidate()
            }
            start()
        }
    }

    private fun positionTooltipCard(cutout: RectF?, animated: Boolean) {
        val safe = safeInsets()
        val safeLeft = safe[0]
        val safeTop = safe[1].toFloat()
        val safeRight = safe[2]
        val safeBottom = (height - safe[3]).toFloat()
        val availWidth = (width - safeLeft - safeRight).coerceAtLeast(dp(200))
        val availHeight = (safeBottom - safeTop).toInt().coerceAtLeast(dp(160))
        if (availWidth <= 0) return

        val lp = tooltipCard.layoutParams as LayoutParams
        if (lp.leftMargin != safeLeft || lp.rightMargin != safeRight) {
            lp.leftMargin = safeLeft
            lp.rightMargin = safeRight
            tooltipCard.layoutParams = lp
        }

        // Cap scrollable body height so header (Skip) and footer (Back/Next) always stay visible.
        val bodyLp = bodyScroll.layoutParams as LinearLayout.LayoutParams
        bodyLp.height = LayoutParams.WRAP_CONTENT
        bodyScroll.layoutParams = bodyLp
        tooltipCard.measure(
            MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val maxCardH = (availHeight * 0.62f).toInt().coerceAtLeast(dp(160))
        if (tooltipCard.measuredHeight > maxCardH) {
            val overflow = tooltipCard.measuredHeight - maxCardH
            val cappedBodyH = (bodyScroll.measuredHeight - overflow).coerceAtLeast(dp(56))
            bodyLp.height = cappedBodyH
            bodyScroll.layoutParams = bodyLp
            tooltipCard.measure(
                MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(maxCardH, MeasureSpec.AT_MOST),
            )
        }
        bodyScroll.scrollTo(0, 0)

        val cardH = tooltipCard.measuredHeight.coerceAtMost(availHeight)
        val gap = dp(12).toFloat()

        val targetY = if (cutout == null) {
            safeTop + (availHeight - cardH) / 2f
        } else {
            val spaceBelow = safeBottom - cutout.bottom
            val spaceAbove = cutout.top - safeTop
            if (spaceBelow >= cardH + gap || spaceBelow >= spaceAbove) {
                min(cutout.bottom + gap, safeBottom - cardH)
            } else {
                max(cutout.top - gap - cardH, safeTop)
            }
        }.coerceIn(safeTop, max(safeTop, safeBottom - cardH))

        tooltipCard.animate().cancel()
        if (!animated) {
            tooltipCard.y = targetY
            tooltipCard.alpha = 0f
            tooltipCard.scaleX = 0.96f
            tooltipCard.scaleY = 0.96f
            tooltipCard.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(240L)
                .setInterpolator(smoothOut)
                .start()
        } else {
            tooltipCard.animate()
                .y(targetY)
                .alpha(1f)
                .setDuration(280L)
                .setInterpolator(morphInterp)
                .start()
        }
    }

    private fun updateDots(activeIdx: Int, animated: Boolean) {
        dotViews.forEachIndexed { i, dot ->
            val active = i == activeIdx
            val targetW = dp(if (active) 16 else 5)
            val gd = dot.background as? GradientDrawable
            gd?.setColor(
                Color.parseColor(
                    when {
                        active -> "#EF5A00"
                        i < activeIdx -> "#8C451C"
                        else -> "#3A3A40"
                    },
                ),
            )
            val lp = dot.layoutParams
            if (!animated) {
                lp.width = targetW
                dot.layoutParams = lp
            } else if (lp.width != targetW) {
                ValueAnimator.ofInt(lp.width, targetW).apply {
                    duration = 240L
                    interpolator = smoothOut
                    addUpdateListener { anim ->
                        val p = dot.layoutParams
                        p.width = anim.animatedValue as Int
                        dot.layoutParams = p
                    }
                    start()
                }
            }
        }
    }

    private fun dismiss(skipped: Boolean) {
        morphAnimator?.cancel()
        animate()
            .alpha(0f)
            .setDuration(180L)
            .withEndAction {
                (parent as? ViewGroup)?.removeView(this)
                if (skipped) onSkip?.invoke() else onComplete?.invoke()
            }
            .start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        if (hasCutout) {
            canvas.drawRoundRect(currentRect, currentRadius, currentRadius, clearPaint)
            canvas.drawRoundRect(currentRect, currentRadius, currentRadius, glowPaint)
            canvas.drawRoundRect(currentRect, currentRadius, currentRadius, borderPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun applySpringPress(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140L).setInterpolator(smoothOut).start()
                }
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * density).toInt()
}
