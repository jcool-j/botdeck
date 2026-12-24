package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ComposerTest {
    @Test fun textOutcomesKeepAmbiguousTransportSeparateFromRejectionAndFailedLocalSave() {
        val api = TelegramApi("7:fixture") { error("No network") }
        for (code in listOf(400, 408, 502)) {
            val ambiguous = messageResult(false, { api }, { throw ApiException("private", code) }, { fail() })
            assertTrue(ambiguous.uncertain)
            assertFalse(ambiguous.accepted)
            assertFalse(ambiguous.notice!!.contains("private"))
        }
        val rejected = messageResult(true, { api }, { throw ApiException("private", 429, 32, true) }, { fail() })
        assertFalse(rejected.uncertain)
        assertFalse(rejected.accepted)
        assertTrue(rejected.notice!!.contains("32"))
        val savedRemotely = messageResult(false, { api }, { JSONObject() }, { error("private") })
        assertTrue(savedRemotely.accepted)
        assertFalse(savedRemotely.uncertain)
        assertTrue(savedRemotely.notice!!.contains("השמירה במכשיר נכשלה"))
    }

    @Test fun unresolvedTextIsScopedAndOnlyAnExactSuccessCanResolveIt() {
        val retries = MessageRetries()
        val scope = SendScope("a", 22, 5)
        val unknown = MessageResult(false, uncertain = true)
        fun request(target: Long? = null, reply: Long = 0) =
            SubmittedMessage("טקסט זהה", target, messageParameters(22, false, reply))
        val plain = request()
        val reply = request(reply = 19)
        val edit = request(19)
        retries.record(scope, plain, unknown)
        assertTrue(retries.needsConfirmation(scope, request()))
        assertFalse(retries.needsConfirmation(scope, edit))
        assertFalse(retries.needsConfirmation(scope.copy(credential = "b"), plain))
        assertFalse(retries.needsConfirmation(scope.copy(chat = 23), plain))
        assertFalse(retries.needsConfirmation(scope.copy(topic = 10), plain))
        retries.record(scope, reply, unknown)
        retries.record(scope, edit, unknown)
        retries.record(scope, request(20), MessageResult(true))
        retries.record(scope, request(19), MessageResult(false))
        retries.record(scope.copy(topic = 10), plain, MessageResult(true))
        assertTrue(retries.needsConfirmation(scope, request(19)))
        assertFalse(retries.needsConfirmation(scope, request(20)))
        retries.record(scope, request(reply = 19), MessageResult(true))
        assertTrue(retries.needsConfirmation(scope, plain))
        retries.record(scope, request(), MessageResult(true))
        assertFalse(retries.needsConfirmation(scope, plain))
        assertTrue(retries.needsConfirmation(scope, edit))
        retries.record(scope, request(19), MessageResult(true))
        assertFalse(retries.needsConfirmation(scope, edit))
    }

    @Test fun identicalContentAcrossMethodsCannotClearAnotherWarning() {
        val retries = MessageRetries()
        val scope = SendScope("a", 22, 5)
        fun request(extra: ExtraType?) = SubmittedMessage("זהה", null, JSONObject(), extra)
        val methods = ExtraType.entries + listOf(null)
        for (method in methods) {
            val submission = request(method)
            assertFalse(retries.needsConfirmation(scope, submission))
            retries.record(scope, submission, MessageResult(false, uncertain = true))
        }
        for ((index, method) in methods.withIndex()) {
            retries.record(scope, request(method), MessageResult(true))
            for ((other, type) in methods.withIndex())
                assertEquals(other > index, retries.needsConfirmation(scope, request(type)))
        }
    }

    @Test fun sendsAreScopedAndAnOlderEditCannotClearANewSession() {
        val owner = Composer("a", -22, 4)
        assertNotEquals(owner.scope, Composer("b", -22, 4).scope)
        assertNotEquals(owner.scope, Composer("a", -21, 4).scope)
        assertNotEquals(owner.scope, Composer("a", -22, 5).scope)
        assertEquals(owner.scope, Composer("a", -22, 4).scope)
        val message = JSONObject().put("id", 9)
        owner.edit = message
        owner.text = "טיוטה"
        owner.reply = JSONObject().put("id", 8)
        val attempt = MessageAttempt(owner, SubmittedMessage("תיקון", 9L, JSONObject()))
        owner.editing = FieldPosition()
        attempt.finish(MessageResult(true))
        assertSame(message, owner.edit)
        assertEquals(8, owner.reply!!.getInt("id"))
        assertEquals("טיוטה", owner.text)
    }

    @Test fun quoteUsesExactUtf16OffsetAndClipsOnlyPermittedEntities() {
        val original = JSONObject().put("id", 31).put("raw_text", "🎈אבג דהו")
        original.replySource(JSONObject("""{"entities":[{"type":"bold","offset":2,"length":3},
            {"type":"text_link","url":"https://example.org","offset":3,"length":1}]}"""))
        val draft = Composer("test", -10, 42)
        draft.reply = original.withQuote(3, 6)
        val snapshot = draft.parameters()
        draft.reply = null
        val reply = snapshot.getJSONObject("reply_parameters")
        assertEquals(31, reply.getInt("message_id"))
        assertEquals(42, snapshot.getInt("message_thread_id"))
        assertEquals(3, reply.getInt("quote_position"))
        assertEquals("בג ", reply.getString("quote"))
        val formats = reply.getJSONArray("quote_entities")
        assertEquals(1, formats.length())
        assertEquals(0, formats.getJSONObject(0).getInt("offset"))
        assertEquals(2, formats.getJSONObject(0).getInt("length"))
        assertFalse(original.has("selection"))
        assertFalse(draft.parameters().has("reply_parameters"))
        assertThrows(ApiException::class.java) { original.withQuote(1, 3) }
    }

    @Test fun captionsOldRecordsAndOversizeQuotes() {
        val record = JSONObject().put("id", 1).put("text", "תמונה")
        assertEquals("", record.quotableText())
        record.replySource(JSONObject().put("caption", "ב".repeat(1025)))
        assertThrows(ApiException::class.java) { record.withQuote(0, 1025) }
        assertEquals(1024, record.withQuote(0, 1024).getJSONObject("selection").getString("quote").length)
        assertEquals("שלום", inlineRows("לחיצה|נתונים:שלום").getJSONArray(0).getJSONObject(0).getString("callback_data"))
    }

    @Test fun apiErrorsHaveHebrewLabelsWithoutRawServerMessages() {
        for (code in listOf(400, 401, 403, 404, 409, 429, 500)) {
            val label = ApiException("Bad request token", code).displayMessage()
            assertFalse(label.any { it in 'a'..'z' || it in 'A'..'Z' })
        }
    }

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
