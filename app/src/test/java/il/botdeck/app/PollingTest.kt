package il.botdeck.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OfflineApp::class)
class PollingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("botdeck", Context.MODE_PRIVATE)
    private val cipher = object : BotTokenCipher {
        override fun encrypt(botId: Long, token: String) = "box"
        override fun decrypt(botId: Long, box: String) = "7:fixture"
    }
    private val me = JSONObject("""{"id":7,"first_name":"Fixture"}""")
    private val day = 86_400_000L
    private var now = PollTime(1000 * day, 5 * day)
    private var diskFull = false
    private fun openStore() = Store(app, cipher, { now }) { editor ->
        if (diskFull) {
            editor.apply() // Like Android on commit failure, memory already reflects the edit.
            false
        } else editor.commit()
    }

    private val queue = mutableListOf<Long>()
    private val incoming = mutableMapOf<Long, JSONObject>()
    private val offsets = mutableListOf<Long?>()
    private val acknowledged = mutableListOf<Long>()
    private var beforeResponse: () -> Unit = {}
    private var events = 0

    /** Model Telegram's destructive acknowledgement before the response can reach the client. */
    private fun worker(store: Store) = BotUpdates(store, { token ->
        TelegramApi(token) { target ->
            object : HttpURLConnection(target) {
                val body = ByteArrayOutputStream()
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() = Unit
                override fun getResponseCode() = 200
                override fun getOutputStream() = body
                override fun getInputStream(): java.io.InputStream {
                    assertTrue(target.path.endsWith("/getUpdates"))
                    val params = JSONObject(body.toString("UTF-8"))
                    val offset = if (params.has("offset")) params.getLong("offset") else null
                    offsets.add(offset)
                    if (offset != null) {
                        assertTrue(offset >= 0)
                        acknowledged.addAll(queue.filter { it < offset })
                        queue.removeAll { it < offset }
                    }
                    val updates = JSONArray(queue.map { id ->
                        incoming[id] ?: JSONObject().put("update_id", id).put("message", JSONObject()
                            .put("chat", JSONObject().put("id", 22))
                            .put("message_id", id).put("text", "fixture-$id"))
                    })
                    beforeResponse()
                    return JSONObject().put("ok", true).put("result", updates).toString().byteInputStream()
                }
            }
        }
    }, { _, _, _ -> events++ }, {})

    private fun expectNewSequence(store: Store, bot: JSONObject) {
        val polling = worker(store)
        queue.addAll(listOf(1200L, 1201L))
        polling.pollOnce(bot)
        assertEquals(listOf<Long?>(null), offsets)
        assertTrue(acknowledged.isEmpty())
        assertEquals(listOf(1200L, 1201L), store.messages(7, 22).map { it.getLong("id") })
        polling.pollOnce(bot)
        assertEquals(listOf(null, 1202L), offsets)
        assertEquals(2, events)
        assertEquals(listOf(1200L, 1201L), acknowledged)
        assertTrue(queue.isEmpty())
    }

    @Test fun delayedBatchAndEditKeepOriginalTimesTopicsAndCursorIndependent() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        val polling = worker(store)
        fun message(id: Int, date: Int, topic: Int, text: String) = JSONObject()
            .put("chat", JSONObject("""{"id":-100,"type":"supergroup","title":"פורום","is_forum":true}"""))
            .put("message_id", id).put("date", date).put("text", text)
            .put("is_topic_message", true).put("message_thread_id", topic)

        polling.saveMessage(bot, message(30, 200, 10, "בדיקה תגובה")
            .put("reply_to_message", JSONObject().put("message_id", 10)), outgoing = true)
        val preview = store.chatPreview(7, -100, null)
        incoming[502L] = JSONObject().put("update_id", 502).put("message", message(10, 100, 10, "בדיקה מקור"))
        incoming[501L] = JSONObject().put("update_id", 501).put("message", message(20, 200, 20, "בדיקה אחרת"))
        queue.addAll(listOf(502L, 501L))
        polling.pollOnce(bot)
        assertEquals(503L, store.nextOffset(bot))
        assertEquals(listOf(10L, 20L, 30L), store.messages(7, -100).map { it.getLong("id") })

        val edit = message(10, 100, 10, "בדיקה ערוכה").put("edit_date", 999)
        edit.remove("date")
        edit.remove("message_thread_id")
        incoming[503L] = JSONObject().put("update_id", 503).put("edited_message", edit)
        queue.add(503L)
        polling.pollOnce(bot)
        val restored = openStore()
        val rows = restored.messages(7, -100)
        assertEquals(listOf(10L, 20L, 30L), rows.map { it.getLong("id") })
        assertEquals(100L, rows.first().getLong("date"))
        assertEquals("בדיקה ערוכה", rows.first().getString("text"))
        assertEquals(10L, rows.last().getLong("reply_to"))
        val last = restored.chatPreview(7, -100, preview)!!
        assertEquals("בדיקה תגובה", last.text)
        assertTrue(last.outgoing)
        assertEquals(10L, last.thread)
        assertEquals(listOf(30L, 20L, 10L), restored.search(bot, "בדיקה").map { it.messageId })
        assertEquals(listOf(30L, 10L), chatMatches(rows, 10, "בדיקה"))
        assertEquals(listOf(20L), chatMatches(rows, 20, "בדיקה"))
        assertEquals(listOf(null, 503L), offsets)
        assertEquals(504L, restored.nextOffset(bot))
    }

    @Test fun legacyUnsortedHistoryAndLateArrivalKeepTheNewestFiveHundred() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        fun row(i: Int) = JSONObject().put("id", i).put("text", "שורה $i")
            .put("date", now.wall / 1000 - 600 + i)
        store.saveMessages(77, 22, listOf(row(1)))
        store.saveMessages(7, 23, listOf(row(1)))
        val raw = JSONArray((501 downTo 1).map { row(it) })
        prefs.edit().putString("msgs_7_22", raw.toString()).commit()
        val expected = (2..501).toList()
        assertEquals("שורה 501", store.chatPreview(7, 22, null)?.text)
        assertEquals(expected, store.messages(7, 22).map { it.getInt("id") })
        worker(store).saveMessage(bot, row(1).put("message_id", 1).put("chat", JSONObject().put("id", 22)))
        val saved = JSONArray(prefs.getString("msgs_7_22", null)!!)
        assertEquals(expected, (0 until saved.length()).map { saved.getJSONObject(it).getInt("id") })
        store.setHistoryDays(bot, 7)
        assertEquals(expected, openStore().messages(7, 22).map { it.getInt("id") })
        assertEquals(1, store.messages(7, 23).single().getInt("id"))
        assertEquals(1, store.messages(77, 22).single().getInt("id"))
    }

    @Test fun undatedEntriesStayStableAcrossEditsAndExpireWithoutChangingThePreview() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        val polling = worker(store)
        store.saveMessages(7, 22, listOf(JSONObject().put("text", "ישן")))
        fun message(id: Int) = JSONObject().put("chat", JSONObject().put("id", 22)).put("message_id", id)
        polling.saveMessage(bot, message(2).put("text", "ללא זמן"))
        polling.saveMessage(bot, message(3).put("date", now.wall / 1000 + 1).put("text", "חדש"))
        now = PollTime(now.wall + day, now.elapsed + day)
        store.setHistoryDays(bot, 7)
        polling.saveMessage(bot, message(2).put("text", "עריכה"))
        assertEquals(listOf("ישן", "עריכה", "חדש"), openStore().messages(7, 22).map { it.getString("text") })
        assertEquals("חדש", store.chatPreview(7, 22, null)?.text)
        now = PollTime(now.wall + 7 * day, now.elapsed + 7 * day)
        val restored = openStore()
        restored.pruneExpired()
        assertTrue(restored.messages(7, 22).isEmpty())
    }

    @Test fun legacyHighIdWithoutTimeNeverConfirmsNewSequence() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        prefs.edit().putLong("offset_7", 900000).commit()
        expectNewSequence(store, bot)
    }

    @Test fun emptyPollsDoNotExtendLifetimeAfterEightDays() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        store.recordUpdate(bot, 900000) {}
        val handled = now.wall
        val polling = worker(store)
        repeat(16) {
            now = PollTime(now.wall + day / 2, now.elapsed + day / 2)
            polling.pollOnce(bot)
            if (it == 0) {
                assertEquals(900001L, offsets.last())
                assertEquals(handled, prefs.getLong("offset_time_7", 0))
            } else assertNull(offsets.last())
        }
        offsets.clear()
        expectNewSequence(openStore(), bot)
    }

    @Test fun staleHighIdAfterOfflineGap() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        store.recordUpdate(bot, 900000) {}
        now = PollTime(now.wall + 8 * day, now.elapsed + 8 * day)
        expectNewSequence(openStore(), bot)
    }

    @Test fun inconsistentClocksNeverReviveAnOldCursor() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        val initial = now
        for (jump in listOf(now.copy(wall = now.wall - 1), now.copy(wall = now.wall + 600000),
                now.copy(elapsed = 0), now.copy(elapsed = now.elapsed + 8 * day))) {
            store.recordUpdate(bot, 900000) {}
            now = jump
            worker(store).pollOnce(bot)
            assertNull(offsets.last())
            now = initial
            assertNull(store.nextOffset(bot))
        }
    }

    @Test fun restartDuplicateAndLostResponseAfterConfirmation() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        queue.addAll(listOf(40L, 40L, 41L))
        worker(store).pollOnce(bot)
        assertEquals(2, events)
        val restored = openStore()
        val current = restored.bots().single()
        val polling = worker(restored)
        queue.add(42L)
        beforeResponse = { throw IOException("offline") }
        assertThrows(ApiException::class.java) { polling.pollOnce(current) }
        assertEquals(listOf(42L), queue)
        beforeResponse = {}
        polling.pollOnce(current)
        polling.pollOnce(current)
        assertEquals(listOf(null, 42L, 42L, 43L), offsets)
        assertEquals(3, events)
        assertEquals(listOf(40L, 41L, 42L), restored.messages(7, 22).map { it.getLong("id") })
    }

    @Test fun replacementDuringRequestRejectsOldResponseAndKeepsPendingUpdates() {
        val store = openStore()
        val old = store.saveBot(me, "7:fixture")
        val polling = worker(store)
        queue.add(15L)
        lateinit var replacement: JSONObject
        beforeResponse = { replacement = store.saveBot(me, "7:replacement") }
        polling.pollOnce(old)
        assertEquals(0, events)
        assertTrue(store.messages(7, 22).isEmpty())
        assertNull(store.nextOffset(replacement))
        beforeResponse = {}
        polling.pollOnce(replacement)
        polling.pollOnce(replacement)
        assertEquals(listOf(null, null, 16L), offsets)
        assertEquals(1, events)
    }

    @Test fun failedLocalCommitCannotAcknowledgePendingUpdate() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        val polling = worker(store)
        queue.add(100L)
        polling.pollOnce(bot)
        queue.add(101L)
        diskFull = true
        assertThrows(IllegalStateException::class.java) { polling.pollOnce(bot) }
        assertEquals(1, events)
        assertEquals(1, store.messages(7, 22).size)
        diskFull = false
        polling.pollOnce(bot)
        polling.pollOnce(bot)
        assertEquals(listOf(null, 101L, 101L, 102L), offsets)
        assertEquals(2, events)
        assertEquals(listOf(100L, 101L), acknowledged)
    }

    @Test fun retentionSurvivesRestartAndIsLimitedToTheChosenBot() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        store.saveBot(JSONObject().put("id", 77), "77:fixture")
        val rows = listOf(5, 14, 40).map { days -> JSONObject().put("date", (now.wall - days * day) / 1000) }
        store.saveMessages(7, 22, rows)
        store.saveMessages(77, 22, rows)
        store.recordUpdate(bot, 47) {}
        store.setHistoryDays(bot, 30)
        assertEquals(2, store.messages(7, 22).size)
        val restored = openStore()
        assertEquals(30, restored.historyDays(7))
        restored.setHistoryDays(bot, 7)
        assertEquals(1, restored.messages(7, 22).size)
        assertEquals(48L, restored.nextOffset(bot))
        now = PollTime(now.wall + 3 * day, now.elapsed + 3 * day)
        restored.pruneExpired()
        assertFalse(prefs.contains("msgs_7_22"))
        assertEquals(3, restored.messages(77, 22).size)
        assertEquals(0, restored.historyDays(77))
        restored.removeBot(7)
        assertEquals(0, restored.historyDays(7))
    }

    @Test fun listRefreshReusesOnlyUnchangedPreviewsAndHonorsExpiryAndRollback() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        val rows = (1..500).map { id -> JSONObject().put("id", id).put("text", "הודעה $id")
            .put("date", now.wall / 1000).put("thread", 10) }
        val ids = 20L..31L
        ids.forEach { store.saveMessages(7, it, rows) }
        val before = ids.associateWith { store.chatPreview(7, it, null)!! }
        store.deleteMessage(bot, 22, 500)
        val after = ids.associateWith { store.chatPreview(7, it, before[it])!! }
        assertEquals(11, ids.count { before[it] === after[it] })
        val current = after.getValue(22)
        assertEquals("הודעה 499", current.text)
        assertEquals(10L, current.thread)
        assertNull(store.chatPreview(77, 22, current))
        assertNotSame(current, store.chatPreview(7, 23, current))
        diskFull = true
        assertThrows(IllegalStateException::class.java) {
            store.recordUpdate(bot, 105) { store.saveMessages(7, 22, emptyList()) }
        }
        assertEquals("הודעה 499", store.chatPreview(7, 22, current)?.text)
        store.setHistoryDays(bot, 7)
        val timed = store.chatPreview(7, 22, current)!!
        assertNotSame(current, timed)
        assertSame(timed, store.chatPreview(7, 22, timed))
        now = PollTime(now.wall + 7 * day, now.elapsed + 7 * day)
        assertNull(store.chatPreview(7, 22, timed))
        store.saveMessages(7, 21, emptyList())
        assertNull(store.chatPreview(7, 21, before[21]))
    }

    @Test fun searchIsScopedToVisibleChatsAndCurrentBot() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        val chats = listOf(JSONObject().put("id", 22).put("title", "שָׁלוֹם"))
        store.saveChats(7, chats)
        store.saveChats(77, chats)
        fun rows(text: String) = listOf(JSONObject().put("id", 10).put("text", text))
        store.saveMessages(7, 22, rows("כִּתּוּב"))
        store.saveMessages(77, 22, rows("פרטי"))
        assertNull(store.search(bot, "שלום").single().messageId)
        assertEquals(10L, store.search(bot, "כתּוב").single().messageId)
        assertTrue(store.search(bot, "פרטי").isEmpty())
        store.hideChat(bot, 22)
        assertTrue(store.search(bot, "כתוב").isEmpty())
    }

    @Test fun staleCredentialsAndWrongTopicCannotReopenDeviceHits() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        store.saveChats(7, listOf(JSONObject("""{"id":-10,"title":"פורום","type":"supergroup","is_forum":true}""")))
        store.saveMessages(7, -10, listOf(JSONObject("""{"id":12,"thread":3,"text":"כִּתוב"}""")))
        val key = store.search(bot, "כתוב").single().key
        assertNotNull(store.resolveHit(bot, key, "כתוב"))
        assertNull(store.resolveHit(bot, key.copy(threadId = 5), "כתוב"))
        assertNull(store.resolveHit(bot, key, "משהו אחר"))
        store.saveBot(me, "7:replacement")
        assertTrue(store.search(bot, "פורום").isEmpty())
        assertNull(store.resolveHit(bot, key, "כתוב"))
    }

    @Test fun topicsFromDifferentBotsAndChatsAreIsolated() {
        val store = openStore()
        val first = store.saveBot(me, "7:fixture")
        val second = store.saveBot(JSONObject().put("id", 77), "77:fixture")
        val updates = worker(store)
        fun topic(bot: JSONObject, chatId: Long, title: String) {
            val chat = JSONObject().put("id", chatId).put("type", "supergroup").put("is_forum", true)
            updates.saveMessage(bot, JSONObject().put("chat", chat).put("message_id", 21)
                .put("message_thread_id", 21).put("forum_topic_created", JSONObject().put("name", title)))
        }
        topic(first, -10, "צוות")
        topic(first, -11, "פניות")
        topic(second, -10, "כספים")
        assertTrue(topicLabels(store.messages(7, -10)).getValue(21L).startsWith("צוות"))
        assertTrue(topicLabels(store.messages(7, -11)).getValue(21L).startsWith("פניות"))
        assertTrue(topicLabels(store.messages(77, -10)).getValue(21L).startsWith("כספים"))
        assertEquals(21L, store.search(first, "צוות").single().threadId)
        assertTrue(store.search(first, "כספים").isEmpty())
    }

    @Test fun pollingRecoversAndDoesNotChangeAnotherBotsStatus() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        val other = store.saveBot(JSONObject().put("id", 70), "70:fixture")
        val worker = worker(store)
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        beforeResponse = {
            when (attempts.incrementAndGet()) {
                1 -> throw IOException("offline")
                2 -> Unit
                else -> release.await(8, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        fun await(state: Connection) {
            val deadline = System.nanoTime() + 6_000_000_000L
            while (worker.status(bot.getString("credential_revision")).state != state) {
                if (System.nanoTime() > deadline) fail("Expected $state")
                Thread.sleep(10)
            }
        }
        try {
            worker.startPolling(bot)
            await(Connection.NETWORK)
            assertEquals(Connection.CONNECTING, worker.status(other.getString("credential_revision")).state)
            await(Connection.ONLINE)
        } finally {
            store.removeBot(7)
            release.countDown()
        }
    }

    @Test fun handlerFailureDiscardsStagedEdits() {
        val store = openStore()
        val bot = store.saveBot(me, "7:fixture")
        assertThrows(IllegalStateException::class.java) {
            store.recordUpdate(bot, 8) {
                store.saveChats(7, listOf(JSONObject().put("id", 22)))
                error("handler failed")
            }
        }
        assertTrue(store.chats(7).isEmpty())
        assertNull(store.nextOffset(bot))
    }
}
