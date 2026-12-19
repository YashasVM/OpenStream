package dev.openstream.studio.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

internal fun View.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

internal fun View.roundedBox(fill: Int, radiusDp: Int = 14, stroke: Int = 0x1FFFFFFF): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        if (stroke != 0) setStroke(dp(1), stroke)
    }

internal fun LinearLayout.configureDarkPanel() {
    orientation = LinearLayout.VERTICAL
    setBackgroundColor(0xFF11141B.toInt())
    val p = dp(18)
    setPadding(p, dp(14), p, dp(14))
}

internal fun LinearLayout.sectionCard(block: LinearLayout.() -> Unit): LinearLayout {
    val card = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBox(0xFF181D27.toInt(), 14, 0x1AFFFFFF)
        val p = dp(14)
        setPadding(p, dp(12), p, dp(12))
    }
    card.block()
    addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    return card
}

internal fun LinearLayout.label(title: String): TextView = TextView(context).apply {
    text = title
    setTextColor(0xB3FFFFFF.toInt())
    textSize = 12f
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    letterSpacing = 0.02f
    addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
}

internal fun LinearLayout.toggleRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    activeColor: Int = 0xFF38BDF8.toInt(),
    onChange: (Boolean) -> Unit,
): TextView {
    var state = checked
    val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    texts.addView(TextView(context).apply {
        text = title
        setTextColor(Color.WHITE)
        textSize = 13.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    })
    if (subtitle != null) {
        texts.addView(TextView(context).apply {
            text = subtitle
            setTextColor(0x88FFFFFF.toInt())
            textSize = 11.5f
        })
    }
    row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
    val pill = TextView(context).apply {
        textSize = 12f
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(dp(14), dp(7), dp(14), dp(7))
    }
    fun render() {
        pill.text = if (state) "ON" else "OFF"
        pill.setTextColor(if (state) 0xFF0A0D12.toInt() else 0xB3FFFFFF.toInt())
        pill.background = pill.roundedBox(if (state) activeColor else 0xFF232936.toInt(), 999, 0x22FFFFFF)
    }
    render()
    pill.setOnClickListener {
        state = !state
        render()
        onChange(state)
    }
    row.addView(pill)
    addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    return pill
}

internal fun LinearLayout.slider(
    title: String,
    max: Int,
    value: Int,
    display: (Int) -> String,
    change: (Int) -> Unit,
) {
    val header = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    header.addView(TextView(context).apply {
        text = title
        setTextColor(Color.WHITE)
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }, LinearLayout.LayoutParams(0, -2, 1f))
    val valueText = TextView(context).apply {
        text = display(value)
        setTextColor(0xFF93C5FD.toInt())
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    header.addView(valueText)
    addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })
    addView(SeekBar(context).apply {
        this.max = max
        progress = value
        contentDescription = title
        progressTintList = accent
        thumbTintList = accent
        progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
        setPadding(dp(4), dp(6), dp(4), dp(8))
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                valueText.text = display(progress)
                if (fromUser) change(progress)
            }
        })
    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
}

internal val accent = ColorStateList.valueOf(0xFF60A5FA.toInt())
