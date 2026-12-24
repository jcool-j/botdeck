package il.botdeck.app

import android.app.job.JobScheduler
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OfflineApp::class)
class ScheduledTextTest {
    private val app get() = RuntimeEnvironment.getApplication() as OfflineApp
    private val jobs get() = app.getSystemService(JobScheduler::class.java)!!
    private var time = 1_800_000_000_000L
    private val due = time + 90_000
    private lateinit var queue: ScheduleQueue
    private lateinit var scope: SendScope
    private val text = "סוד לבדיקה בלבד"

    private fun open(wake: ScheduleWake = AndroidScheduleWake(app)) =
        ScheduleQueue(app, wake, { time }) { name -> GcmBotTokenCipher(name) { app.scheduleKey } }

    @Before fun setup() {
        val bot = app.store.saveBot(JSONObject().put("id", 7), "7:fixture")
        scope = SendScope(bot.getString("credential_revision"), 22, 0)
        app.store.saveChats(7, listOf(JSONObject("""{"id":22,"type":"private"}"""),
            JSONObject("""{"id":-100,"type":"supergroup","is_forum":true}""")))
        app.store.saveMessages(7, -100, listOf(JSONObject("""{"id":4,"thread":9}""")))
        queue = open()
    }

    @After fun close() {
        app.releaseSend.countDown()
        app.releaseAccess.countDown()
        queue.close()
        jobs.cancelAll()
    }

    @Test fun persistedJobHasOnlyAnOpaqueIdAndEditAtomicallyInvalidatesOldWake() {
        assertTrue(runCatching { queue.schedule(7, scope, text, time) }.isFailure)
        val id = queue.schedule(7, scope, text, due)
        val job = jobs.allPendingJobs.single()
        assertTrue(job.isPersisted)
        assertFalse(job.isPeriodic)
        assertEquals(setOf("id"), job.extras.keySet())
        assertEquals(id, job.extras.getString("id"))
        queue.readableDatabase.rawQuery("SELECT * FROM deliveries", null).use { c ->
            assertTrue(c.moveToFirst())
            for (i in 0 until c.columnCount) {
                assertFalse(c.getString(i).contains(text))
                assertFalse(c.getString(i).contains("7:fixture"))
            }
        }
        queue.close()
        queue = open()
        assertEquals(text, queue.lookup(7, scope)!!.text)
        assertTrue(runCatching { queue.schedule(7, scope, text, due) }.isFailure)
        val changed = queue.schedule(7, scope, "ערוך", due, id)
        assertNotEquals(changed, id)
        assertFalse(queue.cancel(7, scope, id))
        time = due
        queue.deliver(id)
        assertEquals(0, app.accesses.get())
        app.releaseSend.countDown()
        queue.deliver(changed)
        queue.deliver(changed)
        assertEquals("ערוך", app.sentBodies.single().getString("text"))
        assertEquals(ScheduleState.SENT, queue.lookup(7, scope)!!.state)
        assertEquals("", queue.lookup(7, scope)!!.text)
        assertEquals(1, app.textWrites.get())
        assertTrue(queue.dismiss(7, scope, changed))
    }

    @Test fun forgettingOneChatInvalidatesItsJobsWithoutRemovingOthers() {
        val id = queue.schedule(7, scope, text, due)
        val forum = scope.copy(chat = -100, topic = 9)
        queue.schedule(7, forum, text, due)
        queue.forget(scope.credential, 22)
        assertNull(queue.lookup(7, scope))
        assertEquals(text, queue.lookup(7, forum)!!.text)
        assertEquals(1, jobs.allPendingJobs.size)
        queue.forget(scope.credential)
        assertNull(queue.lookup(7, forum))
        time = due
        queue.deliver(id)
        assertEquals(0, app.textWrites.get())
    }

    @Test fun registrationFailureRollsBackAnEdit() {
        val id = queue.schedule(7, scope, text, due)
        queue.close()
        queue = open(object : ScheduleWake {
            override fun register(job: Int, id: String, delay: Long) = false
            override fun cancel(job: Int) = error("unexpected cancel")
            override fun registered(job: Int, id: String) = AndroidScheduleWake(app).registered(job, id)
        })
        assertTrue(runCatching { queue.schedule(7, scope, "שינוי", due, id) }.isFailure)
        assertEquals(id, queue.lookup(7, scope)!!.id)
    }

    @Test fun scopedCancellationAndRevokedMembershipCannotWrite() {
        val forum = scope.copy(chat = -100, topic = 9)
        val id = queue.schedule(7, forum, text, due)
        val other = app.store.saveBot(JSONObject().put("id", 8), "8:fixture")
        assertNull(queue.lookup(8, forum.copy(credential = other.getString("credential_revision"))))
        assertNull(queue.lookup(7, scope))
        assertNull(queue.lookup(7, forum.copy(topic = 0)))
        assertFalse(queue.cancel(7, scope, id))
        assertFalse(queue.cancel(7, forum.copy(topic = 0), id))
        assertTrue(runCatching { queue.schedule(7, forum.copy(topic = 10), text, due) }.isFailure)
        app.denyMembership = true
        time = due
        queue.deliver(id)
        assertEquals(ScheduleState.BLOCKED, queue.lookup(7, forum)!!.state)
        assertEquals(0, app.textWrites.get())
    }

    @Test fun historyPruningAllowsOnlyExactPendingReplacementInTheSameScope() {
        val forum = scope.copy(chat = -100, topic = 9)
        val id = queue.schedule(7, forum, text, due)
        app.store.saveMessages(7, -100, emptyList())
        queue.close()
        queue = open()
        val other = app.store.saveBot(JSONObject().put("id", 8), "8:fixture")
        assertEquals(setOf(9L), queue.forumTopics(7, scope.credential, -100))
        assertTrue(queue.forumTopics(7, scope.credential, 22).isEmpty())
        assertTrue(queue.forumTopics(8, other.getString("credential_revision"), -100).isEmpty())
        assertTrue(queue.forumTopics(8, scope.credential, -100).isEmpty())
        assertTrue(runCatching { queue.schedule(7, forum.copy(topic = 11), text, due, id) }.isFailure)
        assertTrue(runCatching { queue.schedule(7, forum, text, due, "stale") }.isFailure)
        val changed = queue.schedule(7, forum, "טקסט מעודכן", due, id)
        assertEquals("טקסט מעודכן", queue.lookup(7, forum)!!.text)
        assertTrue(queue.cancel(7, forum, changed))
        assertTrue(queue.dismiss(7, forum, changed))
        assertTrue(queue.forumTopics(7, scope.credential, -100).isEmpty())
        assertTrue(runCatching { queue.schedule(7, forum, text, due) }.isFailure)
        time = due
        queue.deliver(id)
        queue.deliver(changed)
        assertEquals(0, app.textWrites.get())
    }

    @Test fun forumDoesNotFallbackToGeneral() {
        val forum = scope.copy(chat = -100, topic = 9)
        val id = queue.schedule(7, forum, text, due)
        // Retention can remove all locally visible messages before the confirmed due time.
        app.store.saveMessages(7, -100, emptyList())
        assertTrue(app.store.messages(7, -100).isEmpty())
        app.panelMember = JSONObject("""{"status":"administrator","user":{"id":7,"is_bot":true}}""")
        app.sendFailure = """{"ok":true,"result":{"message_id":42,"chat":{"id":-100,"type":"supergroup","is_forum":true},
            "is_topic_message":true,"message_thread_id":9,"text":"fixture"}}"""
        time = due
        app.releaseSend.countDown()
        queue.deliver(id)
        assertEquals(9L, app.sentBodies.single().getLong("message_thread_id"))
        assertEquals(ScheduleState.SENT, queue.lookup(7, forum)!!.state)
        assertEquals(9L, app.store.messages(7, -100).single { it.optLong("id") == 42L }.getLong("thread"))
    }

    private fun duringCheck(action: (String) -> Unit) {
        val id = queue.schedule(7, scope, text, due)
        app.holdAccess = true
        time = due
        val worker = thread { queue.deliver(id) }
        assertTrue(app.accessStarted.await(4, TimeUnit.SECONDS))
        action(id)
        app.releaseAccess.countDown()
        worker.join(4000)
        assertFalse(worker.isAlive)
        queue.deliver(id)
        assertEquals(0, app.textWrites.get())
    }

    @Test fun cancellationDuringPreflightWins() = duringCheck { id ->
        assertTrue(queue.cancel(7, scope, id))
        assertEquals(ScheduleState.CANCELLED, queue.lookup(7, scope)!!.state)
    }

    @Test fun replacementCredentialStopsAnAlreadyStartedCheck() = duringCheck {
        app.store.saveBot(JSONObject().put("id", 7), "7:other")
        assertNull(queue.lookup(7, scope))
    }

    @Test fun lateAfterCheckAndLateAtBootBothExpire() {
        duringCheck { time += MAX_DELAY_MS + 1 }
        assertEquals(ScheduleState.MISSED, queue.lookup(7, scope)!!.state)
        assertEquals(text, queue.lookup(7, scope)!!.text)
        val id = queue.schedule(7, scope.copy(chat = -100), text, time + 60_000)
        time += 60_001 + MAX_DELAY_MS
        queue.deliver(id)
        assertEquals(1, app.accesses.get())
        assertEquals(0, app.textWrites.get())
    }

    @Test fun networkFailureBeforeWriteIsNotAnUncertainSend() {
        val id = queue.schedule(7, scope, text, due)
        app.offline = true
        time = due
        queue.deliver(id)
        app.offline = false
        queue.deliver(id)
        assertEquals(ScheduleState.BLOCKED, queue.lookup(7, scope)!!.state)
        assertEquals(text, queue.lookup(7, scope)!!.text)
        assertEquals(0, app.textWrites.get())
    }

    @Test fun definiteRejectionDoesNotRetry() {
        val id = queue.schedule(7, scope, text, due)
        app.sendFailure = """{"ok":false,"error_code":403,"description":"Forbidden"}"""
        time = due
        app.releaseSend.countDown()
        queue.deliver(id)
        queue.deliver(id)
        assertEquals(1, app.textWrites.get())
        assertEquals(ScheduleState.REJECTED, queue.lookup(7, scope)!!.state)
        assertEquals(text, queue.lookup(7, scope)!!.text)
    }

    @Test fun missingJobIsNotSilentlyRecreatedAndTextCanBeRecovered() {
        val id = queue.schedule(7, scope, text, due)
        jobs.cancelAll()
        assertEquals(ScheduleState.INTERRUPTED, queue.lookup(7, scope)!!.state)
        assertEquals(text, queue.lookup(7, scope)!!.text)
        time = due
        assertFalse(queue.deliver(id))
        assertEquals(0, app.textWrites.get())
        assertTrue(jobs.allPendingJobs.isEmpty())
    }

    @Test fun redeliveryDuringStoppedPreflightRequestsAnotherWakeBeforeClaim() {
        val id = queue.schedule(7, scope, text, due)
        val stopped = java.util.concurrent.atomic.AtomicBoolean()
        app.holdAccess = true
        time = due
        val worker = thread { queue.deliver(id, stopped::get) }
        assertTrue(app.accessStarted.await(4, TimeUnit.SECONDS))
        stopped.set(true)
        assertTrue(queue.deliver(id))
        app.releaseAccess.countDown()
        worker.join(4000)
        assertFalse(worker.isAlive)
        assertEquals(ScheduleState.WAITING, queue.lookup(7, scope)!!.state)
        app.releaseSend.countDown()
        assertFalse(queue.deliver(id))
        assertEquals(1, app.textWrites.get())
        assertEquals(ScheduleState.SENT, queue.lookup(7, scope)!!.state)
    }

    private fun manual(formatted: Boolean = false): SubmittedMessage = SubmittedMessage(text, null,
        JSONObject().put("chat_id", scope.chat).put("text", text).apply {
            if (formatted) put("parse_mode", "HTML")
        })

    @Test fun uncertaintyIsCheckedAtConfirmationAndAgainBeforeScheduledWrite() {
        val manual = manual(formatted = true)
        val ledger = app.store.retryLedger
        val earlier = app.store.claimSend(7, scope, manual, false)
        ledger.complete(earlier, MessageResult(false, uncertain = true))
        assertTrue(runCatching { queue.schedule(7, scope, text, due) }.exceptionOrNull() is RetryConflict)
        assertTrue(jobs.allPendingJobs.isEmpty())
        assertTrue(ledger.dismiss(scope, manual))
        val id = queue.schedule(7, scope, text, due)
        val later = app.store.claimSend(7, scope, manual, false)
        ledger.complete(later, MessageResult(false, uncertain = true))
        time = due
        app.releaseSend.countDown()
        queue.deliver(id)
        queue.deliver(id)
        assertEquals(0, app.textWrites.get())
        assertEquals(ScheduleState.DUPLICATE_RISK, queue.lookup(7, scope)!!.state)
        assertEquals(text, queue.lookup(7, scope)!!.text)
        assertTrue(ledger.snapshot(scope.credential).exact(scope, manual))
    }

    @Test fun scheduledWriteBlocksManualEvenIfConfirmedWhileActiveAndWarnsAfterLostReply() {
        val id = queue.schedule(7, scope, text, due)
        val ledger = app.store.retryLedger
        val manual = manual()
        time = due
        app.sendFailure = "disconnect"
        val worker = thread { queue.deliver(id) }
        try {
            assertTrue(app.sending.await(4, TimeUnit.SECONDS))
            assertTrue(ledger.snapshot(scope.credential).exact(scope, manual))
            for (confirmed in listOf(false, true)) {
                assertTrue(runCatching { app.store.claimSend(7, scope, manual, confirmed) }
                    .exceptionOrNull() is RetryConflict)
            }
            assertFalse(ledger.dismiss(scope, manual))
        } finally {
            app.releaseSend.countDown()
            worker.join(4000)
        }
        assertFalse(worker.isAlive)
        assertEquals(1, app.textWrites.get())
        assertEquals(ScheduleState.UNCERTAIN, queue.lookup(7, scope)!!.state)
        assertTrue(queue.dismiss(7, scope, id))
        assertTrue(ledger.snapshot(scope.credential).exact(scope, manual))
        assertTrue(runCatching { app.store.claimSend(7, scope, manual, false) }
            .exceptionOrNull() is RetryConflict)
        ledger.complete(app.store.claimSend(7, scope, manual, true), MessageResult(true))
        assertFalse(ledger.snapshot(scope.credential).needsConfirmation(scope, manual))
    }

    @Test fun durableFenceSurvivesOverlappingWorkerLostReplyAndReopen() {
        val id = queue.schedule(7, scope, text, due)
        time = due
        app.sendFailure = "disconnect"
        val worker = thread { queue.deliver(id) }
        assertTrue(app.sending.await(4, TimeUnit.SECONDS))
        open().use { second ->
            assertEquals(ScheduleState.UNCERTAIN, second.lookup(7, scope)!!.state)
            assertFalse(second.cancel(7, scope, id))
            second.deliver(id)
        }
        app.releaseSend.countDown()
        worker.join(4000)
        queue.close()
        queue = open()
        queue.deliver(id)
        assertEquals(1, app.textWrites.get())
        assertEquals(ScheduleState.UNCERTAIN, queue.lookup(7, scope)!!.state)
        assertEquals(text, queue.lookup(7, scope)!!.text)
    }
}
