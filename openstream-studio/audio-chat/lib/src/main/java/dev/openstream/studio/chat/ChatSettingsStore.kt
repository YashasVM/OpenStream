package dev.openstream.studio.chat

import android.content.Context

enum class ChatPlatform { YOUTUBE, TWITCH }

data class ChatSettings(
    val platform: ChatPlatform = ChatPlatform.YOUTUBE,
    val youtubeVideo: String = "",
    val twitchChannel: String = "",
    val style: ChatStyle = ChatStyle(),
)

class ChatSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("studio_live_chat", Context.MODE_PRIVATE)

    fun load() = ChatSettings(
        ChatPlatform.entries.firstOrNull { it.name == prefs.getString("platform", null) } ?: ChatPlatform.YOUTUBE,
        prefs.getString("video", "").orEmpty(),
        prefs.getString("channel", "").orEmpty(),
        ChatStyle(
            enabled = prefs.getBoolean("enabled", false),
            maxMessages = prefs.getInt("messages", 8),
            maxWidthPx = prefs.getInt("width", 560),
            fontSizePx = prefs.getInt("font", 26),
            opacity = prefs.getFloat("opacity", 0.75f),
            fadeAfterMillis = prefs.getLong("fade", -1).takeIf { it >= 0 },
        ),
    )

    fun save(settings: ChatSettings) {
        val style = settings.style
        prefs.edit().putString("platform", settings.platform.name)
            .putString("video", settings.youtubeVideo).putString("channel", settings.twitchChannel)
            .putBoolean("enabled", style.enabled).putInt("messages", style.maxMessages)
            .putInt("width", style.maxWidthPx).putInt("font", style.fontSizePx)
            .putFloat("opacity", style.opacity).putLong("fade", style.fadeAfterMillis ?: -1).apply()
    }
}
