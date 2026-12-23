package il.botdeck.app

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.android.controller.ActivityController
import java.time.Duration
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OfflineApp::class)
class FeaturesTest {
    private val app get() = RuntimeEnvironment.getApplication() as OfflineApp
    private lateinit var activity: MainActivity
    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        if (this@tree is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).tree())
    }

    private fun runScreen(setup: (JSONObject) -> Unit, check: (ActivityController<MainActivity>) -> Unit) {
        val bot = app.store.saveBot(JSONObject("""{"id":7,"first_name":"Fixture"}"""), "7:fixture")
        setup(bot)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        activity = controller.get()
        try {
            check(controller)
        } finally {
            app.store.removeBot(7)
            app.releaseSend.countDown()
            app.releasePoll.countDown()
            controller.pause().stop().destroy()
        }
    }

    private fun views() = activity.window.decorView.tree()
    private fun label(text: String) = views().filterIsInstance<TextView>().first { it.text.startsWith(text) }
    private fun click(text: String) {
        generateSequence<View>(label(text)) { it.parent as? View }.first { it.isClickable }.performClick()
    }
    private fun dialog() = ShadowAlertDialog.getLatestAlertDialog()
    private fun choose(prefix: String) {
        val list = dialog().listView
        val index = (0 until list.count).first { list.getItemAtPosition(it).toString().startsWith(prefix) }
        list.performItemClick(list.adapter.getView(index, null, list), index, list.getItemIdAtPosition(index))
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < until)
        fail("UI did not reach expected state")
    }

    @Test fun connectionAndRetentionAreAccessibleFromBotList() = runScreen({}, {
        val status = label("מתחבר")
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, status.accessibilityLiveRegion)
        views().first { it.contentDescription == "אפשרויות עבור Fixture" }.performClick()
        choose("שמירת היסטוריה מקומית")
        choose("7 ימים")
        assertEquals(0, app.store.historyDays(7))
        choose("אישור וניקוי")
        await { app.store.historyDays(7) == 7 }
    })

    private fun searchFor(query: String) {
        click("Fixture")
        click("חיפוש במכשיר")
        shadowOf(Looper.getMainLooper()).idle()
        val search = dialog()
        val input = search.window!!.decorView.tree().filterIsInstance<EditText>().single()
        assertEquals(View.LAYOUT_DIRECTION_RTL, input.layoutDirection)
        input.setText(query)
        search.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { dialog() !== search && dialog()?.isShowing == true }
    }

    @Test fun offlineSearchOpensCaptionAndDocumentIsSharedOnlyAfterConfirmation() = runScreen({ bot ->
        app.updates.saveMessage(bot, JSONObject("""{"message_id":4,"caption":"שָׁלוֹם",
            "document":{"file_id":"fixture","file_name":"x.pdf","mime_type":"application/pdf"},
            "chat":{"id":22,"type":"private","first_name":"Chat"}}"""))
    }, {
        searchFor("שלום")
        choose("Chat")
        assertTrue(label("שָׁלוֹם").isShown)
        assertEquals(0, app.accesses.get())
        assertEquals(0, app.downloads.get())
        click("פתיחת מסמך")
        assertEquals(0, app.downloads.get())
        choose("הורדה ופתיחה")
        await { shadowOf(activity).peekNextStartedActivity() != null }
        val chooser = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val open = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("content", open.data!!.scheme)
        assertEquals("application/pdf", open.type)
        assertTrue(open.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertFalse(open.data.toString().contains("fixture"))
        assertEquals(1, app.downloads.get())
    })

    @Test fun searchKeepsMatchedTopicAndHighlightThroughRotationAndUpdates() {
        val forum = JSONObject("""{"id":-100,"type":"supergroup","title":"Forum","is_forum":true}""")
        val message = { id: Int, topic: Int, text: String -> JSONObject().put("chat", forum)
            .put("message_id", id).put("message_thread_id", topic).put("is_topic_message", true).put("text", text) }
        runScreen({ bot ->
            app.updates.saveMessage(bot, message(4, 10, "הודעה שמורה"))
            app.updates.saveMessage(bot, message(5, 20, "נושא אחר"))
        }, { controller ->
            assertTrue(app.polling.await(5, TimeUnit.SECONDS))
            searchFor("הודעה שמורה")
            choose("Forum")
            fun assertLocalMatch() {
                val matchedBubble = label("הודעה שמורה").parent as View
                assertTrue(matchedBubble.isActivated)
                assertTrue(label("תצוגה מקומית").isShown)
                assertFalse(views().filterIsInstance<TextView>().any { it.text == "נושא אחר" })
                assertEquals(0, app.accesses.get())
            }
            assertLocalMatch()
            controller.recreate()
            activity = controller.get()
            assertLocalMatch()

            val bot = app.store.bots().single()
            app.updates.saveMessage(bot, message(6, 10, "עדכון חדש"))
            activity.onChanged(7, -100, roleChanged = true)
            activity.onConnection(bot.getString("credential_revision"), PollStatus(Connection.ONLINE))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            assertTrue(label("עדכון חדש").isShown)
            assertLocalMatch()

            click("רענן")
            await { views().filterIsInstance<EditText>().single().isEnabled }
            assertEquals(1, app.accesses.get())
            assertTrue((label("הודעה שמורה").parent as View).isActivated)
        })
    }

    @Test fun selectedTopicFiltersMessagesAndRoutesTheSend() = runScreen({ bot ->
        for ((id, name) in listOf(10 to "צוות", 20 to "פניות")) {
            val chat = JSONObject("""{"id":-100,"type":"supergroup","title":"Forum","is_forum":true}""")
            app.updates.saveMessage(bot, JSONObject().put("chat", chat).put("message_id", id)
                .put("message_thread_id", id).put("forum_topic_created", JSONObject().put("name", name)))
            app.updates.saveMessage(bot, JSONObject().put("chat", chat).put("message_id", id + 1)
                .put("message_thread_id", id).put("is_topic_message", true).put("text", "msg-$id"))
        }
    }, {
        click("Fixture")
        click("Forum")
        assertTrue(label("msg-20").isShown)
        click("בחירת נושא")
        choose("צוות")
        await { views().filterIsInstance<EditText>().single().isEnabled }
        assertTrue(label("msg-10").isShown)
        assertFalse(views().filterIsInstance<TextView>().any { it.text.toString() == "msg-20" })
        views().filterIsInstance<EditText>().single().setText("reply")
        app.releaseSend.countDown()
        views().first { it.contentDescription == "שלח" }.performClick()
        await { app.store.messages(7, -100).any { it.optLong("id") == 55L } }
        assertEquals(10L, app.sentBodies.single().getLong("message_thread_id"))
        assertEquals(10L, app.store.messages(7, -100).last().getLong("thread"))
    })
}
