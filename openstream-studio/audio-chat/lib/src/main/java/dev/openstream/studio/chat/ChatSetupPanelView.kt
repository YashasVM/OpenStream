package dev.openstream.studio.chat

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.widget.*
import dev.openstream.studio.ui.configureDarkPanel
import dev.openstream.studio.ui.dp
import dev.openstream.studio.ui.label
import dev.openstream.studio.ui.roundedBox
import dev.openstream.studio.ui.sectionCard
import dev.openstream.studio.ui.slider
import dev.openstream.studio.ui.toggleRow

class ChatSetupPanelView(
    context: Context,
    private val chat: StudioLiveChat,
    private val store: ChatSettingsStore = ChatSettingsStore(context),
) : LinearLayout(context) {
    private var settings = store.load()
    private var selectedPlatform = settings.platform
    private var burnInEnabled = settings.style.enabled

    init {
        configureDarkPanel()

        lateinit var video: EditText
        lateinit var key: EditText
        lateinit var channel: EditText
        lateinit var status: TextView

        sectionCard {
            label("PLATFORM")
            val segment = LinearLayout(context).apply {
                orientation = HORIZONTAL
                background = roundedBox(0xFF10131A.toInt(), 999, 0x1FFFFFFF)
                setPadding(dp(3), dp(3), dp(3), dp(3))
            }
            val ytTab = segmentTab("YouTube")
            val twTab = segmentTab("Twitch")
            segment.addView(ytTab, LayoutParams(0, -2, 1f))
            segment.addView(twTab, LayoutParams(0, -2, 1f))
            addView(segment, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

            video = styledField("YouTube Live URL or Video ID", settings.youtubeVideo, InputType.TYPE_TEXT_VARIATION_URI)
            key = styledField("YouTube Data API Key (this session)", "", InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
                isSaveEnabled = false
            }
            channel = styledField("Twitch channel name", settings.twitchChannel)

            fun updatePlatformUi() {
                val isYt = selectedPlatform == ChatPlatform.YOUTUBE
                styleTab(ytTab, isYt)
                styleTab(twTab, !isYt)
                video.visibility = if (isYt) VISIBLE else GONE
                key.visibility = if (isYt) VISIBLE else GONE
                channel.visibility = if (isYt) GONE else VISIBLE
            }
            ytTab.setOnClickListener { selectedPlatform = ChatPlatform.YOUTUBE; updatePlatformUi() }
            twTab.setOnClickListener { selectedPlatform = ChatPlatform.TWITCH; updatePlatformUi() }
            updatePlatformUi()
        }

        sectionCard {
            label("STREAM BURN-IN")
            toggleRow(
                title = "Burn Chat Into Video",
                subtitle = "Draggable overlay on the live stream",
                checked = burnInEnabled,
            ) { checked ->
                burnInEnabled = checked
                if (!checked) {
                    chat.close()
                    updateStyle(settings.style.copy(enabled = false))
                    status.text = "Burn-in paused"
                    status.setTextColor(0x99FFFFFF.toInt())
                }
            }
            slider("Background Opacity", 100, (settings.style.opacity * 100).toInt(), { "$it%" }) {
                updateStyle(settings.style.copy(opacity = it / 100f))
            }
            slider("Font Size", 52, settings.style.fontSizePx - 12, { "${it + 12} px" }) {
                updateStyle(settings.style.copy(fontSizePx = it + 12))
            }
        }

        status = TextView(context).apply {
            text = ""
            textSize = 12f
            setTextColor(0x99FFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        addView(status, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val applyBtn = TextView(context).apply {
            text = "Connect & Apply Chat"
            textSize = 13.5f
            gravity = Gravity.CENTER
            setTextColor(0xFF0A0D12.toInt())
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBox(0xFFF8FAFC.toInt(), 999, 0)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            setOnClickListener {
                val proposed = ChatSettings(
                    selectedPlatform,
                    video.text.toString().trim(),
                    channel.text.toString().trim(),
                    settings.style.copy(enabled = burnInEnabled),
                )
                try {
                    chat.apply(proposed, key.text.toString())
                    settings = proposed
                    store.save(proposed)
                    status.text = if (proposed.style.enabled) "Live chat connected" else "Burn-in disabled"
                    status.setTextColor(0xFF4ADE80.toInt())
                } catch (_: IllegalArgumentException) {
                    status.text = if (proposed.platform == ChatPlatform.YOUTUBE)
                        "Enter a valid YouTube Live URL/ID and API key."
                    else "Enter a valid Twitch channel name."
                    status.setTextColor(0xFFF87171.toInt())
                }
            }
        }
        addView(applyBtn, LayoutParams(-1, -2))
    }

    private fun segmentTab(title: String) = TextView(context).apply {
        text = title
        textSize = 12.5f
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }

    private fun styleTab(tab: TextView, active: Boolean) {
        tab.background = if (active) tab.roundedBox(0xFFF8FAFC.toInt(), 999, 0) else null
        tab.setTextColor(if (active) 0xFF0A0D12.toInt() else 0xB3FFFFFF.toInt())
        tab.typeface = Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun updateStyle(style: ChatStyle) {
        settings = settings.copy(style = style)
        chat.setStyle(style)
        store.save(settings)
    }

    private fun LinearLayout.styledField(hint: String, value: String, variation: Int = 0) = EditText(context).apply {
        this.hint = hint
        setTextColor(Color.WHITE)
        setHintTextColor(0x66FFFFFF)
        textSize = 13.5f
        inputType = InputType.TYPE_CLASS_TEXT or variation
        setSingleLine()
        setText(value)
        background = roundedBox(0xFF10131A.toInt(), 10, 0x22FFFFFF)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        addView(this, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }
}
