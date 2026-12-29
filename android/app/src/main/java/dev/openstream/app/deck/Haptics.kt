package dev.openstream.app.deck

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibrationEffect.Composition
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import dev.openstream.app.SettingsActivity

/**
 * One vocabulary of touch feedback. Uses the crisp primitives of newer vibration motors and
 * falls back to Android's predefined effects. Touch usage lets Android apply the person's own
 * vibration settings.
 */
internal class Haptics(context: Context) {
    enum class Effect { Step, Major, Edge, Press, On, Off, Confirm, Warn }

    /** The microphone sits next to the motor, so feedback is lighter while it is being streamed. */
    var quiet = false

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        app.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }?.takeIf { it.hasVibrator() }
    private val rich = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        vibrator?.areAllPrimitivesSupported(
            Composition.PRIMITIVE_TICK, Composition.PRIMITIVE_CLICK, Composition.PRIMITIVE_QUICK_RISE,
        ) == true
    private var lastStepMs = 0L

    fun play(effect: Effect) {
        val motor = vibrator ?: return
        if (!prefs.getBoolean(SettingsActivity.KEY_HAPTICS, true) || systemTouchFeedbackOff()) return
        if (effect == Effect.Step || effect == Effect.Major) {
            // A fast spin crosses many ticks per frame. Motors smear anything closer than this.
            val now = SystemClock.uptimeMillis()
            if (now - lastStepMs < MIN_STEP_GAP_MS) return
            lastStepMs = now
        }
        val vibration = if (rich && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) composed(effect) else predefined(effect)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                motor.vibrate(vibration, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
            } else {
                @Suppress("DEPRECATION")
                motor.vibrate(
                    vibration,
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build(),
                )
            }
        }
    }

    private fun systemTouchFeedbackOff(): Boolean {
        // From Android 13 the touch usage above already carries this setting.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return false
        @Suppress("DEPRECATION")
        return Settings.System.getInt(app.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.R)
    private fun composed(effect: Effect): VibrationEffect {
        val level = if (quiet) 0.5f else 1f
        val composition = VibrationEffect.startComposition()
        fun add(primitive: Int, scale: Float, delay: Int = 0) =
            composition.addPrimitive(primitive, scale * level, delay)
        when (effect) {
            Effect.Step -> add(Composition.PRIMITIVE_TICK, 0.45f)
            Effect.Major -> add(Composition.PRIMITIVE_CLICK, 0.6f)
            Effect.Edge -> add(Composition.PRIMITIVE_CLICK, 0.9f)
            Effect.Press -> add(Composition.PRIMITIVE_CLICK, 0.45f)
            Effect.On -> { add(Composition.PRIMITIVE_TICK, 0.5f); add(Composition.PRIMITIVE_CLICK, 0.8f, 45) }
            Effect.Off -> { add(Composition.PRIMITIVE_CLICK, 0.55f); add(Composition.PRIMITIVE_TICK, 0.3f, 45) }
            Effect.Confirm -> { add(Composition.PRIMITIVE_QUICK_RISE, 0.6f); add(Composition.PRIMITIVE_CLICK, 1f) }
            Effect.Warn -> repeat(3) { add(Composition.PRIMITIVE_CLICK, 1f, if (it == 0) 0 else 90) }
        }
        return composition.compose()
    }

    private fun predefined(effect: Effect): VibrationEffect = VibrationEffect.createPredefined(
        when (effect) {
            Effect.Step -> VibrationEffect.EFFECT_TICK
            Effect.Major, Effect.Press, Effect.On, Effect.Off, Effect.Edge ->
                if (quiet) VibrationEffect.EFFECT_TICK else VibrationEffect.EFFECT_CLICK
            Effect.Confirm -> if (quiet) VibrationEffect.EFFECT_CLICK else VibrationEffect.EFFECT_HEAVY_CLICK
            Effect.Warn -> VibrationEffect.EFFECT_DOUBLE_CLICK
        },
    )

    private companion object {
        const val MIN_STEP_GAP_MS = 28L
    }
}
