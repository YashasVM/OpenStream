package dev.openstream.studio.chat

data class ChatMessage(
    val id: String?,
    val author: String,
    val text: String,
    val authorColor: Int? = null,
    val badges: List<String> = emptyList(),
)

data class ChatConnectionState(val message: String, val retryInMillis: Long? = null)

/** Single-use subscription. Listener callbacks execute on a transport worker and must return promptly. */
interface LiveChatClient : AutoCloseable {
    interface Listener {
        fun onMessages(messages: List<ChatMessage>)
        fun onState(state: ChatConnectionState) {}
    }

    fun start(listener: Listener)
    override fun close()
}

internal fun retryDelay(failures: Int): Long = minOf(60_000L, 1_000L shl failures.coerceIn(0, 6))
