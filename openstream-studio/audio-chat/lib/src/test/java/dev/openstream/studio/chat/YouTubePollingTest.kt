package dev.openstream.studio.chat

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class YouTubePollingTest {
    @Test fun transportWaitsForServerIntervalAndAdvancesPageToken() {
        val finished = CountDownLatch(1)
        val requests = mutableListOf<Pair<Long, String?>>()
        val headers = mutableListOf<String?>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            headers.add(request.header("X-Goog-Api-Key"))
            val videoLookup = request.url.encodedPath.endsWith("/videos")
            val body = if (videoLookup) {
                """{"items":[{"liveStreamingDetails":{"activeLiveChatId":"chat"}}]}"""
            } else {
                requests.add(System.nanoTime() to request.url.queryParameter("pageToken"))
                if (requests.size == 1) """{"pollingIntervalMillis":1250,"nextPageToken":"next"}"""
                else """{"offlineAt":"finished"}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
                .code(200).body(body.toResponseBody()).build()
        }.build()

        YouTubeLiveChatClient("Abc_def-012", "test-key", "", http).use { client ->
            client.start(object : LiveChatClient.Listener {
                override fun onMessages(messages: List<ChatMessage>) = Unit
                override fun onState(state: ChatConnectionState) {
                    if (state.message == "YouTube stream ended") finished.countDown()
                }
            })
            assertTrue("Second poll should reach the end of the stream", finished.await(8, TimeUnit.SECONDS))
            assertEquals(listOf(null, "next"), requests.map { it.second })
            assertTrue(requests[1].first - requests[0].first >= TimeUnit.MILLISECONDS.toNanos(1250))
            assertEquals(listOf("test-key", "test-key", "test-key"), headers)
        }
    }

    @Test fun quotaErrorStopsWithoutRetry() {
        val states = java.util.concurrent.LinkedBlockingQueue<ChatConnectionState>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("Forbidden")
                .code(403).body("""{"error":{"errors":[{"reason":"quotaExceeded"}]}}""".toResponseBody()).build()
        }.build()
        YouTubeLiveChatClient("Abc_def-012", "test-key", "", http).use { client ->
            client.start(object : LiveChatClient.Listener {
                override fun onMessages(messages: List<ChatMessage>) = Unit
                override fun onState(state: ChatConnectionState) { states.add(state) }
            })
            val state = checkNotNull(states.poll(5, TimeUnit.SECONDS))
            assertTrue(state.message.contains("quotaExceeded"))
            assertNull(state.retryInMillis)
        }
    }
}
