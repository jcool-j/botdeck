package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HistoryOrderTest {
    private fun row(id: Long, date: Long) = JSONObject().put("id", id).put("date", date)

    @Test fun equalSecondOrdersPositiveIdsThenKeepsSyntheticEventsStable() {
        val a = row(0, 21)
        val b = JSONObject().put("date", 21)
        val reply = row(8, 21)
        val source = row(7, 21)
        val older = row(11, 20)
        val latest = row(1, 22)
        val input = listOf(a, reply, latest, b, source, older)
        val ordered = orderedHistory(input)
        assertEquals(listOf(older, source, reply, a, b, latest), ordered)
        assertSame(ordered, orderedHistory(ordered))
        assertSame(a, input.first())
    }

    @Test fun unknownTimeNeverFloatsToNowAndStoredFallbackIsStable() {
        val a = JSONObject()
        val b = row(0, -1)
        val local = row(0, 0).put("saved_at", 120)
        val dated = row(55, 115)
        val latest = row(2, 121)
        assertEquals(listOf(a, b, dated, local, latest), orderedHistory(listOf(local, latest, a, dated, b)))
    }
}
