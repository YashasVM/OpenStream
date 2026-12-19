package dev.openstream.studio.chat

import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class YouTubeLiveChatClient internal constructor(
    videoUrlOrId: String,
    private val apiKey: String,
    private val bearerToken: String,
    private val http: OkHttpClient,
) : LiveChatClient {
    constructor(videoUrlOrId: String, apiKey: String = "", bearerToken: String = "") :
        this(videoUrlOrId, apiKey, bearerToken, defaultHttp)

    private val videoId = YouTubeChatJson.videoId(videoUrlOrId)
    private val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val lock = Any()
    private var call: Call? = null
    @Volatile private var closed = false
    private lateinit var listener: LiveChatClient.Listener
    private var chatId: String? = null
    private var nextPage: String? = null
    private var failures = 0
    private var serverIntervalMs = 0L

    init { require(apiKey.isNotBlank() || bearerToken.isNotBlank()) { "YouTube credentials are required" } }

    override fun start(listener: LiveChatClient.Listener) = synchronized(lock) {
        check(!closed && !this::listener.isInitialized)
        this.listener = listener
        schedule(0)
    }

    override fun close() = synchronized(lock) {
        closed = true
        call?.cancel()
        worker.shutdownNow()
        Unit
    }

    private fun schedule(delay: Long) = synchronized(lock) {
        if (!closed) worker.schedule(::poll, delay, TimeUnit.MILLISECONDS)
        Unit
    }

    private fun poll() {
        if (closed) return
        val page = try {
            val id = chatId ?: YouTubeChatJson.chatId(get("videos", "part" to "liveStreamingDetails", "id" to videoId))
            if (id == null) {
                if (!closed) listener.onState(ChatConnectionState("This video has no active live chat"))
                close()
                return
            }
            chatId = id
            YouTubeChatJson.page(get("liveChat/messages", "part" to "id,snippet,authorDetails",
                "liveChatId" to id, "pageToken" to nextPage, "maxResults" to "200"))
        } catch (failure: ApiFailure) {
            if (closed) return
            val terminal = failure.reason in setOf("quotaExceeded", "dailyLimitExceeded", "liveChatEnded",
                "liveChatDisabled", "liveChatNotFound") ||
                (failure.code in 400..499 && failure.code != 429 && failure.code != 408 &&
                    failure.reason !in setOf("rateLimitExceeded", "userRateLimitExceeded"))
            if (terminal) {
                listener.onState(ChatConnectionState("YouTube chat stopped (HTTP ${failure.code}, ${failure.reason})"))
                close()
            } else {
                retry("YouTube chat temporarily unavailable", failure.retryAfterMs)
            }
            return
        } catch (_: IOException) {
            if (!closed) retry("YouTube chat connection interrupted")
            return
        } catch (_: org.json.JSONException) {
            if (!closed) retry("Invalid YouTube chat response")
            return
        }

        failures = 0
        serverIntervalMs = page.pollingIntervalMillis
        nextPage = page.nextPageToken
        if (closed) return
        if (page.messages.isNotEmpty()) listener.onMessages(page.messages)
        if (page.offline) {
            if (!closed) listener.onState(ChatConnectionState("YouTube stream ended"))
            close()
        } else {
            schedule(YouTubeChatJson.nextDelay(serverIntervalMs))
        }
    }

    private fun retry(message: String, retryAfter: Long = 0) {
        val delay = YouTubeChatJson.nextDelay(serverIntervalMs, retryDelay(failures), retryAfter)
        failures = (failures + 1).coerceAtMost(6)
        listener.onState(ChatConnectionState(message, delay))
        schedule(delay)
    }

    private fun get(path: String, vararg params: Pair<String, String?>): JSONObject {
        val url = ("https://youtube.googleapis.com/youtube/v3/" + path).toHttpUrl().newBuilder()
        for ((key, value) in params) if (value != null) url.addQueryParameter(key, value)
        val request = Request.Builder().url(url.build()).apply {
            if (apiKey.isNotBlank()) header("X-Goog-Api-Key", apiKey.trim())
            if (bearerToken.isNotBlank()) header("Authorization", "Bearer ${bearerToken.trim()}")
        }.build()
        val active = synchronized(lock) {
            if (closed) throw IOException("Chat closed")
            http.newCall(request).also { call = it }
        }
        try {
            active.execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val reason = runCatching {
                        JSONObject(body).optJSONObject("error")?.optJSONArray("errors")
                            ?.optJSONObject(0)?.optString("reason")
                    }.getOrNull().orEmpty().ifBlank { "request failed" }
                    val seconds = response.header("Retry-After")?.toLongOrNull()?.coerceIn(0, Long.MAX_VALUE / 1000) ?: 0
                    throw ApiFailure(response.code, reason, seconds * 1000)
                }
                return JSONObject(body)
            }
        } finally {
            synchronized(lock) { call = null }
        }
    }

    private class ApiFailure(val code: Int, val reason: String, val retryAfterMs: Long) : IOException()

    companion object {
        private val defaultHttp = OkHttpClient.Builder()
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}

internal object YouTubeChatJson {
    private val idPattern = Regex("[A-Za-z0-9_-]{11}")

    fun videoId(input: String): String {
        val raw = input.trim()
        if (idPattern.matches(raw)) return raw
        val uri = URI.create(if (raw.contains("://")) raw else "https://$raw")
        require(uri.scheme.equals("https", true) || uri.scheme.equals("http", true))
        val segments = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
        val candidate = when (uri.host?.lowercase()) {
            "youtu.be" -> segments.firstOrNull()
            "youtube.com", "www.youtube.com", "m.youtube.com" -> when (segments.firstOrNull()) {
                "live", "shorts", "embed" -> segments.getOrNull(1)
                "watch" -> uri.rawQuery?.split('&')?.firstOrNull { it.startsWith("v=") }?.substring(2)
                else -> null
            }
            else -> null
        }
        require(candidate != null && idPattern.matches(candidate)) { "Invalid YouTube video URL or ID" }
        return candidate
    }

    fun chatId(json: JSONObject): String? = json.optJSONArray("items")?.optJSONObject(0)
        ?.optJSONObject("liveStreamingDetails")?.optString("activeLiveChatId")?.takeIf { it.isNotBlank() && it != "null" }

    data class Page(val messages: List<ChatMessage>, val pollingIntervalMillis: Long,
        val nextPageToken: String?, val offline: Boolean)

    fun page(json: JSONObject): Page {
        val items = json.optJSONArray("items")
        val messages = buildList {
            for (index in 0 until (items?.length() ?: 0)) {
                val item = items?.optJSONObject(index) ?: continue
                val snippet = item.optJSONObject("snippet") ?: continue
                val author = item.optJSONObject("authorDetails") ?: continue
                if (!snippet.optBoolean("hasDisplayContent", true)) continue
                val message = snippet.optString("displayMessage")
                if (message.isBlank()) continue
                add(ChatMessage(item.optString("id").ifBlank { null }, author.optString("displayName", "YouTube"),
                    message, badges = buildList {
                        if (author.optBoolean("isChatOwner")) add("owner")
                        if (author.optBoolean("isChatModerator")) add("moderator")
                        if (author.optBoolean("isChatSponsor")) add("member")
                    }))
            }
        }
        return Page(messages, json.optLong("pollingIntervalMillis", 5_000).coerceAtLeast(0),
            json.optString("nextPageToken").takeIf { it.isNotBlank() && it != "null" },
            !json.isNull("offlineAt"))
    }

    fun nextDelay(interval: Long, backoff: Long = 0, retryAfter: Long = 0): Long =
        maxOf(1_000L, interval, backoff, retryAfter)
}
