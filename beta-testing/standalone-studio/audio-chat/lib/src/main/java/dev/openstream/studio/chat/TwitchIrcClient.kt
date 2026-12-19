package dev.openstream.studio.chat

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Locale
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class TwitchIrcClient(channel: String) : LiveChatClient {
    private val channel = channel.trim().removePrefix("#").lowercase(Locale.ROOT)
    init { require(this.channel.matches(Regex("[a-z0-9_]{1,25}"))) { "Invalid Twitch channel" } }

    private val lock = Any()
    private val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var socket: WebSocket? = null
    private var closed = false
    private var failures = 0
    private lateinit var listener: LiveChatClient.Listener

    override fun start(listener: LiveChatClient.Listener) = synchronized(lock) {
        check(!closed && !this::listener.isInitialized)
        this.listener = listener
        connect()
    }

    override fun close() = synchronized(lock) {
        closed = true
        socket?.cancel()
        socket = null
        worker.shutdownNow()
        Unit
    }

    private fun connect() = synchronized(lock) {
        if (!closed) socket = http.newWebSocket(request, Connection())
    }

    private inner class Connection : WebSocketListener() {
        private var joined = false
        private val nick = "justinfan${Random.nextInt(10_000, 999_999)}"

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrent(webSocket)) return
            webSocket.send("CAP REQ :twitch.tv/tags twitch.tv/commands")
            webSocket.send("PASS SCHMOOPIIE")
            webSocket.send("NICK $nick")
            webSocket.send("JOIN #$channel")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent(webSocket)) return
            val messages = mutableListOf<ChatMessage>()
            for (line in text.lineSequence()) {
                val event = TwitchIrcParser.parse(line) ?: continue
                when (event) {
                    is TwitchIrcParser.Event.Ping -> webSocket.send(event.reply)
                    is TwitchIrcParser.Event.Message -> if (event.channel == channel) messages.add(event.message)
                    TwitchIrcParser.Event.Reconnect -> { reconnect(webSocket); return }
                    is TwitchIrcParser.Event.Join -> {
                        if (!joined && event.channel == channel && event.nick == nick) {
                            joined = true
                            synchronized(lock) { if (socket === webSocket) failures = 0 }
                            listener.onState(ChatConnectionState("Connected to Twitch chat"))
                        }
                    }
                    is TwitchIrcParser.Event.Notice -> listener.onState(ChatConnectionState(event.text))
                }
            }
            if (messages.isNotEmpty() && isCurrent(webSocket)) listener.onMessages(messages)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = reconnect(webSocket)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = reconnect(webSocket)
    }

    private fun isCurrent(candidate: WebSocket): Boolean = synchronized(lock) { socket === candidate }

    private fun reconnect(candidate: WebSocket) {
        val delay = synchronized(lock) {
            if (socket !== candidate) return
            socket = null
            candidate.cancel()
            val wait = retryDelay(failures)
            failures = (failures + 1).coerceAtMost(6)
            worker.schedule(::connect, wait, TimeUnit.MILLISECONDS)
            wait
        }
        listener.onState(ChatConnectionState("Reconnecting to Twitch chat", delay))
    }

    companion object {
        private val http = OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS).build()
        private val request = Request.Builder().url("wss://irc-ws.chat.twitch.tv:443").build()
    }
}
