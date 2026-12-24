package il.botdeck.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.content.Context
import android.os.Looper
import android.text.InputType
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
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class OfflineApp : BotDeckApp() {
    val scheduleKey = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
    override val schedules by lazy {
        ScheduleQueue(this, cipher = { name -> GcmBotTokenCipher(name) { scheduleKey } })
    }
    @Volatile var failRetryStorage = false
    fun retryCipherForTest(revision: String): BotTokenCipher {
        check(!failRetryStorage)
        return GcmBotTokenCipher(revision) { scheduleKey }
    }
    override val store by lazy {
        Store(this, object : BotTokenCipher {
            override fun encrypt(botId: Long, token: String) = "fixture-box"
            override fun decrypt(botId: Long, box: String) = "7:fixture"
        }, retryCipherFactory = ::retryCipherForTest)
    }
    val accesses = AtomicInteger()
    val adminLoads = AtomicInteger()
    var protectChat = false
    val downloads = AtomicInteger()
    var moderation = false
    @Volatile var panelMember: JSONObject? = null
    @Volatile var adminTarget: JSONObject? = null
    @Volatile var panelChat: JSONObject? = null
    @Volatile var restrictRight = true
    @Volatile var memberId = 42L
    @Volatile var memberStatus = "member"
    val memberChecks = AtomicInteger()
    val moderationWrites = java.util.concurrent.CopyOnWriteArrayList<Pair<String, JSONObject>>()
    @Volatile var downloadBytes = "abc".toByteArray()
    @Volatile var holdDownload = false
    @Volatile var failDownload = false
    val releaseDownload = CountDownLatch(1)
    val disconnected = AtomicInteger()

    private fun fileStream(): java.io.InputStream = object : java.io.ByteArrayInputStream(downloadBytes) {
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (pos > 0) {
                if (holdDownload) releaseDownload.await(10, TimeUnit.SECONDS)
                if (failDownload) throw java.io.IOException("fixture-private")
            }
            return super.read(bytes, offset, if (pos == 0) minOf(length, 1) else length)
        }
    }
    val sentBodies = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    val uploads = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile var holdUpload = false
    @Volatile var uploadFailure: String? = null
    @Volatile var holdAccess = false
    val accessStarted = CountDownLatch(1)
    val releaseAccess = CountDownLatch(1)
    val releaseUpload = CountDownLatch(1)
    val polls = AtomicInteger()
    val textWrites = AtomicInteger()
    val uploadWrites = AtomicInteger()
    val extraWrites = AtomicInteger()
    val extraBodies = java.util.concurrent.CopyOnWriteArrayList<Pair<String, JSONObject>>()
    @Volatile var denyMembership = false
    val sends = AtomicInteger()
    @Volatile var offline = false
    @Volatile var sendFailure: String? = null
    val sending = CountDownLatch(1)
    val releaseSend = CountDownLatch(1)
    val polling = CountDownLatch(1)
    val releasePoll = CountDownLatch(1)

    override fun client(token: String) = TelegramApi(token) { target ->
        object : HttpURLConnection(target) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() {
                if (target.path.endsWith("test.pdf")) {
                    disconnected.incrementAndGet()
                    releaseDownload.countDown()
                }
            }
            override fun getResponseCode() = 200
            private val body = ByteArrayOutputStream()
            override fun getOutputStream(): java.io.OutputStream {
                if (target.path.endsWith("/sendPhoto")) uploadWrites.incrementAndGet()
                if (target.path.endsWith("/sendMessage") || target.path.endsWith("/editMessageText"))
                    textWrites.incrementAndGet()
                if (ExtraType.entries.any { target.path.endsWith("/" + it.method) }) extraWrites.incrementAndGet()
                return body
            }
            override fun getInputStream(): java.io.InputStream =
                if (target.path.endsWith("test.pdf")) fileStream() else when (target.path.substringAfterLast('/')) {
                "getUpdates" -> {
                    polls.incrementAndGet()
                    polling.countDown()
                    releasePoll.await(15, TimeUnit.SECONDS)
                    """{"ok":true,"result":[{"update_id":15,"message":{"message_id":9,"chat":{"id":22},"text":"late"}}]}"""
                }
                "getChat" -> {
                    accesses.incrementAndGet()
                    if (holdAccess) {
                        accessStarted.countDown()
                        releaseAccess.await(10, TimeUnit.SECONDS)
                    }
                    if (offline) throw java.io.IOException("private")
                    if (panelChat != null) JSONObject().put("ok", true).put("result", panelChat).toString()
                    else if (JSONObject(body.toString("UTF-8")).optLong("chat_id") == -100L)
                        """{"ok":true,"result":{"id":-100,"title":"פורום","type":"supergroup","is_forum":true}}"""
                    else """{"ok":true,"result":{"id":22,"type":"private","has_protected_content":$protectChat}}"""
                }
                "getChatAdministrators" -> {
                    adminLoads.incrementAndGet()
                    check(JSONObject(body.toString("UTF-8")).getLong("chat_id") == -100L)
                    """{"ok":true,"result":[{"status":"administrator","user":{"id":80,"first_name":"מנהל","username":"TeamAdmin"}},
                        {"status":"administrator","is_anonymous":true,"user":{"id":81,"first_name":"מוסתר"}}]}"""
                }
                "getChatMember" -> if (panelMember != null) {
                    val request = JSONObject(body.toString("UTF-8"))
                    val result = when (request.getLong("user_id")) {
                        7L -> panelMember
                        42L -> {
                            check(request.getLong("chat_id") == -100L)
                            memberChecks.incrementAndGet()
                            requireNotNull(adminTarget)
                        }
                        else -> error("Unexpected member")
                    }
                    JSONObject().put("ok", true).put("result", result).toString()
                } else if (denyMembership) """{"ok":true,"result":{"status":"left","user":{"id":7,"is_bot":true}}}"""
                else if (!moderation) {
                    val uid = JSONObject(body.toString("UTF-8")).getLong("user_id")
                    """{"ok":true,"result":{"status":"member","user":{"id":$uid,"is_bot":true}}}"""
                }
                else if (JSONObject(body.toString("UTF-8")).getLong("user_id") == 7L)
                    """{"ok":true,"result":{"status":"administrator","can_restrict_members":$restrictRight,"user":{"id":7,"is_bot":true,"first_name":"Fixture"}}}"""
                else {
                    memberChecks.incrementAndGet()
                    """{"ok":true,"result":{"status":"$memberStatus","user":{"id":$memberId,"is_bot":false,"first_name":"דנה"}}}"""
                }
                "banChatMember", "unbanChatMember", "unpinAllChatMessages", "promoteChatMember", "restrictChatMember", "setChatAdministratorCustomTitle" -> {
                    moderationWrites.add(target.path.substringAfterLast('/') to JSONObject(body.toString("UTF-8")))
                    """{"ok":true,"result":true}"""
                }
                "getFile" -> {
                    downloads.incrementAndGet()
                    """{"ok":true,"result":{"file_path":"documents/test.pdf","file_size":${downloadBytes.size}}}"""
                }
                "sendPhoto" -> {
                    val multipart = body.toString("UTF-8")
                    uploads.add(multipart)
                    if (holdUpload) releaseUpload.await(10, TimeUnit.SECONDS)
                    if (uploadFailure == "disconnect") throw java.io.IOException("private")
                    uploadFailure ?: if (multipart.contains("name=\"chat_id\"\r\n\r\n-100\r\n"))
                        """{"ok":true,"result":{"message_id":56,"chat":{"id":-100,"type":"supergroup","is_forum":true},"photo":[]}}"""
                    else """{"ok":true,"result":{"message_id":6,"chat":{"id":22},"photo":[]}}"""
                }
                "sendPoll", "sendDice", "sendLocation", "sendContact", "sendSticker" -> {
                    val params = JSONObject(body.toString("UTF-8"))
                    extraBodies.add(target.path.substringAfterLast('/') to params)
                    releaseSend.await(10, TimeUnit.SECONDS)
                    if (sendFailure == "disconnect") throw java.io.IOException("private")
                    sendFailure ?: if (params.optLong("chat_id") == -100L)
                        """{"ok":true,"result":{"message_id":65,"chat":{"id":-100,"type":"supergroup","is_forum":true},
                            "message_thread_id":20,"is_topic_message":true,"dice":{"emoji":"🎲","value":4}}}"""
                    else """{"ok":true,"result":{"message_id":65,"chat":{"id":22,"type":"private"}}}"""
                }
                "sendMessage", "editMessageText" -> {
                    val params = JSONObject(body.toString("UTF-8"))
                    sentBodies.add(params)
                    sends.incrementAndGet()
                    sending.countDown()
                    releaseSend.await(10, TimeUnit.SECONDS)
                    if (sendFailure == "disconnect") throw java.io.IOException("private")
                    sendFailure ?: if (params.optLong("chat_id") == -100L)
                        """{"ok":true,"result":{"message_id":55,"chat":{"id":-100,"type":"supergroup","is_forum":true},"text":"reply"}}"""
                    else """{"ok":true,"result":{"message_id":3,"chat":{"id":22},"text":"fixture"}}"""
                }
                else -> error("Unexpected request")
            }.byteInputStream()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OfflineApp::class)
class MainActivityTest {
    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        if (this@tree is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).tree())
    }

    @Test fun launcherOpensRtlAddBotFormAndRejectsInvalidInput() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val views = controller.get().window.decorView.tree()
        val add = views.first { it.contentDescription == "הוסף בוט" }
        assertEquals(View.LAYOUT_DIRECTION_RTL, add.layoutDirection)
        add.performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val input = dialog.window!!.decorView.tree().filterIsInstance<EditText>().single()
        assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, input.inputType and InputType.TYPE_MASK_VARIATION)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, input.importantForAutofill)
        input.setText("invalid")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dialog.isShowing)
        dialog.dismiss()
        assertTrue((controller.get().application as OfflineApp).store.bots().isEmpty())
        controller.pause().stop().destroy()
    }

    private fun awaitUi(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < until)
        fail("Timed out waiting for the simulated UI")
    }

    @Test fun openChatRotateAndDoubleTapPreservesTheNextDraft() {
        val app = RuntimeEnvironment.getApplication() as OfflineApp
        app.store.saveBot(JSONObject("""{"id":7,"first_name":"Fixture","username":"fixture"}"""), "7:fixture")
        app.store.saveChats(7, listOf(JSONObject("""{"id":22,"type":"private","first_name":"Chat"}""")))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        fun views() = controller.get().window.decorView.tree()
        fun clickRow(label: String) {
            shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS)
            val row = views().filterIsInstance<TextView>().first { it.text.toString() == label }
            generateSequence<View>(row) { it.parent as? View }.first { it.isClickable }.performClick()
        }
        fun input() = views().filterIsInstance<EditText>().single()
        try {
            clickRow("Fixture")
            clickRow("Chat")
            awaitUi { input().isEnabled }
            input().setText("fixture")
            controller.recreate()
            awaitUi { input().isEnabled }
            assertEquals("fixture", input().text.toString())
            val send = views().first { it.contentDescription == "שלח" }
            send.performClick()
            send.performClick()
            assertTrue(app.sending.await(5, TimeUnit.SECONDS))
            input().setText("טיוטה חדשה")
            app.releaseSend.countDown()
            awaitUi { app.store.messages(7, 22).size == 1 }
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            assertEquals(1, app.sends.get())
            assertEquals("טיוטה חדשה", input().text.toString())
            views().first { it.contentDescription == "חזרה" }.performClick()
            assertTrue(views().none { it is EditText })
        } finally {
            app.store.removeBot(7)
            app.releaseSend.countDown()
            app.releasePoll.countDown()
            controller.pause().stop().destroy()
        }
    }

    private fun exercisePicker(scenario: String) {
        val app = RuntimeEnvironment.getApplication() as OfflineApp
        fun addBot(id: Long, title: String, token: String) {
            app.store.saveBot(JSONObject().put("id", id).put("first_name", title), token)
            app.store.saveChats(id, listOf(
                JSONObject("""{"id":22,"type":"private","first_name":"Chat"}"""),
                JSONObject("""{"id":23,"type":"private","first_name":"Other"}""")))
        }
        addBot(7, "Fixture", "7:fixture")
        if (scenario == "switch" || scenario == "inFlightSwitch") addBot(8, "Second", "8:fixture")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        fun views() = controller.get().window.decorView.tree()
        fun row(label: String) {
            shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS)
            val text = views().filterIsInstance<TextView>().first { it.text.toString() == label }
            generateSequence<View>(text) { it.parent as? View }.first { it.isClickable }.performClick()
        }
        fun back() = views().first { it.contentDescription == "חזרה" }.performClick()
        try {
            row("Fixture")
            row("Chat")
            awaitUi { views().filterIsInstance<EditText>().single().isEnabled }
            views().first { it.contentDescription == "צרף או בחר אפשרות שליחה" }.performClick()
            awaitUi { ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true }
            val list = ShadowAlertDialog.getLatestAlertDialog().listView
            val photo = (0 until list.count).first { list.getItemAtPosition(it).toString() == "תמונה" }
            list.performItemClick(list.adapter.getView(photo, null, list), photo, list.getItemIdAtPosition(photo))
            shadowOf(Looper.getMainLooper()).idle()
            val picker = shadowOf(controller.get()).nextStartedActivityForResult
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent.action)
            assertEquals("image/*", picker.intent.type)
            when (scenario) {
                "rotate" -> controller.recreate()
                "replace" -> {
                    app.store.saveBot(JSONObject("""{"id":7,"first_name":"Replaced"}"""), "7:replacement")
                    controller.recreate()
                }
                "switch" -> { back(); back(); row("Second"); row("Chat") }
                "other" -> { back(); row("Other") }
            }
            val uri = Uri.parse("content://il.botdeck.fixture/photo")
            shadowOf(app.contentResolver).registerInputStream(uri, "fixture-pixels".byteInputStream())
            // The new Activity after rotation has no shadow record of the old outgoing intent.
            val callback = MainActivity::class.java.getDeclaredMethod("onActivityResult",
                Integer.TYPE, Integer.TYPE, Intent::class.java).apply { isAccessible = true }
            val result = Intent().setData(uri)
            if (scenario == "cancel") callback.invoke(controller.get(), picker.requestCode, Activity.RESULT_CANCELED, null)
            callback.invoke(controller.get(), picker.requestCode, Activity.RESULT_OK, result)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(app.uploads.isEmpty())
            if (scenario == "rotate" || scenario == "inFlightSwitch")
                awaitUi { ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true }
            if (scenario == "rotate") {
                val confirm = ShadowAlertDialog.getLatestAlertDialog()
                assertTrue(confirm.isShowing)
                confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                awaitUi { app.store.messages(7, 22).isNotEmpty() }
                val multipart = app.uploads.single()
                assertTrue(multipart.contains("name=\"chat_id\"\r\n\r\n22\r\n"))
                assertTrue(multipart.contains("name=\"photo\""))
                assertTrue(multipart.contains("fixture-pixels"))
            } else if (scenario == "inFlightSwitch") {
                val oldBot = app.store.bots().first { it.optLong("id") == 7L }
                val original = Composer(oldBot.getString("credential_revision"), 22)
                app.holdUpload = true
                app.uploadFailure = "disconnect"
                ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                awaitUi { app.uploads.size == 1 }
                back(); back(); row("Second"); row("Chat")
                awaitUi { views().filterIsInstance<EditText>().single().isEnabled }
                val field = views().filterIsInstance<EditText>().single()
                field.setText("טיוטה של בוט אחר")
                assertTrue(views().first { it.contentDescription == "צרף או בחר אפשרות שליחה" }.isEnabled)
                app.releaseUpload.countDown()
                awaitUi { app.pendingSend(original) == null }
                assertEquals("טיוטה של בוט אחר", field.text.toString())
                assertFalse(views().filterIsInstance<TextView>().any { it.text.contains("ייתכן שהקובץ") })
                assertEquals(1, app.uploads.size)
            } else {
                awaitUi { views().filterIsInstance<EditText>().single().isEnabled }
                assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
                assertTrue(app.uploads.isEmpty())
                assertTrue(app.store.messages(7, 22).isEmpty())
            }
            assertTrue(app.store.messages(7, 23).isEmpty())
            assertTrue(app.store.messages(8, 22).isEmpty())
        } finally {
            app.store.removeBot(7)
            app.store.removeBot(8)
            app.releaseUpload.countDown()
            app.releasePoll.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test fun rotatedPickerPreservesPhotoAndChat() = exercisePicker("rotate")
    @Test fun cancelledPickerRejectsLateResult() = exercisePicker("cancel")
    @Test fun lateUploadDoesNotChangeAnotherBotWithSameChatId() = exercisePicker("inFlightSwitch")
    @Test fun pickerRejectsDifferentBotWithSameChatId() = exercisePicker("switch")
    @Test fun pickerRejectsDifferentChat() = exercisePicker("other")
    @Test fun pickerRejectsReplacedCredential() = exercisePicker("replace")

    @Test fun recreationUsesOnePollerAndLateWritesCannotRestoreDeletedHistory() {
        val app = RuntimeEnvironment.getApplication() as OfflineApp
        val prefs = app.getSharedPreferences("botdeck", Context.MODE_PRIVATE)
        prefs.edit().putString("chats_7", """[{"id":22,"type":"private","first_name":"Chat","invite_link":"secret"}]""").commit()
        val bot = app.store.saveBot(JSONObject("""{"id":7,"first_name":"Fixture","username":"fixture"}"""), "7:fixture")
        assertFalse(prefs.getString("chats_7", "")!!.contains("secret"))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            assertTrue(app.polling.await(5, TimeUnit.SECONDS))
            controller.recreate()
            val views = controller.get().window.decorView.tree()
            assertTrue(views.filterIsInstance<TextView>().any { it.text.toString() == "Fixture" })
            assertEquals(1, app.polls.get())
            app.store.removeBot(7)
            app.updates.saveMessage(bot, JSONObject("""{"message_id":2,"chat":{"id":22},"text":"late"}"""))
            assertFalse(app.store.recordUpdate(bot, 8) { fail("stale credential") })
            app.store.addJoinRequest(bot, 22, JSONObject().put("user_id", 3))
            assertTrue(app.store.chats(7).isEmpty())
            assertTrue(app.store.messages(7, 22).isEmpty())
            assertTrue(app.store.joinRequests(7, 22).isEmpty())
            assertFalse(prefs.contains("offset_7"))
        } finally {
            app.store.removeBot(7)
            app.releasePoll.countDown()
            controller.pause().stop().destroy()
        }
    }
}
