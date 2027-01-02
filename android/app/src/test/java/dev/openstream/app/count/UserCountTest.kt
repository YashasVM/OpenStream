package dev.openstream.app.count

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class UserCountTest {
    private fun first(last: String?, today: String): List<String> {
        val message = UserCount.message(last?.let(LocalDate::parse), LocalDate.parse(today), "1.7.0") ?: return emptyList()
        val periods = JSONObject(message).getJSONArray("first")
        return List(periods.length(), periods::getString)
    }

    @Test
    fun eachPeriodIsCountedOnce() {
        assertEquals(listOf("day", "week", "month", "ever"), first(null, "2027-01-06"))
        assertNull(UserCount.message(LocalDate.parse("2027-01-06"), LocalDate.parse("2027-01-06"), "1.7.0"))
        assertEquals(listOf("day"), first("2027-01-04", "2027-01-10"))
        assertEquals(listOf("day", "week"), first("2027-01-10", "2027-01-11"))
        assertEquals(listOf("day", "month"), first("2026-12-31", "2027-01-01"))
        assertEquals(listOf("day", "week", "month"), first("2026-01-06", "2027-01-06"))
    }

    @Test
    fun onlyTheDocumentedFieldsAreSent() {
        val message = JSONObject(UserCount.message(null, LocalDate.parse("2027-01-06"), "1.7.0")!!)
        assertEquals(setOf("app", "version", "os", "first"), message.keys().asSequence().toSet())
    }
}
