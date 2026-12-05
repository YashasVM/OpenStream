package dev.openstream.studio.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

internal fun LinearLayout.configureDarkPanel() {
    orientation = LinearLayout.VERTICAL
    setBackgroundColor(Color.rgb(22, 25, 31))
    val padding = (12 * resources.displayMetrics.density).toInt()
    setPadding(padding, padding, padding, padding)
}

internal fun LinearLayout.label(title: String): TextView = TextView(context).apply {
    text = title
    setTextColor(Color.WHITE)
    addView(this)
}

internal fun LinearLayout.slider(
    title: String,
    max: Int,
    value: Int,
    display: (Int) -> String,
    change: (Int) -> Unit,
) {
    val label = label("$title · ${display(value)}")
    addView(SeekBar(context).apply {
        this.max = max
        progress = value
        contentDescription = title
        progressTintList = accent
        thumbTintList = accent
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                label.text = "$title · ${display(progress)}"
                if (fromUser) change(progress)
            }
        })
    })
}

internal val accent = ColorStateList.valueOf(Color.rgb(128, 202, 255))
