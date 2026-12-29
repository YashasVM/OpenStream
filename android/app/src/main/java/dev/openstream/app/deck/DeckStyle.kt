package dev.openstream.app.deck

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.TextView
import dev.openstream.app.R

/** Shared type, motion and measurement for the control deck and the settings page. */
internal object DeckStyle {
    val ease = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
    const val MOVE_MS = 300L

    private val faces = HashMap<Int, Typeface>()

    fun face(context: Context, weight: Int): Typeface = faces.getOrPut(weight) {
        runCatching {
            val font = Font.Builder(context.resources, R.font.instrument_sans)
                .setWeight(weight)
                .setFontVariationSettings("'wght' $weight")
                .build()
            Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build())
                .setSystemFallback("sans-serif")
                .build()
        }.getOrElse { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    }

    /** False when the person turned animations off in Android settings. */
    val motion: Boolean get() = ValueAnimator.areAnimatorsEnabled()
}

internal fun View.dp(value: Float): Float = value * resources.displayMetrics.density
internal fun View.dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
internal fun View.sp(value: Float): Float =
    android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

/** System dialogs hard-code Roboto for their title and message, so the app's face is set after showing. */
internal fun AlertDialog.dress() {
    findViewById<TextView>(android.R.id.message)?.typeface = DeckStyle.face(context, 400)
    val title = context.resources.getIdentifier("alertTitle", "id", "android")
    if (title != 0) findViewById<TextView>(title)?.typeface = DeckStyle.face(context, 600)
    for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
        getButton(which)?.typeface = DeckStyle.face(context, 600)
    }
}
