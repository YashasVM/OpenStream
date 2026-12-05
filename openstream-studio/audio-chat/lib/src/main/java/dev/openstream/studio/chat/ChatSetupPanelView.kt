package dev.openstream.studio.chat

import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.widget.*
import dev.openstream.studio.ui.accent
import dev.openstream.studio.ui.configureDarkPanel
import dev.openstream.studio.ui.label
import dev.openstream.studio.ui.slider

class ChatSetupPanelView(
    context: Context,
    private val chat: StudioLiveChat,
    private val store: ChatSettingsStore = ChatSettingsStore(context),
) : LinearLayout(context) {
    private var settings = store.load()

    init {
        configureDarkPanel()
        val source = RadioGroup(context).apply { orientation = HORIZONTAL }
        val youtube = RadioButton(context).apply {
            id = generateViewId()
            text = "YouTube"
            setTextColor(Color.WHITE)
            buttonTintList = accent
        }
        val twitch = RadioButton(context).apply {
            id = generateViewId()
            text = "Twitch"
            setTextColor(Color.WHITE)
            buttonTintList = accent
        }
        source.addView(youtube)
        source.addView(twitch)
        source.check(if (settings.platform == ChatPlatform.YOUTUBE) youtube.id else twitch.id)
        addView(source)
        val video = field("YouTube Live URL or video ID", settings.youtubeVideo, InputType.TYPE_TEXT_VARIATION_URI)
        val key = field("YouTube API key (this session)", "", InputType.TYPE_TEXT_VARIATION_PASSWORD)
        key.isSaveEnabled = false
        val channel = field("Twitch channel", settings.twitchChannel)
        val status = label("")
        fun updateFields() {
            val showYouTube = source.checkedRadioButtonId == youtube.id
            video.visibility = if (showYouTube) VISIBLE else GONE
            key.visibility = if (showYouTube) VISIBLE else GONE
            channel.visibility = if (showYouTube) GONE else VISIBLE
        }
        source.setOnCheckedChangeListener { _, _ -> updateFields() }
        updateFields()
        val enabled = CheckBox(context).apply {
            text = "Burn live chat into video"
            setTextColor(Color.WHITE)
            buttonTintList = accent
            isChecked = settings.style.enabled
        }
        addView(enabled)
        enabled.setOnCheckedChangeListener { _, checked ->
            if (!checked) {
                chat.close()
                updateStyle(settings.style.copy(enabled = false))
                status.text = "Burn-in disabled"
            }
        }
        slider("Background opacity", 100, (settings.style.opacity * 100).toInt(), { "$it%" }) {
            updateStyle(settings.style.copy(opacity = it / 100f))
        }
        slider("Font size", 52, settings.style.fontSizePx - 12, { "${it + 12} px" }) {
            updateStyle(settings.style.copy(fontSizePx = it + 12))
        }
        addView(Button(context).apply {
            text = "Apply chat settings"
            setOnClickListener {
                val proposed = ChatSettings(
                    if (source.checkedRadioButtonId == youtube.id) ChatPlatform.YOUTUBE else ChatPlatform.TWITCH,
                    video.text.toString().trim(), channel.text.toString().trim(),
                    settings.style.copy(enabled = enabled.isChecked),
                )
                try {
                    chat.apply(proposed, key.text.toString())
                    settings = proposed
                    store.save(proposed)
                    status.text = if (proposed.style.enabled) "Chat settings applied" else "Burn-in disabled"
                } catch (_: IllegalArgumentException) {
                    status.text = if (proposed.platform == ChatPlatform.YOUTUBE)
                        "Enter a valid YouTube video URL or ID and an API key."
                    else "Enter a valid Twitch channel name."
                }
            }
        })
    }

    private fun updateStyle(style: ChatStyle) {
        settings = settings.copy(style = style)
        chat.setStyle(style)
        store.save(settings)
    }

    private fun field(hint: String, value: String, variation: Int = 0) = EditText(context).apply {
        this.hint = hint
        setTextColor(Color.WHITE)
        setHintTextColor(0xffb5c0ce.toInt())
        inputType = InputType.TYPE_CLASS_TEXT or variation
        setSingleLine()
        setText(value)
        addView(this)
    }
}
