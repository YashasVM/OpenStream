package dev.openstream.studio.chat

import org.junit.Assert.*
import org.junit.Test

class ChatRenderStateTest {
    private fun message(id: Int) = ChatMessage(id.toString(), "Author $id", "Message $id")

    @Test fun boundedFeedVersionTracksVisibleChangesOnly() {
        val state = ChatRenderState(ChatStyle(enabled = true, maxMessages = 6))
        assertEquals(0L, state.version)
        assertFalse(state.update(0))
        state.append((1..20).map(::message), 0)
        assertTrue(state.update(0))
        assertEquals(1L, state.version)
        assertEquals((15..20).map { it.toString() }, state.frame.rows.map { it.message.id })
        state.append(listOf(message(20)), 500)
        assertFalse(state.update(500))
        state.style = state.style.copy(fontSizePx = 36)
        assertTrue(state.update(500))
        assertEquals(2L, state.version)
        state.style = state.style.copy(enabled = false)
        assertTrue(state.update(500))
        state.append(listOf(message(21)), 500)
        assertFalse(state.update(500))
        assertTrue(state.frame.rows.isEmpty())
        state.style = state.style.copy(enabled = true)
        assertTrue(state.update(500))
        assertEquals("21", state.frame.rows.last().message.id)
        state.clear()
        assertTrue(state.update(500))
        assertEquals(5L, state.version)
        assertFalse(state.update(600))
    }

    @Test fun fadeOnlySchedulesWhileVisibleAndAdvancesVersionWhenPixelsChange() {
        val state = ChatRenderState(ChatStyle(enabled = true, fadeAfterMillis = 5_000))
        state.append(listOf(message(1)), 0)
        assertTrue(state.update(0))
        assertEquals(5_125L, state.nextFadeDelay(0))
        assertFalse(state.update(5_000))
        assertTrue(state.update(5_500))
        assertEquals(127, state.frame.rows.single().alpha)
        assertEquals(125L, state.nextFadeDelay(5_500))
        assertTrue(state.update(6_000))
        assertNull(state.nextFadeDelay(6_000))
        assertEquals(3L, state.version)
    }
}
