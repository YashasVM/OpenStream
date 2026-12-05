package dev.openstream.studio.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatParsersTest {
    @Test fun twitchParsesTagsEscapesColorBadgesAndMessage() {
        val event = TwitchIrcParser.parse(
            "@id=abc;color=#1E90FF;badges=moderator/1,subscriber/12;display-name=Hi\\sThere\\:\\\\ " +
                ":login!login@login.tmi.twitch.tv PRIVMSG #stream :hi :world\r\n"
        ) as TwitchIrcParser.Event.Message
        assertEquals("stream", event.channel)
        assertEquals(ChatMessage("abc", "Hi There;\\", "hi :world", 0xff1e90ff.toInt(),
            listOf("moderator/1", "subscriber/12")), event.message)
    }

    @Test fun twitchHandlesAnonymousFallbackAndControlLines() {
        assertEquals(TwitchIrcParser.Event.Ping("PONG :tmi.twitch.tv"), TwitchIrcParser.parse("PING :tmi.twitch.tv"))
        assertEquals(TwitchIrcParser.Event.Ping("PONG abc"), TwitchIrcParser.parse("PING abc"))
        assertEquals(TwitchIrcParser.Event.Reconnect, TwitchIrcParser.parse(":tmi.twitch.tv RECONNECT"))
        assertEquals(TwitchIrcParser.Event.Join("justinfan42", "stream"),
            TwitchIrcParser.parse(":justinfan42!host JOIN #stream"))
        val message = TwitchIrcParser.parse("@color=bogus;display-name= :login!host PRIVMSG #stream :hello")
            as TwitchIrcParser.Event.Message
        assertEquals(ChatMessage(null, "login", "hello"), message.message)
        assertNull(TwitchIrcParser.parse("@bad"))
        assertNull(TwitchIrcParser.parse("PRIVMSG without-channel"))
        assertNull(TwitchIrcParser.parse("PING"))
    }

    @Test fun youtubeResolvesSupportedVideoFormatsAndRejectsOtherHosts() {
        val id = "Abc_def-012"
        for (input in listOf(id, "youtu.be/$id?t=4", "https://www.youtube.com/watch?x=1&v=$id",
            "https://youtube.com/live/$id", "https://m.youtube.com/embed/$id")) {
            assertEquals(id, YouTubeChatJson.videoId(input))
        }
        assertThrows(IllegalArgumentException::class.java) {
            YouTubeChatJson.videoId("https://youtube.com.example/watch?v=$id")
        }
        assertEquals("chat", YouTubeChatJson.chatId(JSONObject(
            """{"items":[{"liveStreamingDetails":{"activeLiveChatId":"chat"}}]}""")))
        assertNull(YouTubeChatJson.chatId(JSONObject("""{"items":[]}""")))
    }

    @Test fun youtubeParsesPageAndRetainsServerTimingThroughBackoff() {
        val page = YouTubeChatJson.page(JSONObject("""
            {"nextPageToken":"page2","pollingIntervalMillis":13000,"items":[
             {"id":"one","snippet":{"displayMessage":"hello"},"authorDetails":{"displayName":"Name","isChatOwner":true}},
             {"id":"two","snippet":{"hasDisplayContent":false,"displayMessage":"hidden"},"authorDetails":{"displayName":"Name"}},
             {"id":"three","snippet":{}}
            ]}
        """.trimIndent()))
        assertEquals(listOf(ChatMessage("one", "Name", "hello", badges = listOf("owner"))), page.messages)
        assertEquals("page2", page.nextPageToken)
        assertFalse(page.offline)
        assertEquals(13_000L, YouTubeChatJson.nextDelay(page.pollingIntervalMillis))
        assertEquals(13_000L, YouTubeChatJson.nextDelay(page.pollingIntervalMillis, 2_000))
        assertEquals(22_000L, YouTubeChatJson.nextDelay(page.pollingIntervalMillis, 16_000, 22_000))
        assertEquals(95_000L, YouTubeChatJson.nextDelay(95_000, retryDelay(6)))
        val ended = YouTubeChatJson.page(JSONObject("""{"offlineAt":"2026-12-05T12:00:00Z"}"""))
        assertTrue(ended.offline)
        assertEquals(5_000L, ended.pollingIntervalMillis)
        assertNull(ended.nextPageToken)
    }
}
