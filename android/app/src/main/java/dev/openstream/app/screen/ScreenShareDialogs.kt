package dev.openstream.app.screen

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import dev.openstream.app.R
import dev.openstream.app.audio.ScreenAudioMode
import dev.openstream.app.audio.ScreenAudioPolicy
import dev.openstream.app.deck.DeckStyle
import dev.openstream.app.deck.dp
import dev.openstream.app.deck.dress

/**
 * Dialog builders for starting screen share (with opt-in app audio and single-app prompt copy)
 * and switching screen-share audio live without stopping video.
 */
internal object ScreenShareDialogs {
    fun showStartDialog(
        activity: Activity,
        defaultMode: ScreenAudioMode,
        hasAudioPermission: Boolean,
        onContinue: (ScreenAudioMode) -> Unit,
    ) {
        val modes = ScreenAudioMode.entries
        var selectedMode = defaultMode
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(24)
            setPadding(padH, dp(12), padH, dp(4))
        }

        val intro = TextView(activity).apply {
            text = if (ScreenCaptureSdk.supportsSingleAppChoice()) {
                "Android will let you share a single app or your entire screen with the connected OBS computer."
            } else {
                "Everything on your screen will be sent to the connected OBS computer."
            }
            textSize = 14f
            typeface = DeckStyle.face(activity, 400)
            setTextColor(activity.getColor(R.color.deck_ink))
            setLineSpacing(dp(2f), 1f)
        }
        container.addView(intro, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val audioHeading = TextView(activity).apply {
            text = "Audio to share"
            textSize = 13f
            typeface = DeckStyle.face(activity, 600)
            setTextColor(activity.getColor(R.color.deck_ink_soft))
            setPadding(0, dp(14), 0, dp(4))
        }
        container.addView(audioHeading, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val radioGroup = RadioGroup(activity).apply {
            orientation = RadioGroup.VERTICAL
        }
        modes.forEachIndexed { index, mode ->
            val button = RadioButton(activity).apply {
                id = View.generateViewId()
                text = mode.label
                textSize = 15f
                typeface = DeckStyle.face(activity, 500)
                setTextColor(activity.getColor(R.color.deck_ink))
                tag = mode
            }
            radioGroup.addView(button, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (mode == defaultMode || (index == 0 && selectedMode == mode)) {
                radioGroup.check(button.id)
            }
        }
        radioGroup.setOnCheckedChangeListener { group, checkedId ->
            val chosen = group.findViewById<RadioButton>(checkedId)?.tag as? ScreenAudioMode
            if (chosen != null) selectedMode = chosen
        }
        container.addView(radioGroup, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val note = TextView(activity).apply {
            text = buildString {
                append(ScreenAudioPolicy.APPS_CAN_BLOCK_NOTE)
                append(" App audio stays off unless you choose it. Stop anytime from the notification or by choosing Camera.")
                if (!hasAudioPermission) {
                    append("\n\nAudio permission is currently denied — video will share without audio.")
                }
            }
            textSize = 13f
            typeface = DeckStyle.face(activity, 400)
            setTextColor(activity.getColor(R.color.deck_ink_soft))
            setLineSpacing(dp(2f), 1f)
            setPadding(0, dp(10), 0, 0)
        }
        container.addView(note, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val title = if (ScreenCaptureSdk.supportsSingleAppChoice()) {
            "Share app or screen with OBS?"
        } else {
            "Share screen with OBS?"
        }
        val positiveLabel = if (ScreenCaptureSdk.supportsSingleAppChoice()) {
            "Choose app or screen"
        } else {
            "Choose screen"
        }

        val scroll = ScrollView(activity).apply {
            addView(container, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(positiveLabel) { _, _ -> onContinue(selectedMode) }
            .show()
            .dress()
    }

    fun showLiveAudioPicker(
        activity: Activity,
        currentMode: ScreenAudioMode,
        hasAudioPermission: Boolean,
        onSelectMode: (ScreenAudioMode) -> Unit,
        onChooseMicDevice: () -> Unit,
    ) {
        val modes = ScreenAudioMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val selectedIndex = modes.indexOf(currentMode).coerceAtLeast(0)

        val builder = AlertDialog.Builder(activity)
            .setTitle("Screen share audio")
            .setSingleChoiceItems(labels, selectedIndex) { dialog, index ->
                modes.getOrNull(index)?.let(onSelectMode)
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .setNeutralButton("Mic device…") { _, _ -> onChooseMicDevice() }

        if (!hasAudioPermission) {
            builder.setTitle("Screen share audio (permission denied)")
        }

        builder.show().dress()
    }
}
