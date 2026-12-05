package dev.openstream.studio.chat

data class ChatStyle(
    val enabled: Boolean = false,
    val maxMessages: Int = 8,
    val maxWidthPx: Int = 560,
    val fontSizePx: Int = 26,
    val opacity: Float = 0.75f,
    val fadeAfterMillis: Long? = null,
) {
    init {
        require(maxMessages in 1..12 && maxWidthPx in 160..2048 && fontSizePx in 12..64)
        require(opacity in 0f..1f && (fadeAfterMillis == null || fadeAfterMillis in 0..86_400_000))
    }
}

internal class ChatRenderState(initialStyle: ChatStyle) {
    data class Entry(val message: ChatMessage, val time: Long)
    data class Row(val message: ChatMessage, val alpha: Int)
    data class Frame(val style: ChatStyle, val rows: List<Row>) {
        companion object {
            val EMPTY = Frame(ChatStyle(), emptyList())
        }
    }

    var style = initialStyle
    private val entries = ArrayDeque<Entry>()
    private val recentIds = LinkedHashSet<String>()
    var version = 0L
        private set
    var frame = Frame.EMPTY
        private set

    fun append(messages: List<ChatMessage>, now: Long) {
        for (message in messages) {
            if (message.id != null && !recentIds.add(message.id)) continue
            if (recentIds.size > 512) recentIds.remove(recentIds.first())
            if (entries.size == 12) entries.removeFirst()
            entries.addLast(Entry(message.copy(author = message.author.take(80), text = message.text.take(512)), now))
        }
    }

    fun clear() {
        entries.clear()
        recentIds.clear()
    }

    fun update(now: Long): Boolean {
        val rows = if (style.enabled) entries.takeLast(style.maxMessages).mapNotNull { entry ->
            val alpha = when (val fade = style.fadeAfterMillis) {
                null -> 255
                else -> {
                    val elapsed = (now - entry.time - fade).coerceIn(0, FADE_MILLIS)
                    ((FADE_MILLIS - elapsed) * 255 / FADE_MILLIS).toInt()
                }
            }
            if (alpha > 0) Row(entry.message, alpha) else null
        } else emptyList()
        val next = if (rows.isEmpty()) Frame.EMPTY else Frame(style, rows)
        if (frame == next) return false
        frame = next
        version++
        return true
    }

    fun nextFadeDelay(now: Long): Long? {
        val fadeAfter = style.fadeAfterMillis ?: return null
        if (!style.enabled) return null
        return entries.takeLast(style.maxMessages).mapNotNull { entry ->
            val fadeStart = entry.time + fadeAfter
            when {
                now < fadeStart -> fadeStart - now + FADE_STEP_MILLIS
                now < fadeStart + FADE_MILLIS -> FADE_STEP_MILLIS
                else -> null
            }
        }.minOrNull()
    }

    companion object {
        private const val FADE_MILLIS = 1_000L
        private const val FADE_STEP_MILLIS = 125L
    }
}
