package dev.openstream.studio.chat

/**
 * Owns the active chat subscription across view recreation. The caller owns the renderer.
 * Credentials are supplied for the current session and are never persisted by the settings store.
 */
class StudioLiveChat(
    private val renderer: ChatBurnInRenderer,
    private val onState: (ChatConnectionState) -> Unit = {},
) : AutoCloseable {
    private var client: LiveChatClient? = null

    @Synchronized fun apply(settings: ChatSettings, apiKey: String = "", bearerToken: String = "") {
        val next = if (!settings.style.enabled) null else when (settings.platform) {
            ChatPlatform.YOUTUBE -> YouTubeLiveChatClient(settings.youtubeVideo, apiKey, bearerToken)
            ChatPlatform.TWITCH -> TwitchIrcClient(settings.twitchChannel)
        }
        close()
        renderer.setStyle(settings.style)
        client = next
        next?.start(object : LiveChatClient.Listener {
            override fun onMessages(messages: List<ChatMessage>) = synchronized(this@StudioLiveChat) {
                if (client === next) renderer.append(messages)
            }

            override fun onState(state: ChatConnectionState) = synchronized(this@StudioLiveChat) {
                if (client === next) this@StudioLiveChat.onState(state)
            }
        })
    }

    @Synchronized fun setStyle(style: ChatStyle) = renderer.setStyle(style)

    @Synchronized override fun close() {
        val previous = client
        client = null
        previous?.close()
        renderer.clear()
    }
}
