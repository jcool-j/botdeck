package il.botdeck.app

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.widget.ScrollView
import org.robolectric.shadows.ShadowToast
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
            app.releaseAccess.countDown()
            app.releaseUpload.countDown()
            app.releaseDownload.countDown()
            app.releasePoll.countDown()
            controller.pause().stop().destroy()
        }
    }

    private fun views() = activity.window.decorView.tree()
    private fun label(text: String) = views().filterIsInstance<TextView>().first { it.text.startsWith(text) }
    private fun click(text: String) {
        // ListView attaches visible rows on the next layout pass.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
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

    private fun conversation(bot: JSONObject) {
        for (i in 1..25) {
            val message = JSONObject("""{"message_id":$i,"text":"הודעה $i לדוגמה","date":1733400000,
                "from":{"id":6,"first_name":"דנה"},"chat":{"id":22,"type":"private","first_name":"שיחה"}}""")
            if (i == 24) message.put("reply_to_message", JSONObject().put("message_id", 800))
            if (i == 25) message.put("reply_to_message", JSONObject().put("message_id", 1))
                .put("quote", JSONObject().put("text", "לדוגמה"))
            app.updates.saveMessage(bot, message, outgoing = i % 3 == 0)
        }
    }

    private fun openConversation() {
        click("Fixture")
        click("שיחה")
        await { views().filterIsInstance<EditText>().single().isEnabled }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
    }

    private fun drag(view: View, dx: Int, dy: Int, end: Int = MotionEvent.ACTION_UP) {
        val d = view.resources.displayMetrics.density
        fun dispatch(at: Long, type: Int, x: Int, y: Int) {
            val event = MotionEvent.obtain(0L, at, type, (20 + x) * d, (12 + y) * d, 0)
            view.dispatchTouchEvent(event)
            event.recycle()
        }
        dispatch(0, MotionEvent.ACTION_DOWN, 0, 0)
        dispatch(60, MotionEvent.ACTION_MOVE, dx, dy)
        dispatch(90, end, dx, dy)
    }

    @Test @Config(qualifiers = "en-rUS-w360dp-h740dp-night")
    fun hebrewRtlSwipeThresholdCancelAndReplyOnEnglishDevice() = runScreen(::conversation, {
        openConversation()
        val cell = label("הודעה 2 לדוגמה").parent as ReplyCell
        assertEquals(View.LAYOUT_DIRECTION_RTL, cell.layoutDirection)
        assertTrue(cell.background is TelegramBubble)
        drag(cell, 45, 0)
        drag(cell, 75, 59)
        drag(cell, -64, 1)
        drag(cell, 65, 1, MotionEvent.ACTION_CANCEL)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
        assertFalse(views().any { it.contentDescription == "בטל תשובה או עריכה" })
        drag(cell, 66, 1)
        await { views().any { it.contentDescription == "בטל תשובה או עריכה" } }
        assertTrue(label("תגובה: הודעה 2").isShown)
        views().first { it.contentDescription == "בטל תשובה או עריכה" }.performClick()
        assertFalse(views().any { it.contentDescription == "בטל תשובה או עריכה" })
        assertEquals(0, app.sends.get())
    })

    @Test fun sourceArrivingAfterLocalReplyReordersOpenChatAndRestoresQuoteNavigation() = runScreen({ bot ->
        val reply = JSONObject("""{"message_id":12,"text":"בדיקה תגובה","date":1733400000,
            "reply_to_message":{"message_id":11},"chat":{"id":22,"type":"private","first_name":"שיחה"}}""")
        app.updates.saveMessage(bot, reply, outgoing = true)
    }, {
        openConversation()
        fun cells() = views().filterIsInstance<ReplyCell>().toList()
        assertEquals(12L, cells().single().tag)
        val source = JSONObject("""{"message_id":11,"text":"בדיקה מקור","date":1733400000,
            "from":{"id":6,"first_name":"דנה"},"chat":{"id":22,"type":"private","first_name":"שיחה"}}""")
        app.updates.saveMessage(app.store.bots().single(), source)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertEquals(listOf(11L, 12L), cells().map { it.tag })
        assertTrue(views().any { it.contentDescription?.startsWith("מעבר להודעת המקור · דנה · בדיקה מקור") == true })
        tapQuote()
        assertNotNull(cells().first().foreground)
        assertTrue(returnButton().isShown)
        returnButton().performClick()
        assertNotNull(cells().last().foreground)
        control("חיפוש בשיחה").performClick()
        findText("בדיקה")
        waitForCount("1 מתוך 2")
        assertTrue(cells().last().isActivated)
        control("התאמה ישנה יותר").performClick()
        waitForCount("2 מתוך 2")
        assertTrue(cells().first().isActivated)
        assertEquals(0, app.sends.get())
    })

    @Test fun quotePreviewJumpsToOriginalAndMissingSourceStaysLocal() = runScreen(::conversation, {
        openConversation()
        val source = label("הודעה 1 לדוגמה").parent as ReplyCell
        val count = app.accesses.get()
        val links = views().filter { it.contentDescription?.startsWith("מעבר להודעת המקור") == true }.toList()
        assertEquals(2, links.size)
        links.first().performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("אינה שמורה"))
        links.last().performClick()
        assertNotNull(source.foreground)
        val scroll = views().filterIsInstance<ScrollView>().single()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1800))
        assertNull(source.foreground)
        assertEquals(count, app.accesses.get())
        scroll.scrollTo(0, 0)
        assertTrue(views().first { it.contentDescription == "חזרה לתחתית השיחה" }.isShown)
    })

    private fun selectQuote() {
        openConversation()
        (label("הודעה 2 לדוגמה").parent as View).performLongClick()
        await { dialog()?.isShowing == true }
        choose("בחירת ציטוט")
        val form = dialog()
        val input = form.window!!.decorView.tree().filterIsInstance<EditText>().single()
        input.setSelection(8, 14)
        form.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { views().filterIsInstance<EditText>().single().isEnabled }
        assertTrue(label("תגובה: לדוגמה").isShown)
    }

    @Test fun longPressQuoteSelectionSendsOnlyTheChosenWords() = runScreen(::conversation, {
        selectQuote()
        views().filterIsInstance<EditText>().single().setText("תשובה")
        app.releaseSend.countDown()
        views().first { it.contentDescription == "שלח" }.performClick()
        await { app.sentBodies.isNotEmpty() }
        val params = app.sentBodies.single().getJSONObject("reply_parameters")
        assertEquals(2, params.getInt("message_id"))
        assertEquals(8, params.getInt("quote_position"))
        assertEquals("לדוגמה", params.getString("quote"))
    })

    private fun assertQuoteMenu(chatProtected: Boolean, messageProtected: Boolean) = runScreen({ bot ->
        app.protectChat = chatProtected
        app.updates.saveMessage(bot, JSONObject("""{"message_id":2,"text":"הודעה לדוגמה",
            "chat":{"id":22,"type":"private","first_name":"שיחה"}}""")
            .put("has_protected_content", messageProtected))
    }, {
        openConversation()
        (label("הודעה לדוגמה").parent as ReplyCell).performLongClick()
        await { dialog()?.isShowing == true }
        val list = dialog().listView
        val actions = (0 until list.count).map { list.getItemAtPosition(it).toString() }
        assertTrue("תגובה" in actions)
        assertEquals(!chatProtected && !messageProtected, "בחירת ציטוט" in actions)
        dialog().dismiss()
    })

    @Test fun protectedChatAllowsReplyButNotQuoteSelection() = assertQuoteMenu(true, false)
    @Test fun protectedMessageAllowsReplyButNotQuoteSelection() = assertQuoteMenu(false, true)
    @Test fun unprotectedMessageOffersReplyAndQuoteSelection() = assertQuoteMenu(false, false)

    @Test @Config(qualifiers = "en-rUS-w360dp-h580dp")
    fun replyingAtBottomAfterOpeningSearchHitStaysAtBottom() = runScreen(::conversation, {
        searchFor("הודעה 2 לדוגמה")
        openResult("שיחה")
        click("רענן")
        await { views().filterIsInstance<EditText>().single().isEnabled }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        fun chatScroll() = views().filterIsInstance<ScrollView>().single()
        fun bottomY(scroll: ScrollView) = scroll.getChildAt(0).height - scroll.height
        val initial = chatScroll()
        assertTrue(bottomY(initial) - initial.scrollY > 300)
        initial.scrollTo(0, bottomY(initial))
        (label("הודעה 25 לדוגמה").parent as ReplyCell).performLongClick()
        await { dialog()?.isShowing == true }
        choose("תגובה")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertTrue(label("תגובה: הודעה 25").isShown)
        val after = chatScroll()
        assertTrue(bottomY(after) > 300)
        assertEquals(bottomY(after), after.scrollY)
        assertTrue((label("הודעה 2 לדוגמה").parent as ReplyCell).isActivated)
    })

    @Test @Config(qualifiers = "en-rUS-w320dp-h580dp")
    fun settingsAndAttachmentActionsStayHebrew() = runScreen(::conversation, {
        fun assertHebrew() {
            val list = dialog().listView
            for (i in 0 until list.count) {
                val item = list.getItemAtPosition(i).toString()
                assertTrue(item, item.any { it in 'א'..'ת' })
                assertFalse(item, item.any { it in 'A'..'Z' || it in 'a'..'z' })
            }
        }
        views().first { it.contentDescription == "אפשרויות עבור Fixture" }.performClick()
        assertHebrew()
        dialog().dismiss()
        openConversation()
        views().first { it.contentDescription == "צרף או בחר אפשרות שליחה" }.performClick()
        await { dialog()?.isShowing == true }
        assertHebrew()
        choose("עיצוב טקסט")
        assertHebrew()
        choose("סימנים")
        views().first { it.contentDescription == "צרף או בחר אפשרות שליחה" }.performClick()
        await { dialog()?.isShowing == true }
        choose("פעולת צ'אט")
        assertHebrew()
    })

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w390dp-h790dp-mdpi")
    fun renderSyntheticConversation() = renderExample(false)

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w390dp-h790dp-night-mdpi")
    fun renderSyntheticConversationDark() = renderExample(true)

    private fun renderExample(night: Boolean) = runScreen({ bot ->
        for ((i, text) in listOf("בוקר טוב, מתי נפגשים?", "בשעה עשר ליד הכניסה הראשית",
            "אפשר לשלוח גם את התוכנית להיום?", "כן, כבר שולחים", "מצאתי את התוכנית!", "מצוין, נתראה בקרוב").withIndex()) {
            val message = JSONObject("""{"message_id":${i+1},"date":1733400000,"from":{"id":6,"first_name":"דנה"},
                "chat":{"id":22,"type":"private","first_name":"דנה לוי"}}""").put("text", text)
            if (i == 2) message.put("reply_to_message", JSONObject().put("message_id", 2))
            message.put("date", 1733400000 + i * 60)
            if (i == 4) message.put("document", JSONObject("""{"file_id":"fixture","file_name":"תוכנית.pdf","mime_type":"application/pdf"}"""))
            app.updates.saveMessage(bot, message, outgoing = i % 2 == 1)
        }
        val rows = listOf("יובל כהן" to "תודה על העזרה!", "קהילת השכונה" to "ההרשמה נפתחה",
            "מיכל" to "אשמח לקבל פרטים נוספים", "צוות ההפקה" to "הפגישה נקבעה ליום רביעי",
            "עומר" to "מעולה, תודה", "עדכונים" to "לוח הפעילויות החדש כבר כאן")
        for ((i, row) in rows.withIndex()) {
            val chat = JSONObject().put("id", 30 + i).put("first_name", row.first).put("type", "private")
            app.updates.saveMessage(bot, JSONObject().put("message_id", i + 1).put("chat", chat)
                .put("date", 1733399700 - i * 1080).put("text", row.second))
        }
    }, {
        fun capture(name: String) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            val view = activity.findViewById<View>(android.R.id.content)
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            assertTrue(bitmap.width > 250)
            val bar = bitmap.getPixel(bitmap.width / 2, 2)
            assertEquals(night, android.graphics.Color.red(bar) < 128)
            val output = java.io.File("build/reports/botdeck").apply { mkdirs() }
            java.io.File(output, "$name.jpg").outputStream().use {
                assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 86, it))
            }
        }
        click("Fixture")
        if (!night) capture("list")
        click("דנה לוי")
        await { views().filterIsInstance<EditText>().single().isEnabled }
        capture(if (night) "night" else "chat")
        assertEquals(0, app.downloads.get())
    })

    private fun dialogs() = views().filterIsInstance<android.widget.ListView>().single()

    @Test @Config(qualifiers = "en-rUS-w360dp-h580dp")
    fun largeListAndConversationWorkload() = runScreen({ bot ->
        val chats = (1000L..1159L).map { id ->
            JSONObject().put("id", id).put("type", "private").put("first_name", "שיחה $id")
        }
        app.store.saveChats(bot.getLong("id"), chats)
        chats.forEach { chat ->
            val chatId = chat.getLong("id")
            val count = if (chatId == 1000L) 500 else 40
            app.store.saveMessages(7, chatId, (1..count).map { id ->
                JSONObject().put("id", id).put("text", "פריט $chatId/$id!")
                    .put("date", 1733400000L + id + if (id > 250) 86400L else 0L)
                    .put("from_id", 5L).put("from", "דנה").apply {
                        if (id == 500) put("reply_to", 1)
                    }
            })
        }
    }, {
        fun layout() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        fun rows() = views().filter { it.tag is Long }.toList()
        layout()
        assertEquals(1, rows().size)
        click("Fixture")
        layout()
        val first = rows()
        val list = dialogs()
        assertEquals(161, list.count) // includes the search header
        assertTrue(list.adapter.hasStableIds())
        assertTrue(first.size in 1..12)
        assertEquals(1000L, first.first().tag)
        // Incremental scrolling feeds the recycle bin. A direct position jump may
        // allocate new children before the old ones are detached at layout end.
        val originalIds = first.associateWith { it.tag }
        var rebound = false
        repeat(16) {
            list.scrollListBy(90)
            layout()
            rebound = rebound || rows().any { it in originalIds && it.tag != originalIds[it] }
        }
        assertTrue("Scrolled rows should bind a different chat", rebound)
        list.setSelectionFromTop(93, -5)
        layout()
        assertTrue(rows().size in 1..12)
        assertEquals(1092L, rows().first().tag)
        assertTrue(label("פריט 1092/40!").isShown)
        assertTrue(control("אפשרויות עבור שיחה 1092").isShown)
        val before = rows()
        activity.onChanged(7, 1092, false)
        layout()
        assertSame(list, dialogs())
        assertTrue(rows().any { it in before })
        assertEquals(-5, rows().first().top - list.paddingTop)
        click("שיחה 1092")
        layout()
        assertEquals(40, rows().size)
        assertTrue(label("פריט 1092/40!").isShown)
        control("חזרה").performClick()
        layout()
        assertEquals(1092L, rows().first().tag)
        dialogs().setSelectionFromTop(0, 0)
        layout()
        click("שיחה 1000")
        layout()
        val chat = views().filterIsInstance<ScrollView>().single()
        assertEquals(60, rows().size)
        assertEquals(441L, rows().first().tag)
        assertEquals(500L, rows().last().tag)
        assertTrue(views().any { it.contentDescription?.endsWith("פריט 1000/1!") == true })
        val edge = rows().first()
        chat.scrollTo(0, edge.top + 3)
        layout()
        assertEquals(120, rows().size)
        val same = rows().single { it.tag == 441L }
        assertEquals(-3, same.top - chat.scrollY)
        chat.scrollTo(0, chat.getChildAt(0).height)
        layout()
        tapQuote()
        layout()
        assertTrue(returnButton().isShown)
        assertTrue(chat.scrollY < rows().first().bottom)
        assertEquals(1L, rows().first().tag)
        assertEquals(60, rows().size)
        returnButton().performClick()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        assertEquals(60, rows().size)
        assertEquals(500L, rows().last().tag)
        // Exercise the full-history diff checks after explicitly loading all pages.
        repeat(8) {
            label("הצגת הודעות קודמות").performClick()
            layout()
        }
        val bubbles = rows()
        assertEquals(500, bubbles.size)
        assertEquals(502, (chat.getChildAt(0) as ViewGroup).childCount)
        chat.scrollTo(0, bubbles[247].top + 8)
        layout()
        assertEquals(500, rows().count { it in bubbles })
        activity.onChanged(7, 1000, false)
        layout()
        assertEquals(500, rows().count { it in bubbles })
        assertEquals(-8, rows()[247].top - chat.scrollY)
        val changed = app.store.messages(7, 1000)
        changed.first().put("text", "מקור מתוקן")
        app.store.saveMessages(7, 1000, changed)
        activity.onChanged(7, 1000, false)
        layout()
        // Only the edited source and its reply preview should need new views.
        assertEquals(498, rows().count { it in bubbles })
        assertEquals(-8, rows()[247].top - chat.scrollY)
        assertEquals(502, (chat.getChildAt(0) as ViewGroup).childCount)
        assertTrue(views().any { it.contentDescription?.endsWith("מקור מתוקן") == true })
        control("חיפוש בשיחה").performClick()
        findText("פריט 1000/248!")
        waitForCount("1 מתוך 1")
        assertTrue(bubbles[247].isActivated)
        control("סגירת החיפוש").performClick()
        layout()
        tapQuote()
        assertTrue(returnButton().isShown)
        returnButton().performClick()
        assertFalse(returnButton().isShown)
        drag(bubbles[247], 70, 0)
        await { views().any { it.contentDescription == "בטל תשובה או עריכה" } }
        assertTrue(label("תגובה: פריט 1000/248!").isShown)
        assertEquals(0, app.sends.get())
    })

    @Test @Config(qualifiers = "en-rUS-w360dp-h580dp")
    fun longTopicSearchLoadsOlderMatchesAndKeepsDraftAcrossUpdatesAndRotation() = runScreen({ _ ->
        app.store.saveChats(7, listOf(JSONObject("""{"id":-100,"type":"supergroup","is_forum":true,"title":"פורום"}""")))
        app.store.saveMessages(7, -100, (1..500).map { id ->
            JSONObject().put("id", id).put("thread", if (id == 33) 20 else 10)
                .put("text", if (id in listOf(33, 60, 450)) "התאמה $id" else "פריט $id")
        })
    }, { controller ->
        click("Fixture")
        click("פורום")
        await { views().filterIsInstance<EditText>().single().isEnabled }
        fun layout() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        fun rows() = views().filterIsInstance<ReplyCell>().toList()
        fun row(id: Long) = rows().single { it.tag == id }
        fun scroll() = views().filterIsInstance<ScrollView>().single()
        layout()
        assertEquals(60, rows().size)
        findField().setText("טיוטה מקומית")
        scroll().scrollTo(0, row(470).top + 5)
        layout()
        control("חיפוש בשיחה").performClick()
        findText("התאמה")
        waitForCount("1 מתוך 2")
        assertTrue(row(450).isActivated)
        control("התאמה ישנה יותר").performClick()
        waitForCount("2 מתוך 2")
        layout()
        assertTrue(row(60).isActivated)
        assertEquals(60, rows().size)
        assertTrue(row(60).top in scroll().scrollY until scroll().scrollY + scroll().height)
        assertFalse(rows().any { it.tag == 33L })
        controller.recreate()
        activity = controller.get()
        waitForCount("2 מתוך 2")
        layout()
        assertTrue(row(60).isActivated)
        val bot = app.store.bots().single()
        app.store.deleteMessage(bot, -100, 60)
        activity.onChanged(7, -100, false)
        layout()
        waitForCount("1 מתוך 1")
        assertTrue(row(450).isActivated)
        control("סגירת החיפוש").performClick()
        await { views().filterIsInstance<EditText>().any { it.isShown && it.isEnabled } }
        layout()
        assertEquals("טיוטה מקומית", findField().text.toString())
        assertEquals(-5, row(470).top - scroll().scrollY)
        app.updates.saveMessage(bot, JSONObject("""{"message_id":501,"message_thread_id":10,
            "is_topic_message":true,"chat":{"id":-100,"type":"supergroup","title":"פורום"},"text":"חדשה"}"""))
        layout()
        assertEquals(501L, rows().last().tag)
        assertEquals(-5, row(470).top - scroll().scrollY)
        assertEquals(0, app.sends.get())
    })

    @Test @Config(qualifiers = "en-rUS-w360dp-h580dp")
    fun globalHitOutsideInitialWindowOpensLocallyAndReturnsToSearch() = runScreen({ _ ->
        app.store.saveChats(7, listOf(JSONObject("""{"id":22,"type":"private","first_name":"ארכיון"}""")))
        app.store.saveMessages(7, 22, (1..240).map { id ->
            JSONObject().put("id", id).put("text", if (id == 80) "יעד ייחודי" else "שורה $id")
        })
    }, {
        searchFor("יעד ייחודי")
        openResult("ארכיון")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        val target = label("יעד ייחודי").parent as ReplyCell
        val scroll = views().filterIsInstance<ScrollView>().single()
        assertTrue(target.isActivated)
        assertTrue(target.top in scroll.scrollY until scroll.scrollY + scroll.height)
        assertEquals(60, views().filterIsInstance<ReplyCell>().count())
        scroll.scrollTo(0, 0)
        val first = views().filterIsInstance<ReplyCell>().first()
        val offset = first.top - scroll.scrollY
        assertTrue(label("הצגת הודעות קודמות").performClick())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertEquals(109, views().filterIsInstance<ReplyCell>().count())
        assertEquals(offset, views().single { it.tag == first.tag }.top - scroll.scrollY)
        assertTrue(target.isActivated)
        scroll.scrollTo(0, scroll.getChildAt(0).height)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertEquals(169, views().filterIsInstance<ReplyCell>().count())
        control("חזרה לתחתית השיחה").performClick()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertEquals(240L, views().filterIsInstance<ReplyCell>().last().tag)
        control("חזרה").performClick()
        waitResults(1)
        assertEquals("יעד ייחודי", findField().text.toString())
        assertEquals(0, app.accesses.get())
        assertEquals(0, app.downloads.get())
        assertEquals(0, app.sends.get())
    })

    @Test @Config(qualifiers = "en-rUS-w360dp-h580dp")
    fun distantReplySurvivesRotationAndLosesReturnAfterOffscreenDeletion() = runScreen({ _ ->
        app.store.saveChats(7, listOf(JSONObject("""{"id":22,"type":"private","first_name":"ארכיון"}""")))
        app.store.saveMessages(7, 22, (1..150).map { id ->
            JSONObject().put("id", id).put("text", "הודעה $id").apply {
                if (id == 150) put("reply_to", 1)
            }
        })
    }, { controller ->
        click("Fixture")
        click("ארכיון")
        fun layout() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        layout()
        tapQuote()
        layout()
        assertTrue(returnButton().isShown)
        controller.recreate()
        activity = controller.get()
        layout()
        assertEquals(1L, views().filterIsInstance<ReplyCell>().first().tag)
        assertTrue(returnButton().isShown)
        app.store.deleteMessage(app.store.bots().single(), 22, 150)
        activity.onChanged(7, 22, false)
        layout()
        assertFalse(returnButton().isShown)
        assertEquals(1L, views().filterIsInstance<ReplyCell>().first().tag)
        control("חזרה לתחתית השיחה").performClick()
        layout()
        assertEquals(149L, views().filterIsInstance<ReplyCell>().last().tag)
        assertEquals(0, app.sends.get())
    })

    @Test fun removingADayRebindsTheNewGroupEdgeAndKeepsTopicsSeparate() = runScreen({ _ ->
        app.store.saveChats(7, listOf(JSONObject("""{"id":-100,"type":"supergroup","is_forum":true,"title":"קבוצה"}""")))
        app.store.saveMessages(7, -100, (1..40).map { id ->
            JSONObject().put("id", id).put("from", "דנה").put("from_id", 5)
                .put("date", 1733400000L + id + if (id >= 20) 86400L else 0L)
                .put("thread", if (id == 35) 20 else 10).put("text", "שורה $id")
        })
    }, {
        click("Fixture")
        click("קבוצה")
        fun cells() = views().filterIsInstance<ReplyCell>().associateBy { it.tag }
        fun dates() = (views().filterIsInstance<ScrollView>().single().getChildAt(0) as ViewGroup)
            .tree().filterIsInstance<TextView>().filter { it.parent !is ReplyCell }.map { it.text.toString() }.toList()
        val original = cells()
        val headers = dates()
        assertEquals(2, headers.size)
        assertNull(original[35L])
        assertFalse(original.getValue(21L).tree().filterIsInstance<TextView>().any { it.text == "דנה" })
        app.store.saveMessages(7, -100, app.store.messages(7, -100).drop(20))
        activity.onChanged(7, -100, false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(listOf(headers.last()), dates())
        assertNotSame(original[21L], cells()[21L])
        assertSame(original[22L], cells()[22L])
        assertTrue(cells().getValue(21L).tree().filterIsInstance<TextView>().any { it.text == "דנה" })
        click("בחירת נושא")
        choose("נושא ‎#20")
        assertEquals(setOf<Any?>(35L), cells().keys)
        assertEquals(0, app.sends.get())
    })

    @Test fun listRefreshOpensTheNewLastTopicAfterRemovingThePreviousPreview() = runScreen({ bot ->
        for (topic in listOf(10, 20)) app.updates.saveMessage(bot, JSONObject("""
            {"message_id":$topic,"message_thread_id":$topic,"is_topic_message":true,"text":"תוכן $topic",
             "chat":{"id":-100,"type":"supergroup","title":"פורום","is_forum":true}}"""))
    }, {
        click("Fixture")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertTrue(label("‎#20 · תוכן 20").isShown)
        app.store.deleteMessage(app.store.bots().single(), -100, 20)
        activity.onChanged(7, -100, false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertTrue(label("‎#10 · תוכן 10").isShown)
        click("פורום")
        assertTrue(label("בחירת נושא · נושא ‎#10").isShown)
        assertTrue(label("תוכן 10").isShown)
    })

    @Test @Config(qualifiers = "en-rUS-w360dp-h580dp")
    fun listKeepsVisibleChatOnReorderBackAndRecreation() = runScreen({ bot ->
        // rememberChat sorts by wall-clock seconds. Crossing a second can put
        // row 112 at the end, where the requested scroll offset is impossible.
        app.store.saveChats(bot.getLong("id"), (100..127).map { id ->
            JSONObject().put("id", id).put("first_name", "שיחה $id").put("type", "private")
                .put("last_seen", 1733400000L - id)
        })
    }, { controller ->
        click("Fixture")
        fun layout() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        fun row() = views().first { it.tag == 112L }
        layout()
        dialogs().setSelectionFromTop(13, -8)
        layout()
        assertEquals(-8, row().top - dialogs().paddingTop)
        val bot = app.store.bots().single()
        val chats = app.store.chats(7)
        app.store.saveChats(7, listOf(chats.last()) + chats.dropLast(1))
        activity.onChanged(7, 127, false)
        layout()
        assertEquals(-8, row().top - dialogs().paddingTop)
        click("שיחה 113")
        views().first { it.contentDescription == "חזרה" }.performClick()
        layout()
        assertEquals(-8, row().top - dialogs().paddingTop)
        controller.recreate()
        activity = controller.get()
        layout()
        assertEquals(-8, row().top - dialogs().paddingTop)
        dialogs().setSelectionFromTop(0, 0)
        layout()
        activity.onChanged(bot.getLong("id"), 100, false)
        layout()
        assertEquals(0, dialogs().firstVisiblePosition)
        assertEquals(0, dialogs().getChildAt(0).top)
    })

    @Test @Config(qualifiers = "en-rUS-w360dp-h520dp")
    fun readingPositionSurvivesRemovalAboveRotationAndAnEdit() = runScreen(::conversation, { controller ->
        openConversation()
        fun scroll() = views().filterIsInstance<ScrollView>().single()
        fun row() = label("הודעה 8 לדוגמה").parent as View
        fun checkAnchor() {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
            assertEquals(-5, row().top - scroll().scrollY)
        }
        scroll().scrollTo(0, row().top + 5)
        val bot = app.store.bots().single()
        val before = row().top
        app.store.deleteMessage(bot, 22, 2)
        activity.onChanged(7, 22, false)
        checkAnchor()
        assertTrue(row().top < before)
        controller.recreate()
        activity = controller.get()
        checkAnchor()
        (label("הודעה 9 לדוגמה").parent as ReplyCell).performLongClick()
        await { dialog()?.isShowing == true }
        choose("עריכה")
        checkAnchor()
        assertTrue(label("עריכת הודעה").isShown)
        views().first { it.contentDescription == "בטל תשובה או עריכה" }.performClick()
        checkAnchor()
        assertEquals(0, app.sends.get())
    })

    @Test @Config(qualifiers = "en-rUS-w360dp-h520dp")
    fun bottomTracksNewMessagesButNotWhileReadingEarlierOnes() = runScreen(::conversation, {
        openConversation()
        fun scroll() = views().filterIsInstance<ScrollView>().single()
        fun append(id: Int) {
            val bot = app.store.bots().single()
            app.updates.saveMessage(bot, JSONObject("""{"message_id":$id,"text":"תוספת $id",
                "chat":{"id":22,"type":"private","first_name":"שיחה"}}"""))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        }
        append(26)
        assertEquals(scroll().getChildAt(0).height - scroll().height, scroll().scrollY)
        scroll().scrollTo(0, 70)
        append(27)
        assertEquals(70, scroll().scrollY)
    })

    private fun returnButton() = views().first { it.contentDescription == "חזרה להודעה שממנה קפצתם" }
    private fun tapQuote() = views().last {
        it.contentDescription?.startsWith("מעבר להודעת המקור") == true
    }.performClick()

    @Test @Config(qualifiers = "en-rUS-w360dp-h520dp")
    fun quoteReturnSurvivesRotationAndClearsOnUseOrHistoryChange() = runScreen(::conversation, { controller ->
        openConversation()
        assertFalse(returnButton().isShown)
        tapQuote()
        assertTrue(returnButton().isShown)
        controller.recreate()
        activity = controller.get()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertTrue(returnButton().isShown)
        returnButton().performClick()
        val origin = label("הודעה 25 לדוגמה").parent as ReplyCell
        assertNotNull(origin.foreground)
        assertFalse(returnButton().isShown)
        tapQuote()
        assertTrue(returnButton().isShown)
        app.store.deleteMessage(app.store.bots().single(), 22, 25)
        activity.onChanged(7, 22, false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertFalse(returnButton().isShown)
        assertEquals(0, app.sends.get())
    })

    @Test fun quoteNavigationStaysLocalAndDoesNotLeakIntoANewChatSession() = runScreen(::conversation, {
        searchFor("הודעה 25 לדוגמה")
        openResult("שיחה")
        tapQuote()
        assertTrue(returnButton().isShown)
        assertEquals(0, app.accesses.get())
        views().first { it.contentDescription == "חזרה" }.performClick()
        waitResults(1)
        control("סגירת החיפוש").performClick()
        click("שיחה")
        assertFalse(returnButton().isShown)
    })

    @Test @Config(qualifiers = "en-rUS-w360dp-h520dp")
    fun switcherShowsActiveBotAndResetsPositionEvenWithMatchingChatIds() = runScreen({ bot ->
        val other = app.store.saveBot(JSONObject("""{"id":8,"first_name":"שני"}"""), "8:fixture")
        for (owner in listOf(bot, other)) {
            app.store.saveChats(owner.getLong("id"), (100..125).map {
                JSONObject().put("id", it).put("first_name", "שיחה $it").put("type", "private")
            })
        }
    }, {
        try {
            click("Fixture")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            dialogs().setSelectionFromTop(9, -3)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            assertTrue(dialogs().firstVisiblePosition > 0)
            views().first { it.contentDescription == "Fixture · החלפת בוט" }.performClick()
            assertEquals("Fixture · הבוט הפעיל", dialog().listView.getItemAtPosition(0))
            choose("שני")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            assertTrue(label("שני").isShown)
            assertEquals(0, dialogs().firstVisiblePosition)
        } finally {
            app.store.removeBot(8)
        }
    })

    private fun mentionForum(bot: JSONObject) {
        fun save(id: Int, topic: Int, sender: JSONObject, text: String, outgoing: Boolean = false) {
            app.updates.saveMessage(bot, JSONObject("""{"chat":{"id":-100,"type":"supergroup","title":"פורום","is_forum":true},
                "is_topic_message":true}""").put("message_thread_id", topic).put("message_id", id)
                .put("from", sender).put("text", text), outgoing = outgoing)
        }
        save(10, 10, JSONObject("""{"id":40,"first_name":"נושא נפרד"}"""), "ראשון")
        save(20, 20, JSONObject("""{"id":45,"first_name":"יובל","username":"YuvalExample"}"""), "שני")
        save(21, 20, JSONObject("""{"id":46,"first_name":"דָנָה"}"""), "שלישי")
        save(22, 20, JSONObject("""{"id":7,"first_name":"Fixture","is_bot":true}"""), "לעריכה", true)
    }

    private fun selfMember(status: String) = JSONObject().put("status", status)
        .put("user", JSONObject().put("id", 7).put("is_bot", true))

    private fun openManagementMenu(name: String = "פורום") {
        click("Fixture")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        control("אפשרויות עבור $name").performClick()
        await { dialog()?.isShowing == true }
    }

    private fun permissionLine(prefix: String) = dialog().window!!.decorView.tree()
        .any { it.contentDescription?.startsWith(prefix) == true }

    @Test @Config(qualifiers = "en-rUS-w320dp-h480dp-night")
    fun manualPermissionsSheetRefreshesWithoutRetainingStaleRightsOnFailure() = runScreen(::mentionForum, {
        app.panelMember = selfMember("administrator").put("can_restrict_members", true)
        openManagementMenu()
        choose("הרשאות הבוט")
        val sheet = dialog()
        assertEquals(View.LAYOUT_DIRECTION_RTL, sheet.window!!.decorView.layoutDirection)
        val refresh = sheet.getButton(AlertDialog.BUTTON_POSITIVE)
        assertEquals("רענון", refresh.text.toString())
        assertEquals("סגור", sheet.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        assertTrue(refresh.minimumHeight >= 48 * refresh.resources.displayMetrics.density)
        assertTrue(sheet.window!!.decorView.tree().any { it is ScrollView })
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE,
            mediaLabel("מצב הבוט · מנהל")!!.accessibilityLiveRegion)
        assertTrue(mediaLabel("בוט:")!!.text.contains("פורום"))
        assertNotNull(mediaLabel("הרשאות הניהול חלות על כל הקבוצה"))
        assertTrue(permissionLine("חסימת משתמש · זמין"))
        assertTrue(permissionLine("קידום, עריכת הרשאות והסרה מניהול · חסום"))
        assertTrue(permissionLine("הצמדה והסרת הצמדות · חסום"))
        assertEquals(1, app.accesses.get())
        app.panelMember = selfMember("member")
        refresh.performClick()
        await { mediaLabel("מצב הבוט · חבר") != null }
        assertTrue(permissionLine("חסימת משתמש · חסום · נדרש תפקיד מנהל"))
        app.offline = true
        refresh.performClick()
        await { mediaLabel("מצב הבוט · לא ידוע") != null }
        assertNotNull(mediaLabel("לא ניתן לאמת את ההרשאות"))
        assertFalse(permissionLine("חסימת משתמש"))
        app.offline = false
        app.panelMember = selfMember("creator")
        refresh.performClick()
        await { mediaLabel("מצב הבוט · בעלים") != null }
        assertTrue(permissionLine("השתקה ואיפוס הגבלות · זמין"))
        assertTrue(permissionLine("עזיבת הצ׳אט · חסום"))
        assertEquals(4, app.accesses.get())
        assertEquals(0, app.adminLoads.get())
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun channelPanelDistinguishesPostingEditingAndRestrictions() = runScreen({ bot ->
        val channel = JSONObject("""{"id":-200,"type":"channel","title":"חדשות"}""")
        app.panelChat = channel
        app.updates.rememberChat(bot, channel)
    }, {
        app.panelMember = selfMember("administrator").put("can_post_messages", true)
        openManagementMenu("חדשות")
        choose("הרשאות הבוט")
        assertTrue(permissionLine("פרסום בערוץ · זמין"))
        assertTrue(permissionLine("הצמדה והסרת הצמדות · חסום · נדרשת הרשאה לעריכת הודעות בערוץ"))
        app.panelMember = selfMember("administrator").put("can_edit_messages", true).put("can_restrict_members", true)
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { permissionLine("הצמדה והסרת הצמדות · זמין") }
        assertTrue(permissionLine("פרסום בערוץ · חסום"))
        assertTrue(permissionLine("שחרור חסימה · זמין"))
        assertTrue(permissionLine("השתקה ואיפוס הגבלות · חסום · זמין רק בקבוצת־על"))
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun ambiguousOrMismatchedSelfNeverUnlocksControls() = runScreen(::mentionForum, {
        app.panelMember = selfMember("administrator").put("can_restrict_members", "true")
        openManagementMenu()
        val menu = dialog().listView
        assertFalse((0 until menu.count).any { menu.getItemAtPosition(it).toString().startsWith("חסום משתמש") })
        choose("הרשאות הבוט")
        assertNotNull(mediaLabel("מצב הבוט · לא ידוע"))
        val refresh = dialog().getButton(AlertDialog.BUTTON_POSITIVE)
        for (bad in listOf(selfMember("future"), selfMember("creator").put("user",
                JSONObject().put("id", 8).put("is_bot", true)))) {
            app.panelMember = bad
            refresh.performClick()
            await { refresh.isEnabled }
            assertNotNull(mediaLabel("מצב הבוט · לא ידוע"))
            assertFalse(permissionLine("קידום, עריכת הרשאות והסרה מניהול"))
        }
        app.panelMember = selfMember("creator")
        app.panelChat = JSONObject("""{"id":-101,"type":"supergroup","title":"אחר"}""")
        refresh.performClick()
        await { refresh.isEnabled }
        assertNotNull(mediaLabel("מצב הבוט · לא ידוע"))
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun changingTopicInvalidatesAnOpenPermissionsLookup() = runScreen(::mentionForum, {
        openMentionForum()
        control("פעולות צ'אט").performClick()
        await { dialog()?.isShowing == true }
        choose("הרשאות הבוט")
        val sheet = dialog()
        app.holdAccess = true
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).apply { performClick(); performClick() }
        await { app.accessStarted.count == 0L }
        click("בחירת נושא")
        choose("נושא ‎#10")
        app.releaseAccess.countDown()
        await { !sheet.isShowing }
        assertTrue(label("ראשון").isShown)
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun revocationAfterOpeningManagementMenuBlocksUnpinBeforeWrite() = runScreen(::mentionForum, {
        app.panelMember = selfMember("administrator").put("can_pin_messages", true)
        openManagementMenu()
        choose("הסר את כל ההצמדות")
        app.panelMember = selfMember("administrator").put("can_pin_messages", false)
        choose("כן, הסר")
        await { ShadowToast.getTextOfLatestToast()?.contains("אין הרשאה") == true }
        assertTrue(app.moderationWrites.isEmpty())
        assertEquals(2, app.accesses.get())
    })

    @Test fun unbanWarningAndOnlyIfBannedArePreserved() = runScreen(::mentionForum, {
        val review = reviewMember(true)
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { app.moderationWrites.isNotEmpty() }
        val (method, params) = app.moderationWrites.single()
        assertEquals("unbanChatMember", method)
        assertTrue(params.getBoolean("only_if_banned"))
        assertFalse(params.has("message_thread_id"))
    })

    private fun openAdmin(target: JSONObject = adminFixture(false), demote: Boolean = false) {
        app.panelMember = adminFixture(true)
        app.adminTarget = target
        openManagementMenu()
        choose("נהל הרשאות מנהל")
        dialog().window!!.decorView.tree().filterIsInstance<EditText>().single().setText("42")
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { dialog()?.isShowing == true && dialog().listView != null }
        choose(if (demote) "הורד מניהול" else "עריכת הרשאות מנהל")
    }

    private fun adminBox(label: String) = dialog().window!!.decorView.tree()
        .filterIsInstance<android.widget.CheckBox>().single { it.text.toString() == label }

    private fun prepareAdminConfirmation(): AlertDialog {
        openAdmin()
        await { mediaLabel("בחירת הרשאות") != null }
        assertEquals(View.LAYOUT_DIRECTION_RTL, dialog().window!!.decorView.layoutDirection)
        assertTrue(adminBox("ניהול אנונימי").isChecked)
        assertFalse(adminBox("ניהול אנונימי").isEnabled)
        assertTrue(adminBox("ניהול הודעות קבלת פנים").isChecked)
        assertFalse(adminBox("מחיקת הודעות").isEnabled)
        assertTrue(adminBox("הצמדת הודעות").isEnabled)
        adminBox("הצמדת הודעות").performClick()
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { mediaLabel("אישור שינוי הרשאות") != null }
        val description = mediaLabel("בוט:")!!.text.toString()
        for (value in listOf("Fixture", "7", "פורום", "-100", "דנה", "42",
                "הרשאות קיימות", "הרשאות שיתווספו\nהצמדת הודעות")) assertTrue(description.contains(value))
        assertTrue(app.moderationWrites.isEmpty())
        return dialog()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h480dp-night")
    fun pinChangePreservesWelcomeAndAnonymityAndRequiresOneExplicitApproval() = runScreen(::mentionForum, {
        val confirm = prepareAdminConfirmation()
        val checks = app.memberChecks.get()
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).apply { performClick(); performClick() }
        await { app.moderationWrites.isNotEmpty() }
        val (method, payload) = app.moderationWrites.single()
        assertEquals(checks + 1, app.memberChecks.get())
        assertEquals("promoteChatMember", method)
        assertEquals(-100L, payload.getLong("chat_id"))
        assertEquals(42L, payload.getLong("user_id"))
        assertTrue(payload.getBoolean("can_pin_messages"))
        assertTrue(payload.getBoolean("can_send_welcome_messages"))
        assertTrue(payload.getBoolean("is_anonymous"))
        assertTrue(payload.getBoolean("can_manage_chat"))
        assertFalse(payload.getBoolean("can_promote_members"))
        assertFalse(payload.has("message_thread_id"))
    })

    @Test fun targetRightsChangedDuringReviewRefreshesWithoutWriting() = runScreen(::mentionForum, {
        val review = prepareAdminConfirmation()
        app.adminTarget = adminFixture(false).put("can_send_welcome_messages", false)
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { mediaLabel("הפרטים השתנו") != null }
        assertFalse(adminBox("ניהול הודעות קבלת פנים").isChecked)
        assertFalse(adminBox("הצמדת הודעות").isChecked)
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun lostGrantRefreshesAndDisablesTheAffectedChoice() = runScreen(::mentionForum, {
        val review = prepareAdminConfirmation()
        app.panelMember = adminFixture(true).put("can_pin_messages", false)
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { mediaLabel("הפרטים השתנו") != null }
        assertFalse(adminBox("הצמדת הודעות").isEnabled)
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun revokedPromotionRightStopsConfirmedEdit() = runScreen(::mentionForum, {
        val review = prepareAdminConfirmation()
        app.panelMember = adminFixture(true).put("can_promote_members", false)
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("אין עוד הרשאה") == true }
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun changedAdminIdentityStopsConfirmedEdit() = runScreen(::mentionForum, {
        val review = prepareAdminConfirmation()
        app.adminTarget = adminFixture(false).apply { getJSONObject("user").put("id", 43) }
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("לא ניתן לאמת") == true }
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun protectedAdminStopsConfirmedEdit() = runScreen(::mentionForum, {
        val review = prepareAdminConfirmation()
        app.adminTarget = adminFixture(false).put("can_be_edited", false)
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("אין הרשאה לערוך") == true }
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun missingExistingGrantBlocksEditingInsteadOfClearingRights() = runScreen(::mentionForum, {
        openAdmin(adminFixture(false).put("can_delete_messages", true))
        await { mediaLabel("לא ניתן לערוך הרשאות") != null }
        assertTrue(mediaLabel("בוט:")!!.text.contains("העריכה חסומה"))
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun noChangesAndCancellingReviewNeverWrite() = runScreen(::mentionForum, {
        openAdmin()
        await { mediaLabel("בחירת הרשאות") != null }
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("לא נבחר שינוי") == true }
        assertTrue(dialog().isShowing)
        adminBox("ניהול הודעות קבלת פנים").performClick()
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { mediaLabel("אישור שינוי הרשאות") != null }
        assertTrue(mediaLabel("בוט:")!!.text.contains("הרשאות שיוסרו\nניהול הודעות קבלת פנים"))
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun demotionIsSeparateNamedAndRechecked() = runScreen(::mentionForum, {
        openAdmin(demote = true)
        await { mediaLabel("הסרה מניהול") != null }
        assertTrue(mediaLabel("בוט:")!!.text.contains("כל הרשאות הניהול יוסרו"))
        assertTrue(app.moderationWrites.isEmpty())
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { app.moderationWrites.isNotEmpty() }
        val payload = app.moderationWrites.single().second
        assertTrue(adminFields(ChatKind.SUPERGROUP).keys.all { !payload.getBoolean(it) })
    })

    private fun openNewPromotion(): AlertDialog {
        app.panelMember = adminFixture(true)
        app.adminTarget = JSONObject("""{"status":"member","user":{"id":42,"is_bot":false,"first_name":"דנה"}}""")
        openManagementMenu()
        choose("נהל הרשאות מנהל")
        dialog().window!!.decorView.tree().filterIsInstance<EditText>().single().setText("42")
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { dialog()?.isShowing == true && dialog().listView != null }
        choose("קדם עם הרשאות נבחרות")
        choose("הצמדת הודעות")
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { mediaLabel("אישור קידום מנהל") != null }
        val body = mediaLabel("בוט:")!!.text.toString()
        for (value in listOf("Fixture", "פורום", "דנה", "42", "הצמדת הודעות")) assertTrue(body.contains(value))
        assertTrue(app.moderationWrites.isEmpty())
        return dialog()
    }

    @Test fun newPromotionRequiresNamedConfirmationAndWritesOnlyOnce() = runScreen(::mentionForum, {
        val review = openNewPromotion()
        review.getButton(AlertDialog.BUTTON_POSITIVE).apply { performClick(); performClick() }
        await { app.moderationWrites.isNotEmpty() }
        val (method, payload) = app.moderationWrites.single()
        assertEquals("promoteChatMember", method)
        assertEquals(42L, payload.getLong("user_id"))
        assertTrue(payload.getBoolean("can_manage_chat"))
        assertFalse(payload.getBoolean("is_anonymous"))
        assertTrue(payload.getBoolean("can_pin_messages"))
        assertFalse(payload.getBoolean("can_delete_messages"))
    })

    @Test fun titleChangeRequiresTheSameEditableAdministratorAtSubmission() = runScreen(::mentionForum, {
        app.panelMember = adminFixture(true)
        app.adminTarget = adminFixture(false).put("custom_title", "הכותרת שלי")
        openManagementMenu()
        choose("נהל הרשאות מנהל")
        dialog().window!!.decorView.tree().filterIsInstance<EditText>().single().setText("42")
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { dialog()?.isShowing == true && dialog().listView != null }
        choose("כותרת מנהל מותאמת")
        val editor = dialog().window!!.decorView.tree().filterIsInstance<EditText>().single()
        assertEquals("הכותרת שלי", editor.text.toString())
        editor.setText("כותרת חדשה")
        app.adminTarget!!.put("can_be_edited", false)
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("פרטי המנהל השתנו") == true }
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun changedPromotionIdentityPreventsWrite() = runScreen(::mentionForum, {
        val review = openNewPromotion()
        app.adminTarget!!.getJSONObject("user").put("first_name", "אחר")
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("מעמד המשתמש השתנה") == true }
        assertTrue(app.moderationWrites.isEmpty())
    })

    private fun reviewMember(release: Boolean = false): AlertDialog {
        app.moderation = true
        if (release) app.memberStatus = "kicked"
        click("Fixture")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
        control("אפשרויות עבור פורום").performClick()
        await { dialog()?.isShowing == true }
        choose("חסום משתמש")
        dialog().window!!.decorView.tree().filterIsInstance<EditText>().single().setText("42")
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        choose(if (release) "שחרר חסימה" else "חסום")
        await { mediaLabel(if (release) "שחרור חסימה" else "חסימת משתמש") != null }
        val review = dialog()
        val summary = mediaLabel("בוט:")!!
        assertTrue(summary.text.contains(if (release) "לא יחזור באופן אוטומטי" else "תמחק גם את הודעות המשתמש"))
        assertEquals(View.LAYOUT_DIRECTION_RTL, review.window!!.decorView.layoutDirection)
        for (value in listOf("Fixture", "7", "פורום", "-100", "דנה", "42")) assertTrue(summary.text.contains(value))
        assertTrue(app.moderationWrites.isEmpty())
        assertEquals(1, app.memberChecks.get())
        return review
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h520dp")
    fun banRequiresNamedConfirmationAndFreshMemberThenRunsOnce() = runScreen(::mentionForum, {
        val review = reviewMember()
        review.getButton(AlertDialog.BUTTON_POSITIVE).apply { performClick(); performClick() }
        await { app.moderationWrites.isNotEmpty() }
        val (method, params) = app.moderationWrites.single()
        assertEquals(2, app.memberChecks.get())
        assertEquals("banChatMember", method)
        assertEquals(-100L, params.getLong("chat_id"))
        assertEquals(42L, params.getLong("user_id"))
    })

    @Test fun revokedRestrictionRightStopsConfirmedBan() = runScreen(::mentionForum, {
        val review = reviewMember()
        app.restrictRight = false
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("אין לבוט הרשאה") == true }
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun changedTargetStopsConfirmedUnban() = runScreen(::mentionForum, {
        val review = reviewMember(true)
        app.memberId = 43
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("לא ניתן לאמת") == true }
        assertEquals(2, app.memberChecks.get())
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun changedBotCredentialInvalidatesConfirmation() = runScreen(::mentionForum, {
        val review = reviewMember()
        app.store.saveBot(JSONObject("""{"id":7,"first_name":"Replaced"}"""), "7:replacement")
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("ההקשר השתנה") == true }
        assertTrue(app.moderationWrites.isEmpty())
        assertEquals(1, app.memberChecks.get())
    })

    @Test fun cancellingBanReviewNeverWrites() = runScreen(::mentionForum, {
        val review = reviewMember()
        review.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        await { !review.isShowing }
        assertEquals(1, app.memberChecks.get())
        assertTrue(app.moderationWrites.isEmpty())
    })

    private fun reviewRestrictionDialog(until: Long, release: Boolean = false): AlertDialog {
        app.panelMember = selfMember("administrator").put("can_restrict_members", true).apply {
            getJSONObject("user").put("first_name", "Fixture")
        }
        app.panelChat = JSONObject("""{"id":-100,"type":"supergroup","title":"פורום","is_forum":true,
            "permissions":{"can_send_messages":true,"can_send_media_messages":true,"can_send_photos":true,
            "can_pin_messages":true}}""")
        app.adminTarget = JSONObject("""{"status":"restricted","is_member":true,"can_send_media_messages":false,
            "user":{"id":42,"is_bot":false,"first_name":"דנה"}}""").put("until_date", until).apply {
            (SendKind.entries.map { it.permission } + listOf("can_add_web_page_previews", "can_edit_tag",
                "can_change_info", "can_invite_users", "can_pin_messages", "can_manage_topics"))
                .forEach { put(it, it in setOf("can_send_messages", "can_pin_messages", "can_manage_topics")) }
        }
        openManagementMenu()
        choose("השתק משתמש")
        dialog().window!!.decorView.tree().filterIsInstance<EditText>().single().setText("42")
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        choose(if (release) "אפס הגבלות" else "השתק")
        await { mediaLabel(if (release) "איפוס הגבלות אישיות" else "השתקת משתמש") != null }
        val summary = mediaLabel("בוט:")!!.text.toString()
        for (value in listOf("Fixture", "פורום", "דנה", "42", "חבר עם הגבלות אישיות")) assertTrue(summary.contains(value))
        assertTrue(app.moderationWrites.isEmpty())
        return dialog()
    }

    @Test fun mutePreservesExistingExpirationAndOtherPermissions() = runScreen(::mentionForum, {
        val until = System.currentTimeMillis() / 1000 + 3600
        val review = reviewRestrictionDialog(until)
        review.getButton(AlertDialog.BUTTON_POSITIVE).apply { performClick(); performClick() }
        await { app.moderationWrites.isNotEmpty() }
        val (method, payload) = app.moderationWrites.single()
        assertEquals("restrictChatMember", method)
        assertEquals(until, payload.getLong("until_date"))
        assertEquals(42L, payload.getLong("user_id"))
        val permissions = payload.getJSONObject("permissions")
        assertFalse(permissions.getBoolean("can_send_messages"))
        assertFalse(permissions.has("can_send_media_messages"))
        assertFalse(permissions.getBoolean("can_edit_tag"))
        assertTrue(permissions.getBoolean("can_pin_messages"))
        assertTrue(permissions.getBoolean("can_manage_topics"))
        assertTrue(payload.getBoolean("use_independent_chat_permissions"))
    })

    @Test fun conflictingMediaAliasStopsMuteAtFinalCheck() = runScreen(::mentionForum, {
        val review = reviewRestrictionDialog(0)
        app.adminTarget!!.put("can_send_media_messages", true)
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("לא ניתן לאמת את הבוט") == true }
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun unknownChatPermissionStillBlocksReset() = runScreen(::mentionForum, {
        val review = reviewRestrictionDialog(0, release = true)
        app.panelChat!!.getJSONObject("permissions").put("can_unknown", true)
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("לא ניתן לאמת את הבוט") == true }
        assertTrue(app.moderationWrites.isEmpty())
    })

    @Test fun resetUsesOnlyIndividualRightsWithTheOfficialCompatibilityFieldPresent() = runScreen(::mentionForum, {
        val review = reviewRestrictionDialog(0, release = true)
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { app.moderationWrites.isNotEmpty() }
        val (method, payload) = app.moderationWrites.single()
        assertEquals("restrictChatMember", method)
        val permissions = payload.getJSONObject("permissions")
        assertFalse(permissions.has("can_send_media_messages"))
        assertTrue(permissions.keys().asSequence().all { permissions.getBoolean(it) })
        assertEquals(0L, payload.getLong("until_date"))
    })

    @Test fun changeToExistingRestrictionsInvalidatesConfirmedReset() = runScreen(::mentionForum, {
        val review = reviewRestrictionDialog(0, release = true)
        assertTrue(mediaLabel("בוט:")!!.text.contains("כל ההגבלות האישיות"))
        app.adminTarget!!.put("can_invite_users", true)
        review.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("פרטי ההגבלות השתנו") == true }
        assertTrue(app.moderationWrites.isEmpty())
    })

    private fun openMentionForum() {
        click("Fixture")
        click("פורום")
        await { views().filterIsInstance<EditText>().single().isEnabled }
    }

    private fun typeQuery(text: String) {
        views().filterIsInstance<EditText>().single().apply { setText(text); setSelection(length()) }
    }

    private fun hasOption(prefix: String) = views().any { it.contentDescription?.startsWith("תיוג $prefix") == true }

    @Test @Config(qualifiers = "en-rUS-w360dp-h620dp")
    fun hebrewMentionIsScopedAndSurvivesRecreationWithUtf16Position() = runScreen({ bot ->
        mentionForum(bot)
        app.updates.saveMessage(bot, JSONObject("""{"message_id":31,"chat":{"id":-101,"type":"supergroup","title":"אחר"},
            "from":{"id":97,"first_name":"צ׳אט נפרד"},"text":"אחר"}"""))
        val second = app.store.saveBot(JSONObject("""{"id":8,"first_name":"משני"}"""), "8:fixture")
        app.updates.saveMessage(second, JSONObject("""{"message_id":41,"message_thread_id":20,"is_topic_message":true,
            "chat":{"id":-100,"type":"supergroup","title":"פורום"},"from":{"id":98,"first_name":"בוט נפרד"},"text":"אחר"}"""))
    }, { controller ->
        try {
            openMentionForum()
            typeQuery("@")
            await { hasOption("יובל") }
            for (excluded in listOf("נושא נפרד", "צ׳אט נפרד", "בוט נפרד", "Fixture")) assertFalse(hasOption(excluded))
            assertEquals(0, app.adminLoads.get())
            typeQuery("@דנה")
            await { hasOption("דָנָה") && !hasOption("יובל") }
            views().single { it.contentDescription == "תיוג דָנָה · מזהה ‎46" }.performClick()
            val field = views().filterIsInstance<EditText>().single()
            field.text.insert(0, "🎈 ")
            assertEquals("🎈 דָנָה ", field.text.toString())
            assertEquals(0, app.sends.get())
            controller.recreate()
            activity = controller.get()
            await { views().filterIsInstance<EditText>().single().isEnabled }
            app.releaseSend.countDown()
            views().first { it.contentDescription == "שלח" }.performClick()
            await { app.sentBodies.isNotEmpty() }
            val body = app.sentBodies.single()
            assertEquals(20, body.getInt("message_thread_id"))
            assertFalse(body.has("parse_mode"))
            val link = body.getJSONArray("entities").getJSONObject(0)
            assertEquals(3, link.getInt("offset"))
            assertEquals("דָנָה".length, link.getInt("length"))
            assertEquals("tg://user?id=46", link.getString("url"))
        } finally { app.store.removeBot(8) }
    })

    @Test fun administratorsRequireExplicitTapAndSelectionInEditDoesNotOverwriteDraft() =
        runScreen(::mentionForum, {
            openMentionForum()
            typeQuery("טיוטה")
            (label("לעריכה").parent as ReplyCell).performLongClick()
            await { dialog()?.isShowing == true }
            choose("עריכה")
            typeQuery("@")
            await { hasOption("יובל") }
            assertEquals(0, app.adminLoads.get())
            click("מנהלים")
            await { hasOption("מנהל") }
            assertFalse(hasOption("מוסתר"))
            typeQuery("@team")
            await { hasOption("מנהל") && !hasOption("יובל") }
            click("מנהל  ·")
            assertEquals("@TeamAdmin ", views().filterIsInstance<EditText>().single().text.toString())
            assertEquals(1, app.adminLoads.get())
            assertTrue(app.sentBodies.isEmpty())
            views().first { it.contentDescription == "בטל תשובה או עריכה" }.performClick()
            assertEquals("טיוטה", views().filterIsInstance<EditText>().single().text.toString())
        })

    @Test fun editingInsideALabelRevokesMentionBeforeSavingEdit() = runScreen(::mentionForum, {
        openMentionForum()
        (label("לעריכה").parent as ReplyCell).performLongClick()
        await { dialog()?.isShowing == true }
        choose("עריכה")
        typeQuery("@דנה")
        await { hasOption("דָנָה") }
        views().single { it.contentDescription == "תיוג דָנָה · מזהה ‎46" }.performClick()
        views().filterIsInstance<EditText>().single().text.delete(0, 1)
        app.releaseSend.countDown()
        views().first { it.contentDescription == "שמור עריכה" }.performClick()
        await { app.sentBodies.isNotEmpty() }
        assertEquals(22, app.sentBodies.single().getInt("message_id"))
        assertFalse(app.sentBodies.single().has("entities"))
    })

    @Test @Config(qualifiers = "en-rUS-w360dp-h620dp")
    fun replyEditAndSearchRestoreSeparateSelectionsAndFocus() = runScreen(::conversation, { controller ->
        openConversation()
        val draft = "🎈טיוטה בעברית"
        findField().apply { requestFocus(); setText(draft); setSelection(2, 7) }
        fun checkDraft() {
            assertTrue(findField().hasFocus())
            assertFalse(findField().isSaveEnabled)
            assertEquals(draft, findField().text.toString())
            assertEquals(2, findField().selectionStart)
            assertEquals(7, findField().selectionEnd)
        }
        drag(label("הודעה 2 לדוגמה").parent as ReplyCell, 70, 0)
        await { views().any { it.contentDescription == "בטל תשובה או עריכה" } }
        checkDraft()
        (label("הודעה 9 לדוגמה").parent as ReplyCell).performLongClick()
        await { dialog()?.isShowing == true }
        choose("עריכה")
        findField().apply { setText("תיקון נפרד"); setSelection(3) }
        control("חיפוש בשיחה").performClick()
        findText("לדוגמה")
        waitForCount("1 מתוך 25")
        controller.recreate()
        activity = controller.get()
        waitForCount("1 מתוך 25")
        control("סגירת החיפוש").performClick()
        await { views().filterIsInstance<EditText>().any { it.isShown && it.isEnabled } }
        assertTrue(findField().hasFocus())
        assertEquals("תיקון נפרד", findField().text.toString())
        assertEquals(3, findField().selectionStart)
        control("בטל תשובה או עריכה").performClick()
        assertTrue(label("תגובה: הודעה 2").isShown)
        checkDraft()
        control("בטל תשובה או עריכה").performClick()
        checkDraft()
        assertEquals(0, app.sends.get())
    })

    @Test @Config(qualifiers = "en-rUS-w320dp-h480dp-night")
    fun longPressSendRequiresExplicitConfirmationAndMenuAllowsEditingAndCancellingOffline() =
        runScreen(::conversation, {
            openConversation()
            val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
            fun current() = app.schedules.lookup(7, scope)
            fun panel() = dialog().window!!.decorView.tree()
            fun positive() = dialog().getButton(AlertDialog.BUTTON_POSITIVE)
            fun openList() {
                control("פעולות צ'אט").performClick()
                await { dialog()?.isShowing == true && dialog().listView != null }
                choose("הודעה מתוזמנת")
                await { dialog()?.isShowing == true && panel().any { it is TextView && it.text == "ביטול תזמון" } }
            }
            typeQuery("מחר בבוקר")
            assertTrue(control("שלח").performLongClick())
            await { dialog()?.isShowing == true }
            assertEquals(View.LAYOUT_DIRECTION_RTL, dialog().window!!.decorView.layoutDirection)
            val fields = panel().filterIsInstance<EditText>().toList()
            assertEquals("מחר בבוקר", fields.first().text.toString())
            assertFalse(fields.first().isSaveEnabled)
            fields[1].setText(ScheduleTime().display(System.currentTimeMillis() + 172800000L).take(10).replace("/", ""))
            fields[2].setText("1030")
            positive().performClick()
            assertNull(current())
            assertTrue(panel().any { it is TextView && it.text.contains("Fixture") && it.text.contains("שיחה") })
            positive().apply { performClick(); performClick() }
            await { current()?.state == ScheduleState.WAITING && views().filterIsInstance<EditText>().single().text.isEmpty() }
            assertEquals("מחר בבוקר", current()!!.text)
            typeQuery("טיוטה אחרת")
            openList()
            panel().first { it is TextView && it.text == "עריכת תזמון" }.performClick()
            panel().filterIsInstance<EditText>().first().setText("מחר בבוקר אחרי עריכה")
            positive().performClick()
            positive().performClick()
            await { current()?.text == "מחר בבוקר אחרי עריכה" }
            app.offline = true
            openList()
            panel().first { it is TextView && it.text == "ביטול תזמון" }.performClick()
            await { current()?.state == ScheduleState.CANCELLED }
            assertEquals("טיוטה אחרת", views().filterIsInstance<EditText>().single().text.toString())
            assertEquals(0, app.textWrites.get())
        })

    @Test @Config(qualifiers = "en-rUS-w320dp-h480dp-night")
    fun scheduleRemainsReachableAndCancellableAfterAllTopicMessagesExpire() = runScreen({ bot ->
        mentionForum(bot)
        val scope = SendScope(bot.getString("credential_revision"), -100, 10)
        app.schedules.schedule(7, scope, "טקסט פרטי לתזמון", System.currentTimeMillis() + 3600000)
        app.store.saveMessages(7, -100, emptyList())
    }, {
        openMentionForum()
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), -100, 10)
        click("בחירת נושא")
        await { dialog()?.isShowing == true && dialog().listView != null }
        val list = dialog().listView
        assertEquals(View.LAYOUT_DIRECTION_RTL, dialog().window!!.decorView.layoutDirection)
        assertEquals(listOf("כללי", "נושא ‎#10 · תזמון במכשיר"),
            (0 until list.count).map { list.getItemAtPosition(it).toString() })
        choose("נושא ‎#10")
        await { views().any { it.isShown && it.contentDescription == "שלח" } }
        control("שלח").performLongClick()
        await { mediaLabel("ביטול תזמון") != null }
        assertNotNull(mediaLabel("טקסט פרטי לתזמון"))
        mediaLabel("ביטול תזמון")!!.performClick()
        await { app.schedules.lookup(7, scope)?.state == ScheduleState.CANCELLED }
        assertNull(app.schedules.lookup(7, scope.copy(topic = 0)))
        assertEquals(0, app.textWrites.get())
    })

    @Test fun cannotRestoreScheduledBodyToHiddenOfflineComposer() = runScreen({ bot ->
        conversation(bot)
        val scope = SendScope(bot.getString("credential_revision"), 22, 0)
        app.schedules.schedule(7, scope, "הודעה ממתינה", System.currentTimeMillis() + 3600000)
        app.getSystemService(android.app.job.JobScheduler::class.java)!!.cancelAll()
        app.offline = true
    }, {
        click("Fixture")
        click("שיחה")
        control("פעולות צ'אט").performClick()
        await { dialog()?.isShowing == true && dialog().listView != null }
        choose("הודעה מתוזמנת")
        await { mediaLabel("שחזר טקסט לטיוטה") != null }
        mediaLabel("שחזר טקסט לטיוטה")!!.performClick()
        await { ShadowToast.getTextOfLatestToast()?.contains("הכתיבה אינה זמינה") == true }
        assertTrue(views().filterIsInstance<EditText>().single().text.isEmpty())
        assertNotNull(mediaLabel("הודעה ממתינה"))
        assertEquals(0, app.textWrites.get())
    })

    @Test fun missedScheduledTextCanBeRestoredWithoutOverwritingOrSending() = runScreen(::conversation, {
        openConversation()
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
        val due = System.currentTimeMillis() + 60_000L
        val body = "הודעה ששעתה חלפה"
        val id = app.schedules.schedule(7, scope, body, due)
        ScheduleQueue(app, now = { due + MAX_DELAY_MS + 1 },
            cipher = { name -> GcmBotTokenCipher(name) { app.scheduleKey } }).use { expired ->
            assertEquals(ScheduleState.MISSED, expired.lookup(7, scope)!!.state)
        }
        assertEquals(body, app.schedules.lookup(7, scope)!!.text)
        fun panel() = dialog().window!!.decorView.tree()
        control("פעולות צ'אט").performClick()
        await { dialog()?.isShowing == true && dialog().listView != null }
        choose("הודעה מתוזמנת")
        await { dialog()?.isShowing == true && panel().any { it is TextView && it.text == "שחזר טקסט לטיוטה" } }
        assertTrue(panel().any { it is TextView && it.text == body })
        findField().setText("טיוטה קיימת")
        panel().first { it is TextView && it.text == "שחזר טקסט לטיוטה" }.performClick()
        assertEquals("טיוטה קיימת", findField().text.toString())
        findField().setText("")
        panel().first { it is TextView && it.text == "שחזר טקסט לטיוטה" }.performClick()
        await { findField().text.toString() == body }
        assertEquals(ScheduleState.MISSED, app.schedules.lookup(7, scope)!!.state)
        assertEquals(0, app.textWrites.get())
        assertTrue(app.schedules.dismiss(7, scope, id))
    })

    @Test fun freshScreenRequiresConfirmationForPreCrashTextAndExtraBeforeAnyWrite() = runScreen({ bot ->
        val scope = SendScope(bot.getString("credential_revision"), 22, 0)
        conversation(bot)
        // Simulate process death at the write boundary: no callback or in-memory state survives.
        RetryLedger(app, app::retryCipherForTest).use { old ->
            val formatted = messageParameters(22, false, 0).put("text", "ראשונה").put("parse_mode", "HTML")
            old.claim(scope, SubmittedMessage("ראשונה", null, formatted), false)
            old.claim(scope, SubmittedMessage("שנייה", null, JSONObject().put("text", "שנייה")), false)
            val dice = JSONObject().put("emoji", "🎲")
            old.claim(scope, SubmittedMessage(dice.toString(), null, dice, ExtraType.DICE), false)
        }
    }, {
        openConversation()
        fun warn(text: String) {
            typeQuery(text)
            control("שלח").performClick()
            await { dialog()?.isShowing == true }
            assertEquals("ניסיון חוזר", dialog().listView.getItemAtPosition(0))
            assertEquals(View.LAYOUT_DIRECTION_RTL, dialog().window!!.decorView.layoutDirection)
        }
        warn("ראשונה")
        assertEquals(0, app.textWrites.get())
        app.releaseSend.countDown()
        app.sendFailure = """{"ok":false,"error_code":403,"description":"denied"}"""
        choose("ניסיון חוזר")
        waitForCount("השליחה נדחתה. אין לבוט הרשאה לבצע את הפעולה")
        warn("ראשונה")
        dialog().cancel()
        warn("שנייה")
        dialog().cancel()
        assertEquals(1, app.textWrites.get())
        extraForm(ExtraType.DICE).invoke()
        await { dialog()?.isShowing == true }
        assertEquals("ניסיון חוזר", dialog().listView.getItemAtPosition(0))
        assertEquals(0, app.extraWrites.get())
        app.sendFailure = null
        choose("ניסיון חוזר")
        waitForCount("טלגרם אישרה את השליחה")
        assertEquals(1, app.extraWrites.get())
    })

    @Test fun durableClaimFailureStopsTextAndContactWithDraftIntact() = runScreen(::conversation, {
        openConversation()
        app.failRetryStorage = true
        typeQuery("לא לשלוח")
        control("שלח").performClick()
        val failure = "ההודעה לא נשלחה. לא ניתן לשמור את מצב השליחה במכשיר"
        waitForCount(failure)
        assertEquals(0, app.textWrites.get())
        control("הסתרת מצב השליחה").performClick()
        extraForm(ExtraType.CONTACT).invoke()
        waitForCount(failure)
        assertEquals(0, app.extraWrites.get())
        assertEquals("לא לשלוח", findField().text.toString())
    })

    @Test fun ambiguousWriteSurvivesRotationAndRequiresManualConfirmation() = runScreen(::conversation, { controller ->
        openConversation()
        app.sendFailure = "disconnect"
        typeQuery("בדיקה")
        control("שלח").apply { performClick(); performClick() }
        await { app.sends.get() == 1 }
        assertFalse(control("שלח").isEnabled)
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
        RetryLedger(app, app::retryCipherForTest).use { fresh ->
            val request = SubmittedMessage("בדיקה", null, JSONObject())
            assertTrue(fresh.snapshot(scope.credential).needsConfirmation(scope, request))
        }
        controller.recreate()
        activity = controller.get()
        waitForCount("ממתין לאישור השליחה…")
        await { views().filterIsInstance<EditText>().any { it.isShown && it.isEnabled } }
        assertFalse(control("שלח").isEnabled)
        app.releaseSend.countDown()
        waitForCount("אין אישור מטלגרם. ייתכן שההודעה נשלחה.")
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, label("אין אישור מטלגרם").accessibilityLiveRegion)
        assertEquals("בדיקה", findField().text.toString())
        assertTrue(control("שלח").isEnabled)
        control("הסתרת מצב השליחה").performClick()
        control("שלח").performClick()
        await { dialog()?.isShowing == true }
        assertEquals(1, app.sends.get())
        app.sendFailure = null
        choose("ניסיון חוזר")
        await { findField().text.isEmpty() }
        assertEquals(2, app.sends.get())
    })

    @Test fun twoUnknownWritesSurviveOtherOutcomesAndRequireSeparateConfirmations() = runScreen(::conversation, {
        openConversation()
        app.releaseSend.countDown()
        fun submit(text: String, outcome: String?, count: Int) {
            app.sendFailure = outcome
            typeQuery(text)
            control("שלח").performClick()
            await { app.sends.get() == count && control("שלח").isEnabled }
        }
        fun retry(text: String, count: Int) {
            typeQuery(text)
            control("שלח").performClick()
            await { dialog()?.isShowing == true }
            assertEquals("ניסיון חוזר", dialog().listView.getItemAtPosition(0))
            assertEquals(count, app.textWrites.get())
            assertEquals(text, findField().text.toString())
        }
        val denied = """{"ok":false,"error_code":403,"description":"private"}"""
        submit("ראשונה", "disconnect", 1)
        submit("שנייה", "disconnect", 2)
        submit("נפרדת", null, 3)
        submit("נדחתה", denied, 4)
        retry("ראשונה", 4)
        choose("ניסיון חוזר")
        await { app.sends.get() == 5 && control("שלח").isEnabled }
        // A rejected retry does not resolve the first write.
        retry("ראשונה", 5)
        app.sendFailure = null
        choose("ניסיון חוזר")
        await { findField().text.isEmpty() }
        retry("שנייה", 6)
        dialog().cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("שנייה", findField().text.toString())
        assertEquals(6, app.textWrites.get())
        assertEquals(listOf("ראשונה", "שנייה", "נפרדת", "נדחתה", "ראשונה", "ראשונה"),
            app.sentBodies.map { it.getString("text") })
    })

    @Test fun ambiguousEditsRequireConfirmationOnlyForTheirOwnTargetAndKeepDraft() = runScreen(::conversation, {
        openConversation()
        app.releaseSend.countDown()
        app.sendFailure = "disconnect"
        typeQuery("טיוטה נפרדת")
        fun edit(id: Int) {
            (label("הודעה $id לדוגמה").parent as ReplyCell).performLongClick()
            await { dialog()?.isShowing == true }
            choose("עריכה")
            typeQuery("תיקון זהה")
            control("שמור עריכה").performClick()
        }
        edit(9)
        waitForCount("אין אישור מטלגרם. ייתכן שהעריכה נשמרה.")
        control("בטל תשובה או עריכה").performClick()
        edit(12)
        await { app.sends.get() == 2 && control("שמור עריכה").isEnabled }
        control("בטל תשובה או עריכה").performClick()
        assertEquals("טיוטה נפרדת", findField().text.toString())
        edit(9)
        await { dialog()?.isShowing == true }
        assertEquals(2, app.textWrites.get())
        // A response for another message cannot confirm this edit.
        app.sendFailure = """{"ok":true,"result":{"message_id":12,"chat":{"id":22},"text":"תיקון זהה"}}"""
        choose("ניסיון חוזר")
        await { app.sends.get() == 3 && control("שמור עריכה").isEnabled }
        control("שמור עריכה").performClick()
        await { dialog()?.isShowing == true }
        assertEquals(3, app.textWrites.get())
        app.sendFailure = """{"ok":true,"result":{"message_id":9,"chat":{"id":22},"text":"תיקון זהה"}}"""
        choose("ניסיון חוזר")
        await { findField().text.toString() == "טיוטה נפרדת" }
        assertEquals(listOf(9, 12, 9, 9), app.sentBodies.map { it.getInt("message_id") })
        assertEquals(4, app.textWrites.get())
    })

    @Test fun offscreenFailureSurvivesTopicChatAndBotChangesWithoutBlockingOtherScopes() = runScreen({ bot ->
        mentionForum(bot)
        conversation(bot)
        mentionForum(app.store.saveBot(JSONObject("""{"id":8,"first_name":"שני בוטים"}"""), "8:fixture"))
    }, {
        try {
            openMentionForum()
            val text = "בדיקה חוזרת"
            fun send() {
                await { views().filterIsInstance<EditText>().any { it.isShown && it.isEnabled } }
                typeQuery(text)
                control("שלח").performClick()
            }
            app.sendFailure = "disconnect"
            send()
            await { app.sends.get() == 1 }
            click("בחירת נושא")
            choose("נושא ‎#10")
            choose("מעבר נושא")
            app.releaseSend.countDown()
            val first = app.store.bots().single { it.getLong("id") == 7L }
            val owner = Composer(first.getString("credential_revision"), -100, 20)
            await { app.pendingSend(owner) == null }
            // Use a definite rejection to leave the latest forum topic unchanged.
            app.sendFailure = """{"ok":false,"error_code":403,"description":"private"}"""
            send()
            waitForCount("השליחה נדחתה. אין לבוט הרשאה לבצע את הפעולה")
            assertEquals(10, app.sentBodies.last().getInt("message_thread_id"))
            activity.onBackPressed()
            click("שיחה")
            send()
            waitForCount("השליחה נדחתה. אין לבוט הרשאה לבצע את הפעולה")
            assertEquals(22, app.sentBodies.last().getInt("chat_id"))
            activity.onBackPressed()
            activity.onBackPressed()
            click("שני בוטים")
            click("פורום")
            send()
            waitForCount("השליחה נדחתה. אין לבוט הרשאה לבצע את הפעולה")
            assertEquals(20, app.sentBodies.last().getInt("message_thread_id"))
            activity.onBackPressed()
            activity.onBackPressed()
            openMentionForum()
            send()
            await { dialog()?.isShowing == true }
            assertEquals("ניסיון חוזר", dialog().listView.getItemAtPosition(0))
            assertEquals(4, app.textWrites.get())
            dialog().cancel()
        } finally {
            app.store.removeBot(8)
        }
    })

    @Test fun offlinePreflightAndRejectedWriteKeepTextWithoutLeakingServerDetails() = runScreen(::conversation, {
        openConversation()
        app.offline = true
        typeQuery("בדיקה")
        control("שלח").performClick()
        await { views().filterIsInstance<TextView>().any { it.isShown && it.text.startsWith("ההודעה לא נשלחה") } }
        assertEquals(0, app.sends.get())
        app.offline = false
        app.sendFailure = """{"ok":false,"error_code":403,"description":"private"}"""
        app.releaseSend.countDown()
        control("שלח").performClick()
        waitForCount("השליחה נדחתה. אין לבוט הרשאה לבצע את הפעולה")
        assertEquals("בדיקה", findField().text.toString())
        assertEquals(1, app.sends.get())
        assertFalse(views().filterIsInstance<TextView>().any { it.text.contains("private") })
    })

    @Test fun pendingWriteOnlyBlocksItsOwnTopicEvenAfterReturning() = runScreen(::mentionForum, {
        openMentionForum()
        typeQuery("לנושא הנוכחי")
        app.sendFailure = "disconnect"
        control("שלח").performClick()
        await { app.sends.get() == 1 }
        assertEquals(20, app.sentBodies.single().getInt("message_thread_id"))
        click("בחירת נושא")
        choose("נושא ‎#10")
        choose("מעבר נושא")
        assertTrue(findField().text.isEmpty())
        assertTrue(control("שלח").isEnabled)
        assertFalse(views().filterIsInstance<TextView>().any { it.isShown && it.text.startsWith("ממתין לאישור") })
        click("בחירת נושא")
        choose("נושא ‎#20")
        assertFalse(control("שלח").isEnabled)
        typeQuery("טיוטה אחרת")
        control("שלח").performClick()
        app.releaseSend.countDown()
        waitForCount("אין אישור מטלגרם. ייתכן שההודעה נשלחה.")
        assertEquals("טיוטה אחרת", findField().text.toString())
        assertEquals(1, app.sends.get())
    })

    @Test fun typingTheSameWordsAgainWhilePendingIsANewDraft() = runScreen(::conversation, {
        openConversation()
        typeQuery("אותו טקסט")
        control("שלח").performClick()
        await { app.sends.get() == 1 }
        findField().apply { text.clear(); text.append("אותו טקסט"); setSelection(3) }
        app.releaseSend.countDown()
        await { control("שלח").isEnabled }
        assertEquals("אותו טקסט", findField().text.toString())
        assertEquals(3, findField().selectionStart)
        assertEquals(1, app.sends.get())
    })

    private val attachLabel = "צרף או בחר אפשרות שליחה"

    private fun extraForm(type: ExtraType): () -> Unit {
        control(attachLabel).performClick()
        await { dialog()?.isShowing == true }
        choose(type.title)
        val form = dialog()
        assertTrue(form.isShowing)
        assertEquals(View.LAYOUT_DIRECTION_RTL, form.window!!.decorView.layoutDirection)
        val values = when (type) {
            ExtraType.POLL -> listOf("שאלה לדוגמה", "כן\nלא")
            ExtraType.STICKER -> listOf("fixture_sticker")
            ExtraType.CONTACT -> listOf("000000000", "דוגמה")
            ExtraType.LOCATION -> listOf("0.1", "-0.2")
            ExtraType.DICE -> {
                val list = form.listView
                assertEquals("🎲 קובייה", list.getItemAtPosition(0))
                return { list.performItemClick(list.adapter.getView(0, null, list), 0, list.getItemIdAtPosition(0)) }
            }
        }
        val fields = form.window!!.decorView.tree().filterIsInstance<EditText>().toList()
        assertEquals(values.size, fields.size)
        fields.zip(values).forEach { (field, value) -> field.setText(value) }
        return { form.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
    }

    private fun exerciseExtra(type: ExtraType) = runScreen(::conversation, {
        selectQuote()
        typeQuery("טיוטה")
        val protectedSend = extraForm(type)
        app.protectChat = true
        protectedSend()
        waitForCount("ההודעה לא נשלחה. הציטוט מוגן או שהמקור השתנה. יש לבטל את הציטוט")
        assertEquals(0, app.extraWrites.get())
        assertTrue(label("תגובה: לדוגמה").isShown)
        assertEquals("טיוטה", findField().text.toString())

        app.protectChat = false
        app.sendFailure = "disconnect"
        val submit = extraForm(type)
        repeat(2) { submit() }
        waitForCount("ממתין לאישור השליחה…")
        await { app.extraBodies.size == 1 }
        assertFalse(control(attachLabel).isEnabled)
        assertFalse(control("שלח").isEnabled)
        control("שלח").performClick()
        assertEquals(0, app.textWrites.get())
        assertEquals(1, app.extraWrites.get())
        val (method, params) = app.extraBodies.single()
        assertEquals(type.method, method)
        assertEquals(22, params.getInt("chat_id"))
        assertEquals("לדוגמה", params.getJSONObject("reply_parameters").getString("quote"))
        assertEquals(2, params.getJSONObject("reply_parameters").getInt("message_id"))
        assertFalse(params.has("text"))
        app.releaseSend.countDown()
        waitForCount("אין אישור מטלגרם. ייתכן שההודעה נשלחה.")

        fun retry(before: Int, outcome: String?) {
            app.sendFailure = outcome
            extraForm(type).invoke()
            await { dialog()?.isShowing == true }
            assertEquals("ניסיון חוזר", dialog().listView.getItemAtPosition(0))
            assertEquals(before, app.extraWrites.get())
            choose("ניסיון חוזר")
        }
        retry(1, """{"ok":false,"error_code":403,"description":"private"}""")
        waitForCount("השליחה נדחתה. אין לבוט הרשאה לבצע את הפעולה")
        assertEquals("טיוטה", findField().text.toString())
        assertTrue(label("תגובה: לדוגמה").isShown)
        retry(2, null)
        waitForCount("טלגרם אישרה את השליחה")
        assertEquals(3, app.extraWrites.get())
        assertEquals(3, app.extraBodies.size)
        assertEquals(1, app.store.messages(7, 22).count { it.optLong("id") == 65L })
        assertEquals("טיוטה", findField().text.toString())
        assertFalse(views().any { it.contentDescription == "בטל תשובה או עריכה" })

        val stale = extraForm(type)
        activity.onBackPressed()
        stale()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, app.extraWrites.get())
        assertTrue(app.uploads.isEmpty())
    })

    @Test fun pollUsesCheckedDelivery() = exerciseExtra(ExtraType.POLL)
    @Test fun diceUsesCheckedDelivery() = exerciseExtra(ExtraType.DICE)
    @Test fun contactUsesCheckedDelivery() = exerciseExtra(ExtraType.CONTACT)
    @Test fun locationUsesCheckedDelivery() = exerciseExtra(ExtraType.LOCATION)
    @Test fun stickerUsesCheckedDelivery() = exerciseExtra(ExtraType.STICKER)

    @Test fun replacedBotStopsAnExtraRetryAtConfirmation() = runScreen(::conversation, {
        openConversation()
        app.sendFailure = "disconnect"
        app.releaseSend.countDown()
        extraForm(ExtraType.STICKER).invoke()
        waitForCount("אין אישור מטלגרם. ייתכן שההודעה נשלחה.")
        extraForm(ExtraType.STICKER).invoke()
        await { dialog()?.isShowing == true }
        app.store.saveBot(JSONObject("""{"id":7,"first_name":"Replaced"}"""), "7:replacement")
        choose("ניסיון חוזר")
        assertEquals("ההודעה לא נשלחה. היעד או מצב השליחה השתנו", ShadowToast.getTextOfLatestToast()?.toString())
        assertEquals(1, app.extraWrites.get())
    })

    @Test fun mismatchedExtraResponseIsUncertainAndNeverSaved() = runScreen(::mentionForum, {
        openMentionForum()
        app.sendFailure = """{"ok":true,"result":{"message_id":65,"chat":{"id":-100,"type":"supergroup"},
            "is_topic_message":true,"message_thread_id":10}}"""
        app.releaseSend.countDown()
        extraForm(ExtraType.POLL).invoke()
        waitForCount("אין אישור מטלגרם. ייתכן שההודעה נשלחה.")
        assertEquals(1, app.extraWrites.get())
        assertFalse(app.store.messages(7, -100).any { it.optLong("id") == 65L })
    })

    @Test fun removedSourceBlocksExtraBeforeWriting() = runScreen(::conversation, {
        selectQuote()
        val submit = extraForm(ExtraType.LOCATION)
        app.store.deleteMessage(app.store.bots().single(), 22, 2)
        submit()
        waitForCount("ההודעה לא נשלחה. הציטוט מוגן או שהמקור השתנה. יש לבטל את הציטוט")
        assertEquals(0, app.extraWrites.get())
    })

    @Test fun revokedMembershipAndTopicChangeDuringExtraPreflightPreventWriting() = runScreen(::mentionForum, {
        openMentionForum()
        val denied = extraForm(ExtraType.POLL)
        app.denyMembership = true
        denied()
        waitForCount("ההודעה לא נשלחה. לבוט אין הרשאת שליחה מתאימה בצ׳אט")
        assertEquals(0, app.extraWrites.get())
        app.denyMembership = false
        val send = extraForm(ExtraType.CONTACT)
        app.holdAccess = true
        send()
        await { app.accessStarted.count == 0L }
        click("בחירת נושא")
        choose("נושא ‎#10")
        app.releaseAccess.countDown()
        val owner = Composer(app.store.bots().single().getString("credential_revision"), -100, 20)
        await { app.pendingSend(owner) == null }
        assertEquals(0, app.extraWrites.get())
        assertTrue(control(attachLabel).isEnabled)
    })

    @Test fun uncertainExtraCompletesOffscreenAndRequiresConfirmationBackInOriginalTopic() = runScreen(::mentionForum, {
        openMentionForum()
        app.sendFailure = "disconnect"
        extraForm(ExtraType.DICE).invoke()
        await { app.extraBodies.size == 1 }
        assertEquals(20, app.extraBodies.single().second.getInt("message_thread_id"))
        click("בחירת נושא")
        choose("נושא ‎#10")
        app.releaseSend.countDown()
        val owner = Composer(app.store.bots().single().getString("credential_revision"), -100, 20)
        await { app.pendingSend(owner) == null }
        assertFalse(views().filterIsInstance<TextView>().any { it.isShown && it.text.startsWith("אין אישור") })
        click("בחירת נושא")
        choose("נושא ‎#20")
        waitForCount("אין אישור מטלגרם. ייתכן שההודעה נשלחה.")
        extraForm(ExtraType.DICE).invoke()
        await { dialog()?.isShowing == true }
        assertEquals(1, app.extraWrites.get())
        app.sendFailure = null
        choose("ניסיון חוזר")
        waitForCount("טלגרם אישרה את השליחה")
        assertEquals(2, app.extraWrites.get())
        assertEquals(20L, app.store.messages(7, -100).last().getLong("thread"))
    })

    private fun choosePhoto(payload: String = "pixels"): java.io.ByteArrayInputStream {
        control(attachLabel).performClick()
        await { dialog()?.isShowing == true }
        choose("תמונה")
        val picker = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent.action)
        val uri = android.net.Uri.parse("content://il.botdeck.fixture/photo")
        val input = payload.byteInputStream()
        shadowOf(app.contentResolver).registerInputStream(uri, input)
        val callback = MainActivity::class.java.getDeclaredMethod("onActivityResult",
            Integer.TYPE, Integer.TYPE, Intent::class.java).apply { isAccessible = true }
        val before = app.uploads.size
        repeat(2) { callback.invoke(activity, picker.requestCode, android.app.Activity.RESULT_OK, Intent().setData(uri)) }
        await { dialog()?.isShowing == true && mediaLabel("שליחת תמונה") != null }
        assertEquals(before, app.uploads.size)
        return input
    }

    private fun confirmPhoto() {
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h480dp-night")
    fun photoConfirmationAndPendingUploadSurviveRotationWithoutResending() = runScreen(::conversation, { controller ->
        openConversation()
        typeQuery("טיוטה פרטית")
        drag(label("הודעה 2 לדוגמה").parent as ReplyCell, 70, 0)
        await { views().any { it.contentDescription == "בטל תשובה או עריכה" } }
        choosePhoto()
        val oldDialog = dialog()
        controller.recreate()
        activity = controller.get()
        await { dialog() !== oldDialog && dialog()?.isShowing == true }
        assertEquals(View.LAYOUT_DIRECTION_RTL, dialog().window!!.decorView.layoutDirection)
        assertEquals("שליחה", dialog().getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertTrue(app.uploads.isEmpty())
        app.holdUpload = true
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).apply { performClick(); performClick() }
        waitForCount("ממתין לאישור הקובץ מטלגרם…")
        waitForCount("נקראו מהקובץ 6 בתים")
        // The remote reply is still blocked, but a fresh process must already see the fence.
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
        RetryLedger(app, app::retryCipherForTest).use { reopened ->
            assertTrue(reopened.uploadWarning(scope, UploadType.PHOTO))
        }
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, label("ממתין לאישור הקובץ").accessibilityLiveRegion)
        controller.recreate()
        activity = controller.get()
        await { views().filterIsInstance<EditText>().any { it.isShown && it.isEnabled } }
        waitForCount("ממתין לאישור הקובץ מטלגרם…")
        assertFalse(control(attachLabel).isEnabled)
        assertFalse(control("שלח").isEnabled)
        control("שלח").performClick()
        assertEquals("טיוטה פרטית", findField().text.toString())
        typeQuery("טיוטה חדשה")
        app.releaseUpload.countDown()
        waitForCount("טלגרם אישרה את שליחת הקובץ")
        assertEquals("טיוטה חדשה", findField().text.toString())
        assertTrue(control(attachLabel).isEnabled)
        assertFalse(views().any { it.contentDescription == "בטל תשובה או עריכה" })
        assertEquals(0, app.sends.get())
        val body = app.uploads.single()
        assertTrue(body.contains("reply_parameters") && body.contains("\"message_id\":2"))
        assertFalse(body.contains("טיוטה"))
    })

    @Test fun confirmationAndPreflightCanBothBeCancelledBeforeWriting() = runScreen(::conversation, {
        openConversation()
        choosePhoto()
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(app.uploads.isEmpty())
        choosePhoto()
        app.holdAccess = true
        confirmPhoto()
        await { app.accessStarted.count == 0L }
        waitForCount("מכין את הקובץ לשליחה…")
        control("ביטול שליחת הקובץ").performClick()
        waitForCount("שליחת הקובץ בוטלה")
        app.releaseAccess.countDown()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
        assertTrue(control(attachLabel).isEnabled)
        assertTrue(app.uploads.isEmpty())
        assertEquals(0, app.uploadWrites.get())
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
        assertFalse(app.store.retryLedger.uploadWarning(scope, UploadType.PHOTO))
    })

    @Test fun offlineEmptyAndRejectedFilesNeverReportSuccessfulDelivery() = runScreen(::conversation, {
        openConversation()
        choosePhoto("")
        confirmPhoto()
        waitForCount("הקובץ לא נשלח. הקובץ ריק")
        choosePhoto()
        app.offline = true
        confirmPhoto()
        await { views().filterIsInstance<TextView>().any { it.text.startsWith("הקובץ לא נשלח. החיבור נקטע") } }
        assertTrue(app.uploads.isEmpty())
        app.offline = false
        choosePhoto()
        app.uploadFailure = """{"ok":false,"error_code":403,"description":"private"}"""
        confirmPhoto()
        waitForCount("הקובץ נדחה. אין לבוט הרשאה לבצע את הפעולה")
        assertEquals(1, app.uploads.size)
        assertFalse(views().filterIsInstance<TextView>().any { it.text.contains("private") })
    })

    @Test fun protectionEnabledAfterSelectionStopsFileAndTextQuotes() = runScreen(::conversation, {
        selectQuote()
        typeQuery("טיוטה")
        choosePhoto("")
        app.protectChat = true
        confirmPhoto()
        val reason = "הציטוט מוגן או שהמקור השתנה. יש לבטל את הציטוט"
        waitForCount("הקובץ לא נשלח. $reason")
        control("שלח").performClick()
        waitForCount("ההודעה לא נשלחה. $reason")
        assertTrue(app.uploads.isEmpty())
        assertTrue(app.sentBodies.isEmpty())
        assertEquals("טיוטה", findField().text.toString())
        assertTrue(label("תגובה: לדוגמה").isShown)
    })

    @Test fun removingQuotedSourceDuringConfirmationBlocksAttachment() = runScreen(::conversation, {
        selectQuote()
        choosePhoto()
        app.store.deleteMessage(app.store.bots().single(), 22, 2)
        confirmPhoto()
        waitForCount("הקובץ לא נשלח. הציטוט מוגן או שהמקור השתנה. יש לבטל את הציטוט")
        assertTrue(app.uploads.isEmpty())
    })

    @Test @Config(qualifiers = "en-rUS-w320dp-h480dp-night")
    fun interruptedUploadWarnsBeforeReadingAndSurvivesLaterRejectionAndSuccess() = runScreen({ bot ->
        conversation(bot)
        val scope = SendScope(bot.getString("credential_revision"), 22, 0)
        RetryLedger(app, app::retryCipherForTest).use { old ->
            old.claim(scope, SubmittedMessage.forUpload(UploadType.PHOTO), false)
        }
        // No callback, chosen URI, pending attempt or previous composer survives.
    }, {
        openConversation()
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
        val unread = choosePhoto("sensitive")
        assertEquals(View.LAYOUT_DIRECTION_RTL, dialog().window!!.decorView.layoutDirection)
        assertTrue(mediaLabel("ייתכן שהעלאה קודמת")!!.text.contains("לא נבדק אם זה אותו קובץ"))
        assertEquals("שליחה נוספת", dialog().getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(9, unread.available())
        assertEquals(0, app.uploadWrites.get())
        assertTrue(app.store.retryLedger.uploadWarning(scope, UploadType.PHOTO))

        app.uploadFailure = """{"ok":false,"error_code":403,"description":"denied"}"""
        choosePhoto("another")
        confirmPhoto()
        waitForCount("הקובץ נדחה. אין לבוט הרשאה לבצע את הפעולה")
        assertEquals(1, app.uploadWrites.get())
        assertTrue(app.store.retryLedger.uploadWarning(scope, UploadType.PHOTO))
        app.uploadFailure = null
        choosePhoto("different-successful-file")
        assertEquals("שליחה נוספת", dialog().getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        confirmPhoto()
        waitForCount("טלגרם אישרה את שליחת הקובץ")
        assertEquals(2, app.uploadWrites.get())
        assertTrue(app.store.retryLedger.uploadWarning(scope, UploadType.PHOTO))
        val unreadAfterSuccess = choosePhoto("another-selection")
        assertTrue(mediaLabel("ייתכן שהעלאה קודמת")!!.text.contains("לא נבדק אם זה אותו קובץ"))
        dialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        await { mediaLabel("הסרת אזהרה מקומית") != null }
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !app.store.retryLedger.uploadWarning(scope, UploadType.PHOTO) }
        assertEquals("another-selection".length, unreadAfterSuccess.available())
        assertEquals(2, app.uploadWrites.get())
    })

    @Test fun draftReviewOnlyRemovesAfterConfirmationAndNeverSends() = runScreen(::conversation, {
        openConversation()
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
        val db = app.store.retryLedger
        val original = SubmittedMessage("בדיקה", null, messageParameters(22, false, 0).put("text", "בדיקה"))
        db.claim(scope, original, false)
        typeQuery("בדיקה")
        fun review() {
            control("פעולות צ'אט").performClick()
            await { dialog()?.isShowing == true && dialog().listView != null }
            choose("בדיקת אזהרה לטיוטה")
            await { mediaLabel("הסרת אזהרה מקומית") != null }
        }
        review()
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(db.snapshot(scope.credential).exact(scope, original))
        review()
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !db.snapshot(scope.credential).exact(scope, original) }
        assertEquals("בדיקה", findField().text.toString())
        assertEquals(0, app.textWrites.get())
    })

    @Test fun clearPhotoWarningWithoutReadingOrUploading() = runScreen(::conversation, {
        openConversation()
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
        val db = app.store.retryLedger
        db.claim(scope, SubmittedMessage.forUpload(UploadType.PHOTO), false)
        db.claim(scope, SubmittedMessage.forUpload(UploadType.AUDIO), false)
        val unread = choosePhoto("pixels")
        dialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        await { mediaLabel("הסרת אזהרה מקומית") != null }
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { !db.uploadWarning(scope, UploadType.PHOTO) }
        assertTrue(db.uploadWarning(scope, UploadType.AUDIO))
        assertEquals(6, unread.available())
        assertEquals(0, app.uploadWrites.get())
    })

    @Test fun activeAndReplacedAttemptsBlockStaleRemoval() = runScreen(::conversation, {
        openConversation()
        val owner = Composer(app.store.bots().single().getString("credential_revision"), 22)
        val marker = SubmittedMessage.forUpload(UploadType.PHOTO)
        app.store.retryLedger.claim(owner.scope, marker, false)
        val before = app.warningGeneration
        val attempt = UploadAttempt(owner, null)
        assertTrue(app.beginSend(attempt))
        var refused = 0
        app.dismissWarning(7, owner.scope, marker, app.warningGeneration) { if (!it) refused++ }
        app.finishUpload(attempt, UploadResult("בוטל"))
        await { app.pendingSend(owner) == null }
        app.dismissWarning(7, owner.scope, marker, before) { if (!it) refused++ }
        assertEquals(2, refused)
        assertTrue(app.store.retryLedger.uploadWarning(owner.scope, UploadType.PHOTO))
    })

    @Test fun failedUploadClaimStopsBeforeMultipartAndKeepsDraft() = runScreen(::conversation, {
        openConversation()
        typeQuery("טיוטה")
        choosePhoto()
        app.failRetryStorage = true
        confirmPhoto()
        waitForCount("הקובץ לא נשלח. לא ניתן לשמור את מצב השליחה במכשיר")
        app.failRetryStorage = false
        assertEquals(0, app.uploadWrites.get())
        assertEquals("טיוטה", findField().text.toString())
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
        assertFalse(app.store.retryLedger.uploadWarning(scope, UploadType.PHOTO))
    })

    @Test fun hiddenChatDuringFilePreflightCannotUpload() = runScreen(::conversation, {
        openConversation()
        choosePhoto()
        app.holdAccess = true
        confirmPhoto()
        await { app.accessStarted.count == 0L }
        app.store.hideChat(app.store.bots().single(), 22)
        app.releaseAccess.countDown()
        waitForCount("הקובץ לא נשלח. השיחה הוסרה או שהבוט חסום")
        assertEquals(0, app.uploadWrites.get())
    })

    @Test fun unknownFileResultRequiresExplicitSecondConfirmation() = runScreen(::conversation, {
        openConversation()
        app.uploadFailure = "disconnect"
        choosePhoto()
        confirmPhoto()
        waitForCount("אין אישור מטלגרם. ייתכן שהקובץ נשלח. בדקו לפני ניסיון חוזר.")
        val scope = SendScope(app.store.bots().single().getString("credential_revision"), 22, 0)
        RetryLedger(app, app::retryCipherForTest).use { reopened ->
            assertTrue(reopened.uploadWarning(scope, UploadType.PHOTO))
        }
        control("הסתרת מצב השליחה").performClick()
        app.uploadFailure = null
        choosePhoto()
        assertEquals("שליחה נוספת", dialog().getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals(1, app.uploads.size)
        confirmPhoto()
        waitForCount("טלגרם אישרה את שליחת הקובץ")
        assertEquals(2, app.uploads.size)
    })

    @Test fun fileResultStaysInOriginalTopicWhenNavigatingAway() = runScreen(::mentionForum, {
        openMentionForum()
        app.holdUpload = true
        app.uploadFailure = "disconnect"
        choosePhoto()
        confirmPhoto()
        waitForCount("ממתין לאישור הקובץ מטלגרם…")
        assertTrue(app.uploads.single().contains("name=\"message_thread_id\"\r\n\r\n20\r\n"))
        click("בחירת נושא")
        choose("נושא ‎#10")
        assertTrue(control(attachLabel).isEnabled)
        app.releaseUpload.countDown()
        val scope = Composer(app.store.bots().single().getString("credential_revision"), -100, 20)
        await { app.pendingSend(scope) == null }
        assertFalse(views().filterIsInstance<TextView>().any { it.text.startsWith("אין אישור מטלגרם") })
        click("בחירת נושא")
        choose("נושא ‎#20")
        waitForCount("אין אישור מטלגרם. ייתכן שהקובץ נשלח. בדקו לפני ניסיון חוזר.")
        assertEquals(1, app.uploads.size)
    })

    private fun control(label: String) = views().first { it.isShown && it.contentDescription == label }
    private fun findField() = views().filterIsInstance<EditText>().single { it.isShown }
    private fun findText(value: String) {
        findField().setText(value)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(230))
    }
    private fun waitForCount(expected: String) {
        await { views().filterIsInstance<TextView>().any { it.isShown && it.text.toString() == expected } }
    }

    @Test @Config(qualifiers = "en-rUS-w360dp-h520dp")
    fun inChatSearchMovesBetweenMessagesAndRestoresReadingAndDraft() = runScreen(::conversation, { controller ->
        openConversation()
        val text = "טיוטה לפני חיפוש"
        findField().setText(text)
        fun scroll() = views().filterIsInstance<ScrollView>().single { it.isShown }
        fun row(id: Int) = views().filterIsInstance<ReplyCell>().single { it.tag == id.toLong() }
        scroll().scrollTo(0, row(8).top + 5)
        val before = app.accesses.get()
        control("חיפוש בשיחה").performClick()
        assertEquals(View.LAYOUT_DIRECTION_RTL, findField().layoutDirection)
        assertFalse(findField().isSaveEnabled)
        findText("לדוגמה")
        waitForCount("1 מתוך 25")
        assertTrue(row(25).isActivated)
        assertFalse(control("התאמה חדשה יותר").isEnabled)
        control("התאמה ישנה יותר").performClick()
        waitForCount("2 מתוך 25")
        assertTrue(row(24).isActivated)
        assertFalse(row(25).isActivated)
        control("התאמה חדשה יותר").performClick()
        assertTrue(row(25).isActivated)
        findText("הודעה 1 לדוגמה")
        waitForCount("1 מתוך 1")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertTrue(row(1).isActivated)
        assertTrue(scroll().scrollY < row(1).bottom)
        assertFalse(control("התאמה ישנה יותר").isEnabled)
        assertEquals(before, app.accesses.get())
        controller.recreate()
        activity = controller.get()
        waitForCount("1 מתוך 1")
        assertEquals("הודעה 1 לדוגמה", findField().text.toString())
        assertTrue(row(1).isActivated)
        assertEquals(before, app.accesses.get())
        control("סגירת החיפוש").performClick()
        await { views().filterIsInstance<EditText>().any { it.isShown && it.isEnabled } }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertEquals(-5, row(8).top - scroll().scrollY)
        assertEquals(text, findField().text.toString())
        assertFalse(row(1).isActivated)
        assertEquals(0, app.sends.get())
    })

    @Test fun replyingToSearchHitRevealsComposerAndKeepsDraft() = runScreen(::conversation, {
        openConversation()
        findField().setText("טיוטה")
        control("חיפוש בשיחה").performClick()
        findText("הודעה 8 לדוגמה")
        waitForCount("1 מתוך 1")
        val row = views().filterIsInstance<ReplyCell>().single { it.tag == 8L }
        assertTrue(row.isActivated)
        row.performLongClick()
        await { dialog()?.isShowing == true }
        choose("תגובה")
        assertTrue(label("תגובה: הודעה 8").isShown)
        assertTrue(control("חיפוש בשיחה").isShown)
        assertEquals("טיוטה", findField().text.toString())
        assertEquals(0, app.sends.get())
    })

    @Test fun inChatSearchKeepsTheSelectedIdWhenUpdatesArriveAndDropsRemovedResults() =
        runScreen(::conversation, {
            openConversation()
            control("חיפוש בשיחה").performClick()
            findText("לדוגמה")
            waitForCount("1 מתוך 25")
            control("התאמה ישנה יותר").performClick()
            val bot = app.store.bots().single()
            app.updates.saveMessage(bot, JSONObject("""{"message_id":30,"text":"תוספת לדוגמה",
                "chat":{"id":22,"type":"private","first_name":"שיחה"}}"""))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            waitForCount("3 מתוך 26")
            assertTrue((label("הודעה 24 לדוגמה").parent as ReplyCell).isActivated)
            app.store.deleteMessage(bot, 22, 24)
            activity.onChanged(7, 22, false)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            waitForCount("1 מתוך 25")
            assertTrue((label("תוספת לדוגמה").parent as ReplyCell).isActivated)
            findField().setText("לדוגמה")
            findText("אין מילה כזאת")
            waitForCount("אין התאמות במכשיר")
            assertFalse(control("התאמה ישנה יותר").isEnabled)
            assertFalse(views().filterIsInstance<ReplyCell>().any { it.isActivated })
            control("ניקוי החיפוש").performClick()
            assertTrue(findField().text.isEmpty())
            @Suppress("DEPRECATION")
            activity.onBackPressed()
            assertTrue(control("חיפוש בשיחה").isShown)
        })

    @Test @Config(qualifiers = "en-rUS-w320dp-h580dp-night")
    fun nestedSearchMatchesPointedCaptionOnlyInActiveBotChatAndTopicOffline() = runScreen({ bot ->
        fun save(owner: JSONObject, chat: Long, id: Int, topic: Int, caption: String) {
            app.updates.saveMessage(owner, JSONObject("""{"chat":{"id":$chat,"title":"פורום","is_forum":true,
                "type":"supergroup"},"message_id":$id,"message_thread_id":$topic,"is_topic_message":true,
                "document":{"file_id":"fixture","file_name":"test.pdf"}}""").put("caption", caption))
        }
        val second = app.store.saveBot(JSONObject("""{"id":8,"first_name":"משני"}"""), "8:fixture")
        save(bot, -100, 10, 10, "כניסה ייחודית")
        save(bot, -100, 11, 10, "🎈 שָׁלוֹם")
        save(bot, -100, 20, 20, "שלום מנושא אחר")
        save(bot, -200, 21, 10, "שלום מצ׳אט אחר")
        save(second, -100, 30, 10, "שלום מבוט אחר")
    }, { controller ->
        try {
            searchFor("כניסה ייחודית")
            openResult("פורום")
            control("חיפוש בשיחה").performClick()
            assertEquals("חיפוש בנושא הנוכחי", findField().hint)
            findText("שלום")
            waitForCount("1 מתוך 1")
            val body = label("🎈 שָׁלוֹם").text as android.text.Spanned
            val span = body.getSpans(0, body.length, android.text.style.BackgroundColorSpan::class.java).single()
            assertEquals(3, body.getSpanStart(span))
            assertEquals("שָׁלוֹם", body.subSequence(3, body.getSpanEnd(span)).toString())
            controller.recreate()
            activity = controller.get()
            waitForCount("1 מתוך 1")
            control("סגירת החיפוש").performClick()
            assertTrue((label("כניסה ייחודית").parent as ReplyCell).isActivated)
            assertTrue(label("תצוגה מקומית").isShown)
            click("בחירת נושא")
            choose("נושא ‎#20")
            control("חיפוש בשיחה").performClick()
            assertTrue(findField().text.isEmpty())
            findText("כניסה ייחודית")
            waitForCount("אין התאמות במכשיר")
            assertEquals(0, app.accesses.get())
            assertEquals(0, app.downloads.get())
            assertEquals(0, app.sends.get())
        } finally { app.store.removeBot(8) }
    })

    private fun results() = views().filterIsInstance<android.widget.ListView>().single()
    private fun waitResults(count: Int) {
        await { results().count == count }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
    }

    private fun searchFor(query: String, count: Int = 1) {
        click("Fixture")
        click("חיפוש במכשיר")
        assertEquals(View.LAYOUT_DIRECTION_RTL, findField().layoutDirection)
        assertFalse(findField().isSaveEnabled)
        findText(query)
        waitResults(count)
    }

    private fun openResult(prefix: String) {
        val list = results()
        val index = (0 until list.count).first { list.getItemAtPosition(it).toString().startsWith(prefix) }
        val row = list.getChildAt(index - list.firstVisiblePosition)
        assertNotNull("Result should be visible", row)
        list.performItemClick(row, index, list.getItemIdAtPosition(index))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Suppress("DEPRECATION")
    @Test @Config(qualifiers = "en-rUS-w360dp-h580dp")
    fun globalSearchRestoresVisibleRowSelectionAndCursorAcrossRotationAndReorder() =
        runScreen(::conversation, { controller ->
            searchFor("לדוגמה", 25)
            findField().setSelection(2)
            results().setSelectionFromTop(9, -7)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            fun assertAnchor() {
                val row = results().getChildAt(0)
                assertEquals(ResultKey(22, 0, 16), row.tag)
                assertEquals(-7, row.top - results().paddingTop)
                assertEquals("לדוגמה", findField().text.toString())
                assertEquals(2, findField().selectionStart)
            }
            assertAnchor()
            controller.recreate()
            activity = controller.get()
            waitResults(25)
            assertAnchor()
            openResult("שיחה\nהודעה 15 ")
            assertTrue((label("הודעה 15 לדוגמה").parent as ReplyCell).isActivated)
            controller.recreate()
            activity = controller.get()
            app.updates.saveMessage(app.store.bots().single(), JSONObject("""{"message_id":30,
                "text":"עדכון לדוגמה","chat":{"id":22,"type":"private","first_name":"שיחה"}}"""))
            activity.onBackPressed()
            waitResults(26)
            assertAnchor()
            val selected = results().getChildAt(1)
            assertEquals(ResultKey(22, 0, 15), selected.tag)
            assertTrue(selected.isActivated)
            assertTrue(selected.contentDescription.startsWith("התוצאה שנפתחה"))
            openResult("שיחה\nהודעה 14 ")
            app.store.deleteMessage(app.store.bots().single(), 22, 14)
            control("חזרה").performClick()
            waitResults(25)
            assertAnchor()
            assertFalse(views().any { it.tag == ResultKey(22, 0, 14) || it.isActivated && it.tag is ResultKey })
            activity.onBackPressed()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertTrue(label("חיפוש במכשיר").isShown)
            assertEquals(0, app.accesses.get())
        })

    @Suppress("DEPRECATION")
    @Test @Config(qualifiers = "en-rUS-w320dp-h580dp-night")
    fun globalSearchSeparatesTopicsChatsAndBotsAndClearsOnExit() = runScreen({ bot ->
        val other = app.store.saveBot(JSONObject("""{"id":8,"first_name":"שני"}"""), "8:fixture")
        fun put(owner: JSONObject, chat: Int, thread: Int, title: String, text: String) {
            app.updates.saveMessage(owner, JSONObject("""{"message_id":$thread,"message_thread_id":$thread,
                "is_topic_message":true,"chat":{"id":$chat,"type":"supergroup","title":"$title","is_forum":true}}""")
                .put("text", text))
        }
        put(bot, -100, 10, "קבוצה", "שָׁלוֹם א")
        put(bot, -100, 20, "קבוצה", "שלום ב")
        put(bot, -200, 10, "אחר", "שלום ג")
        put(other, -100, 10, "קבוצה", "שלום פרטי")
    }, {
        try {
            searchFor("שלום", 3)
            openResult("קבוצה · נושא ‎#10")
            assertTrue(label("שָׁלוֹם א").isShown)
            click("בחירת נושא")
            choose("נושא ‎#20")
            assertTrue(label("שלום ב").isShown)
            control("חזרה").performClick()
            waitResults(3)
            assertTrue(views().single { it.tag == ResultKey(-100, 10, 10) }.isActivated)
            openResult("אחר")
            assertTrue(label("שלום ג").isShown)
            assertFalse(views().filterIsInstance<TextView>().any { it.text == "שלום ב" })
            activity.onBackPressed()
            waitResults(3)
            assertTrue(views().single { it.tag == ResultKey(-200, 10, 10) }.isActivated)
            control("ניקוי החיפוש").performClick()
            assertTrue(findField().text.isEmpty())
            assertEquals(0, results().count)
            findText("שלום")
            waitResults(3)
            control("סגירת החיפוש").performClick()
            control("Fixture · החלפת בוט").performClick()
            choose("שני")
            click("חיפוש במכשיר")
            assertTrue(findField().text.isEmpty())
            findText("שלום")
            waitResults(1)
            assertTrue(results().getItemAtPosition(0).toString().endsWith("שלום פרטי"))
            assertEquals(0, app.accesses.get())
            assertEquals(0, app.downloads.get())
            assertEquals(0, app.sends.get())
        } finally { app.store.removeBot(8) }
    })

    @Test fun rotatingAnOpenResultAfterCredentialReplacementDropsOldSearch() =
        runScreen(::conversation, { controller ->
            searchFor("הודעה 1 לדוגמה")
            openResult("שיחה")
            app.store.saveBot(JSONObject("""{"id":7,"first_name":"הוחלף"}"""), "7:replacement")
            controller.recreate()
            activity = controller.get()
            assertTrue(label("הוחלף").isShown)
            assertFalse(views().any { it is ReplyCell || it is EditText })
            click("הוחלף")
            click("חיפוש במכשיר")
            assertTrue(findField().text.isEmpty())
            assertEquals(0, app.accesses.get())
        })

    @Test fun globalSearchRechecksDeletedAndHiddenResultsBeforeOpening() = runScreen(::conversation, {
        searchFor("הודעה 1 לדוגמה")
        val bot = app.store.bots().single()
        app.store.deleteMessage(bot, 22, 1)
        openResult("שיחה")
        waitForCount("לא נמצאו תוצאות במכשיר")
        assertEquals(0, results().count)
        findText("שיחה")
        waitResults(1)
        openResult("שיחה")
        assertTrue(label("תצוגה מקומית").isShown)
        control("חזרה").performClick()
        waitResults(1)
        app.store.hideChat(bot, 22)
        openResult("שיחה")
        waitForCount("לא נמצאו תוצאות במכשיר")
        assertEquals("שיחה", findField().text.toString())
        assertEquals(0, app.accesses.get())
    })

    private fun incomingFiles(bot: JSONObject) {
        val chat = JSONObject("""{"id":22,"type":"private","first_name":"שיחה"}""")
        app.updates.saveMessage(bot, JSONObject("""{"message_id":51,"document":{"file_id":"doc","mime_type":"application/pdf"}}""")
            .put("chat", chat))
        app.updates.saveMessage(bot, JSONObject("""{"message_id":52,"photo":[{"file_id":"picture","width":20,"height":20}]}""")
            .put("chat", chat))
    }

    private fun mediaLabel(prefix: String) = dialog()?.takeIf { it.isShowing }?.window?.decorView?.tree()
        ?.filterIsInstance<TextView>()?.firstOrNull { it.text.startsWith(prefix) }

    private fun partialDocument() {
        app.holdDownload = true
        click("פתיחת מסמך")
        assertEquals(0, app.downloads.get())
        choose("הורדה ופתיחה")
        await { mediaLabel("התקבלו 1 מתוך 3 בתים") != null }
    }

    private fun awaitMediaCleanup() {
        app.downloadsWorker.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(java.io.File(app.cacheDir, "incoming").listFiles().orEmpty().isEmpty())
    }

    @Test fun rotationKeepsOneTransferAndCancelDropsPartialDocument() = runScreen(::incomingFiles, { controller ->
        openConversation()
        partialDocument()
        controller.recreate()
        activity = controller.get()
        await { mediaLabel("התקבלו 1 מתוך 3 בתים") != null }
        assertEquals(1, app.downloads.get())
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, mediaLabel("התקבלו")!!.accessibilityLiveRegion)
        assertEquals("ביטול ההורדה", dialog().getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        await { app.disconnected.get() > 0 }
        awaitMediaCleanup()
        assertNull(shadowOf(activity).peekNextStartedActivity())
    })

    @Test fun anotherManualRequestSupersedesPartialDocumentWithoutExternalIntent() = runScreen(::incomingFiles, {
        openConversation()
        partialDocument()
        app.failDownload = true
        click("פתיחת תמונה")
        await { mediaLabel("ההורדה נקטעה") != null }
        awaitMediaCleanup()
        assertEquals(2, app.downloads.get())
        assertEquals("ניסיון חוזר", dialog().getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertNull(shadowOf(activity).peekNextStartedActivity())
    })

    @Test fun protectionEnabledDuringTransferPreventsOpeningAndErasesCopy() = runScreen(::incomingFiles, {
        openConversation()
        partialDocument()
        app.protectChat = true
        app.releaseDownload.countDown()
        await { mediaLabel("אין אפשרות לפתוח מסמך") != null }
        awaitMediaCleanup()
        assertNull(shadowOf(activity).peekNextStartedActivity())
    })

    @Test fun deletionWhileDownloadingCannotLaunchViewer() = runScreen(::incomingFiles, {
        openConversation()
        partialDocument()
        app.store.deleteMessage(app.store.bots().single(), 22, 51)
        app.releaseDownload.countDown()
        awaitMediaCleanup()
        assertNull(shadowOf(activity).peekNextStartedActivity())
    })

    @Test fun changingBotCancelsDownloadEvenWhenChatIdsMatch() = runScreen({ bot ->
        incomingFiles(bot)
        val other = app.store.saveBot(JSONObject("""{"id":8,"first_name":"Second"}"""), "8:fixture")
        incomingFiles(other)
    }, {
        try {
            openConversation()
            partialDocument()
            control("חזרה").performClick()
            control("חזרה").performClick()
            click("Second")
            click("שיחה")
            await { app.disconnected.get() > 0 }
            awaitMediaCleanup()
            assertEquals(1, app.downloads.get())
            assertNull(shadowOf(activity).peekNextStartedActivity())
            assertFalse(dialog()?.isShowing == true)
        } finally {
            app.store.removeBot(8)
        }
    })

    // Robolectric allocates a new cache root for each app. Attach the declared provider
    // just as Android does so FileProvider does not reuse another test's path strategy.
    private fun attachIncomingProvider() {
        val info = requireNotNull(app.packageManager.resolveContentProvider(
            "${app.packageName}.incoming", android.content.pm.PackageManager.GET_META_DATA))
        IncomingProvider().attachInfo(app, info)
    }

    @Test fun interruptedDocumentRequiresManualRetryAndKeepsUriPrivate() = runScreen(::incomingFiles, {
        attachIncomingProvider()
        openConversation()
        app.failDownload = true
        click("פתיחת מסמך")
        choose("הורדה ופתיחה")
        await { mediaLabel("ההורדה נקטעה") != null }
        awaitMediaCleanup()
        assertFalse(mediaLabel("ההורדה")!!.text.contains("fixture-private"))
        assertEquals(1, app.downloads.get())
        assertNull(shadowOf(activity).peekNextStartedActivity())
        app.failDownload = false
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { shadowOf(activity).peekNextStartedActivity() != null }
        assertEquals(Intent.ACTION_CHOOSER, shadowOf(activity).nextStartedActivity.action)
        assertEquals(2, app.downloads.get())
        app.mediaCache.clean(7)
    })

    private fun securePhoto(bot: JSONObject) {
        conversation(bot)
        app.updates.saveMessage(bot, JSONObject("""{"message_id":17,"has_protected_content":true,
            "date":1733400000,"photo":[{"file_id":"synthetic","width":20,"height":20}],
            "chat":{"id":22,"type":"private","first_name":"שיחה"}}"""))
        app.downloadBytes = java.io.ByteArrayOutputStream().also {
            android.graphics.Bitmap.createBitmap(20, 20, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
    }

    private fun openSecurePhoto(): android.app.Dialog {
        click("פתיחת תמונה")
        fun latest() = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        await { latest().window!!.decorView.tree().any { it is ZoomPhoto } }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
        val viewer = latest()
        assertTrue(viewer.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
        return viewer
    }

    private fun ZoomPhoto.stroke(direction: Int, cancel: Boolean = false, twoFingers: Boolean = false) {
        val start = android.os.SystemClock.uptimeMillis()
        val x = width * .5f
        val y = height * .5f
        val step = direction * resources.displayMetrics.density * 35
        fun touch(t: Long, action: Int, dy: Float, count: Int = 1) {
            val points = Array(count) { i -> MotionEvent.PointerCoords().apply {
                this.x = x + i * 60
                this.y = y + dy
                pressure = 1f
            } }
            val ids = Array(count) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
            val event = MotionEvent.obtain(start, start + t, action, count, ids, points, 0, 0, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            dispatchTouchEvent(event)
            event.recycle()
        }
        touch(0, MotionEvent.ACTION_DOWN, 0f)
        touch(30, MotionEvent.ACTION_MOVE, step)
        touch(60, MotionEvent.ACTION_MOVE, step * 2)
        if (twoFingers) {
            touch(65, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), step * 2, 2)
            touch(70, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), step * 2, 2)
        }
        touch(90, MotionEvent.ACTION_MOVE, direction * height * .42f)
        touch(110, if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, direction * height * .42f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(450))
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h520dp-night")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun securePhotoDragLeavesZoomAndPinchAloneAndReturnsToSameMessage() = runScreen(::securePhoto, {
        openConversation()
        typeQuery("טיוטה")
        val scroll = views().filterIsInstance<ScrollView>().single()
        val source = views().filterIsInstance<ReplyCell>().single { it.tag == 17L }
        scroll.scrollTo(0, source.top - 12)
        val position = scroll.scrollY
        assertTrue(position > 0)
        val viewer = openSecurePhoto()
        fun nodes() = viewer.window!!.decorView.tree()
        val photo = nodes().filterIsInstance<ZoomPhoto>().single()
        assertTrue(photo.height > 0)
        photo.stroke(1, cancel = true)
        assertTrue(viewer.isShowing)
        photo.stroke(-1, twoFingers = true)
        assertTrue(viewer.isShowing)
        nodes().first { it.contentDescription == "הגדלת התמונה" }.performClick()
        photo.stroke(1)
        assertTrue(viewer.isShowing)
        nodes().first { it.contentDescription == "הקטנת התמונה" }.performClick()
        val manager = shadowOf(activity.getSystemService(android.view.accessibility.AccessibilityManager::class.java)!!)
        manager.setTouchExplorationEnabled(true)
        try {
            photo.stroke(1)
            assertTrue(viewer.isShowing)
        } finally { manager.setTouchExplorationEnabled(false) }
        photo.stroke(-1)
        assertFalse(viewer.isShowing)
        assertEquals(position, scroll.scrollY)
        assertTrue(source.isShown)
        assertEquals("טיוטה", findField().text.toString())
        assertEquals(1, app.downloads.get())
        assertNull(shadowOf(activity).peekNextStartedActivity())
    })

    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Suppress("DEPRECATION")
    fun doubleTapZoomAndSystemBackKeepTheConversationOpen() = runScreen(::securePhoto, {
        openConversation()
        val viewer = openSecurePhoto()
        val photo = viewer.window!!.decorView.tree().filterIsInstance<ZoomPhoto>().single()
        val start = android.os.SystemClock.uptimeMillis()
        repeat(2) { i ->
            val down = start + i * 110L
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, down + action * 20L, action, photo.width / 2f, photo.height / 2f, 0)
                photo.dispatchTouchEvent(event)
                event.recycle()
            }
        }
        assertTrue(viewer.window!!.decorView.tree().any { it.contentDescription == "גודל התמונה 300 אחוזים" })
        assertTrue(viewer.isShowing)
        viewer.onBackPressed()
        await { !viewer.isShowing }
        assertTrue(label("פתיחת תמונה").isShown)
        assertEquals(1, app.downloads.get())
    })

    @Test @Config(qualifiers = "en-rUS-w320dp-h480dp-mdpi")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun photoControlsFitLargeTypeAndExposeHebrewZoomAndDismissActions() {
        val oldSize = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            runScreen(::securePhoto, {
                openConversation()
                val viewer = openSecurePhoto()
                fun nodes() = viewer.window!!.decorView.tree()
                val photo = nodes().filterIsInstance<ZoomPhoto>().single()
                assertEquals(2f, photo.resources.configuration.fontScale, .01f)
                assertEquals(View.LAYOUT_DIRECTION_RTL, photo.layoutDirection)
                for (label in listOf("הקטנת התמונה", "הגדלת התמונה", "סגירת התמונה")) {
                    val button = nodes().first { it.contentDescription == label }
                    assertTrue(button.width >= 48 && button.height >= 48)
                    if (button is TextView) {
                        val metrics = button.paint.fontMetricsInt
                        // The original button used 8dp top/bottom padding with font padding enabled.
                        assertTrue(metrics.bottom - metrics.top + 16 > button.height)
                        assertTrue(button.lineHeight + button.paddingTop + button.paddingBottom <= button.height)
                        assertTrue(button.paint.measureText(button.text.toString()) <= button.width - button.paddingLeft - button.paddingRight)
                    }
                }
                val actions = photo.createAccessibilityNodeInfo().actionList
                assertTrue(actions.any { it.label == "סגירת התמונה" })
                assertTrue(actions.any { it.label == "הגדלת התמונה" })
                assertTrue(photo.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
                assertTrue(nodes().any { it.contentDescription == "גודל התמונה 300 אחוזים" })
                assertTrue(photo.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_DISMISS, null))
                await { !viewer.isShowing }
                assertTrue(label("פתיחת תמונה").isShown)
            })
        } finally { RuntimeEnvironment.setFontScale(oldSize) }
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h520dp-night")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun manualPhotoZoomRotationAndClosePreserveChat() = runScreen(::incomingFiles, { controller ->
        val bitmap = android.graphics.Bitmap.createBitmap(20, 20, android.graphics.Bitmap.Config.ARGB_8888)
        app.downloadBytes = java.io.ByteArrayOutputStream().also {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        openConversation()
        typeQuery("טיוטה")
        assertEquals(0, app.downloads.get())
        click("פתיחת תמונה")
        fun viewer() = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        fun contents() = viewer().window!!.decorView.tree()
        await { contents().any { it is ZoomPhoto } }
        assertTrue(viewer().window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
        contents().first { it.contentDescription == "הגדלת התמונה" }.performClick()
        assertTrue(contents().filterIsInstance<TextView>().any { it.text.toString() == "150%" })
        controller.recreate()
        activity = controller.get()
        await { contents().filterIsInstance<TextView>().any { it.text.toString() == "150%" } }
        contents().first { it.contentDescription == "הקטנת התמונה" }.performClick()
        assertTrue(contents().filterIsInstance<TextView>().any { it.text.toString() == "100%" })
        contents().first { it.contentDescription == "סגירת התמונה" }.performClick()
        await { !viewer().isShowing && views().filterIsInstance<EditText>().any { it.isEnabled } }
        assertEquals("טיוטה", findField().text.toString())
        assertEquals(1, app.downloads.get())
        awaitMediaCleanup()
    })

    @Test fun offlineSearchOpensCaptionAndDocumentIsSharedOnlyAfterConfirmation() = runScreen({ bot ->
        app.updates.saveMessage(bot, JSONObject("""{"message_id":4,"caption":"שָׁלוֹם",
            "document":{"file_id":"fixture","file_name":"x.pdf","mime_type":"application/pdf"},
            "chat":{"id":22,"type":"private","first_name":"Chat"}}"""))
    }, {
        attachIncomingProvider()
        searchFor("שלום")
        openResult("Chat")
        assertTrue(label("שָׁלוֹם").isShown)
        assertEquals(0, app.accesses.get())
        assertEquals(0, app.downloads.get())
        click("פתיחת מסמך")
        assertEquals(0, app.downloads.get())
        choose("הורדה ופתיחה")
        await {
            if (mediaLabel("לא ניתן לפתוח את הקובץ") != null || ShadowToast.getTextOfLatestToast()?.contains("לא נמצא יישום") == true)
                fail("External open failed after ${app.accesses.get()} permission checks and ${app.downloads.get()} downloads")
            shadowOf(activity).peekNextStartedActivity() != null
        }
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
            openResult("Forum")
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

    @Test fun replyDoesNotCrossTopicOrChatAndStaleQuoteCannotResolve() = runScreen({ bot ->
        val chat = JSONObject("""{"id":-100,"type":"supergroup","title":"פורום","is_forum":true}""")
        app.updates.saveMessage(bot, JSONObject("""{"message_id":13,"text":"המקור","message_thread_id":10,"is_topic_message":true}""")
            .put("chat", chat))
        app.updates.saveMessage(bot, JSONObject("""{"message_id":22,"text":"תגובה לדוגמה","message_thread_id":20,
            "is_topic_message":true,"reply_to_message":{"message_id":13}}""").put("chat", chat))
        app.updates.saveMessage(bot, JSONObject("""{"message_id":13,"text":"אחר","chat":{"id":22,"type":"private","first_name":"שיחה"}}"""))
    }, {
        click("Fixture")
        click("פורום")
        await { views().filterIsInstance<EditText>().single().isEnabled }
        views().first { it.contentDescription?.startsWith("מעבר להודעת המקור") == true }.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("אינה שמורה"))
        val original = label("תגובה לדוגמה").parent as ReplyCell
        drag(original, 70, 0)
        await { views().any { it.contentDescription == "בטל תשובה או עריכה" } }
        click("בחירת נושא")
        choose("נושא ‎#10")
        choose("מעבר נושא")
        assertTrue(label("המקור").isShown)
        assertFalse(views().any { it.contentDescription == "בטל תשובה או עריכה" })
        views().first { it.contentDescription == "חזרה" }.performClick()
        click("שיחה")
        assertTrue(label("אחר").isShown)
        assertFalse(views().any { it.contentDescription == "בטל תשובה או עריכה" })
        assertEquals(0, app.sends.get())
    })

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
