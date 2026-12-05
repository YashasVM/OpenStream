package dev.openstream.studio.chat

internal object TwitchIrcParser {
    sealed interface Event {
        data class Ping(val reply: String) : Event
        data class Message(val channel: String, val message: ChatMessage) : Event
        data class Join(val nick: String, val channel: String) : Event
        data class Notice(val text: String) : Event
        data object Reconnect : Event
    }

    fun parse(raw: String): Event? {
        var line = raw.trimEnd('\r', '\n')
        val tags = if (line.startsWith('@')) {
            val end = line.indexOf(' ')
            if (end < 0) return null
            val values = line.substring(1, end).split(';').associate { tag ->
                tag.substringBefore('=') to unescape(tag.substringAfter('=', ""))
            }
            line = line.substring(end + 1)
            values
        } else emptyMap()

        var nick = ""
        if (line.startsWith(':')) {
            val end = line.indexOf(' ')
            if (end < 0) return null
            nick = line.substring(1, end).substringBefore('!')
            line = line.substring(end + 1)
        }
        val command = line.substringBefore(' ')
        val args = line.substringAfter(' ', "")
        val channel = args.substringBefore(' ').removePrefix("#").removePrefix(":#")
        val message = args.substringAfter(" :", "")
        return when (command) {
            "PING" -> if (args.isBlank()) null else Event.Ping("PONG $args")
            "RECONNECT" -> Event.Reconnect
            "JOIN" -> Event.Join(nick, channel)
            "366" -> Event.Join(args.substringBefore(' '), args.substringAfter(" #", "").substringBefore(' '))
            "NOTICE" -> Event.Notice(message)
            "PRIVMSG" -> {
                if (!args.startsWith('#') || message.isEmpty()) return null
                val color = tags["color"]?.takeIf { it.length == 7 && it.startsWith('#') }
                    ?.substring(1)?.toIntOrNull(16)?.takeIf { it in 0..0xffffff }
                    ?.or(0xff000000.toInt())
                Event.Message(channel, ChatMessage(tags["id"]?.ifBlank { null },
                    tags["display-name"]?.ifBlank { nick } ?: nick, message, color,
                    tags["badges"]?.takeIf { it.isNotEmpty() }?.split(',').orEmpty()))
            }
            else -> null
        }
    }

    private fun unescape(value: String): String {
        if ('\\' !in value) return value
        return buildString(value.length) {
            var offset = 0
            while (offset < value.length) {
                val c = value[offset++]
                if (c != '\\') append(c)
                else if (offset < value.length) {
                    append(when (val escaped = value[offset++]) {
                        's' -> ' '
                        ':' -> ';'
                        'r' -> '\r'
                        'n' -> '\n'
                        else -> escaped
                    })
                }
            }
        }
    }
}
