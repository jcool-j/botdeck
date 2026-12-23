package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ComposerTest {
    @Test fun onlyForumMessagesSelectThreadsAndRegularSendsStayUnchanged() {
        val message = JSONObject("""{"chat":{"type":"supergroup"},"message_thread_id":27}""")
        assertEquals(0L, forumThread(message))
        message.put("is_topic_message", true)
        assertEquals(27L, forumThread(message))
        message.getJSONObject("chat").put("type", "private")
        assertEquals(0L, forumThread(message))
        val draft = Composer("fixture", -100, 27)
        draft.reply = JSONObject().put("id", 5)
        assertEquals(27L, draft.parameters().getLong("message_thread_id"))
        assertEquals(5L, draft.parameters().getJSONObject("reply_parameters").getLong("message_id"))
        assertFalse(Composer("fixture", -100).parameters().has("message_thread_id"))
        assertFalse(Composer("other", 7).parameters().has("message_thread_id"))
    }


    @Test fun silentAndReplyAreSnapshots() {
        val state = Composer("fixture", -22)
        state.silent = true
        state.reply = JSONObject().put("id", 42)
        val params = state.parameters()
        state.silent = false
        state.reply = null
        assertTrue(params.getBoolean("disable_notification"))
        assertEquals(42, params.getJSONObject("reply_parameters").getInt("message_id"))
        assertEquals(1, state.parameters().length())
    }

    @Test fun invalidLocationsNeverDefaultToZero() {
        for (value in listOf("", "NaN", "Infinity", "-", "90.001", "-91")) assertNull(coordinate(value, 90.0))
        assertEquals(-180.0, coordinate("-180", 180.0))
        assertEquals(0.0, coordinate("0", 90.0))
        assertEquals(31.5, coordinate("31,5", 90.0))
    }

    @Test fun callbacksCountUtf8BytesAndKeepSeparators() {
        val data = "א".repeat(32)
        val rows = inlineRows("בדיקה|callback:$data\nבחר|callback:a|b")
        assertEquals(data, rows.getJSONArray(0).getJSONObject(0).getString("callback_data"))
        assertEquals("a|b", rows.getJSONArray(1).getJSONObject(0).getString("callback_data"))
        for (line in listOf("", "בחר|callback:", "בחר|callback:${data}X", "קישור|file:///example"))
            assertThrows(ApiException::class.java) { inlineRows(line) }
    }

    @Test fun emptyOrInvalidWebhooksAreRejected() {
        for (input in listOf("", "http://example.org", "https://example.org:81", "https://u:p@example.org"))
            assertFalse(validWebhook(input))
        assertTrue(validWebhook("https://example.org:8443/hook"))
    }
}
