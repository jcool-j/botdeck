package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatSearchTest {
    @Test fun matchesOnlyIdentifiableRowsInTheCurrentTopicNewestFirst() {
        fun row(id: Int, topic: Int, text: String) = JSONObject()
            .put("id", id).put("thread", topic).put("text", text)
        val rows = listOf(row(1, 8, "שָׁלוֹם"), row(2, 9, "שלום"), row(3, 8, "שלום שלום"),
            row(0, 8, "שלום"), row(4, 8, "אחר"))
        assertEquals(listOf(3L, 1L), chatMatches(rows, 8, " שלום "))
        assertTrue(chatMatches(rows, 0, "שלום").isEmpty())
        assertTrue(chatMatches(rows, 8, "  ").isEmpty())
    }

    @Test fun rangesPointAtTheOriginalHebrewUtf16IncludingEmojiAndSpaceRuns() {
        val body = "🎈 שָׁלוֹם   לכולם, שלום לכולם"
        val found = highlightRanges(body, "שלום לכולם")
        assertEquals(listOf("שָׁלוֹם   לכולם", "שלום לכולם"), found.map { body.substring(it) })
        assertEquals(3, found.first().first)
        assertEquals(listOf("CAFÉ"), highlightRanges("CAFÉ", "café").map { "CAFÉ".substring(it) })
        assertTrue(highlightRanges(body, "מחר").isEmpty())
    }

    @Test fun selectionFollowsIdsAcrossNewAndRemovedMessagesWithoutWrapping() {
        val state = ChatSearchState(null)
        val ids = listOf(5L, 3L)
        assertEquals(0, state.select(ids))
        assertEquals(0, state.select(ids, -1))
        assertEquals(1, state.select(ids, 1))
        assertEquals(1, state.select(ids, 1))
        assertEquals(2, state.select(listOf(7L) + ids))
        assertEquals(3L, state.selectedId)
        assertEquals(0, state.select(listOf(7L, 5L)))
        assertEquals(-1, state.select(emptyList()))
        assertNull(state.selectedId)
    }
}
