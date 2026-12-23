package il.botdeck.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var store: Store
    private val ui = Handler(Looper.getMainLooper())
    private var root: LinearLayout? = null
    private var currentBot: JSONObject? = null
    private var currentChat: JSONObject? = null
    private var replyTo: JSONObject? = null
    private var editing: JSONObject? = null
    private var parseMode: String? = null
    private var silent = false
    private val polling = mutableSetOf<Long>()
    private var pendingUpload: String? = null // method
    private val TEAL = Color.parseColor("#0E7C86")
    private val INK = Color.parseColor("#14323A")
    private val MUTED = Color.parseColor("#6B7F86")
    private val BG = Color.parseColor("#F4F7F7")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        store.bots().forEach { startPolling(it) }
        showBots()
    }

    // ---------- helpers ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun bg(color: Int, radius: Int = 18): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun tv(text: String, size: Float = 16f, color: Int = INK, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
    private fun btn(text: String, filled: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 15f
        background = bg(if (filled) TEAL else Color.WHITE, 14)
        setTextColor(if (filled) Color.WHITE else TEAL)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
        setOnClickListener { onClick() }
    }
    private fun input(hint: String, multi: Boolean = false, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
        this.hint = hint; textSize = 16f; background = bg(Color.WHITE, 14)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        inputType = if (multi) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE else type
        if (multi) minLines = 3
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(4), dp(6), dp(4), dp(6)) }
    }
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = bg(Color.WHITE, 20)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(12), dp(6), dp(12), dp(6)) }
        elevation = dp(2).toFloat()
    }
    private fun screen(title: String, back: (() -> Unit)? = null, actions: List<Pair<String, () -> Unit>> = emptyList()): LinearLayout {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(TEAL); setPadding(dp(10), dp(14), dp(10), dp(14))
        }
        if (back != null) bar.addView(btn("‹ חזרה", false) { back() })
        bar.addView(tv(title, 20f, Color.WHITE, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        actions.forEach { (label, fn) -> bar.addView(btn(label, false) { fn() }) }
        outer.addView(bar)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(24)) }
        scroll.addView(content); outer.addView(scroll)
        root = content
        setContentView(outer)
        return content
    }
    private fun toast(msg: String) = ui.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    private fun api(bot: JSONObject) = TelegramApi(bot.optString("token"))
    private fun bgTask(work: () -> String?) {
        thread {
            try { work()?.let { toast(it) } }
            catch (e: Exception) { toast("שגיאה: ${e.message}") }
        }
    }
    private fun dialog(title: String, view: View, ok: String = "אישור", onOk: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setView(view)
            .setPositiveButton(ok) { _, _ -> onOk() }.setNegativeButton("ביטול", null).show()
    }
    private fun menu(title: String, items: List<Pair<String, () -> Unit>>) {
        AlertDialog.Builder(this).setTitle(title)
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
    }
    private fun form(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(4))
        views.forEach { addView(it) }
    }
    private fun fmtDate(sec: Long): String =
        if (sec == 0L) "" else SimpleDateFormat("dd/MM HH:mm", Locale("he")).format(Date(sec * 1000))
    private fun chatTitle(c: JSONObject): String =
        c.optString("title").ifEmpty {
            listOf(c.optString("first_name"), c.optString("last_name")).filter { it.isNotEmpty() }
                .joinToString(" ").ifEmpty { c.optString("username").ifEmpty { "צ'אט ${c.optLong("id")}" } }
        }
    private fun userName(u: JSONObject?): String {
        if (u == null) return ""
        return listOf(u.optString("first_name"), u.optString("last_name")).filter { it.isNotEmpty() }
            .joinToString(" ").ifEmpty { u.optString("username") }
    }

    // ---------- bots screen ----------
    private fun showBots() {
        currentBot = null; currentChat = null
        val content = screen("🤖 BotDeck — הבוטים שלי", actions = listOf("➕ בוט" to { addBotDialog() }))
        val bots = store.bots()
        if (bots.isEmpty()) {
            content.addView(card().apply {
                addView(tv("עדיין אין בוטים", 19f, INK, true))
                addView(tv("צור בוט ב־@BotFather, העתק את הטוקן, והוסף אותו כאן. הטוקן נשמר רק במכשיר.", 15f, MUTED))
                addView(btn("➕ הוסף בוט עם טוקן") { addBotDialog() })
            })
        }
        bots.forEach { bot ->
            val chats = store.chats(bot.optLong("id"))
            content.addView(card().apply {
                addView(tv(bot.optString("name", "בוט"), 19f, INK, true))
                addView(tv("@${bot.optString("username")} · ${chats.size} צ'אטים התגלו", 14f, MUTED))
                val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(btn("פתח צ'אטים") { showChats(bot) })
                row.addView(btn("⚙️ ניהול", false) { botActions(bot) })
                row.addView(btn("🗑", false) {
                    menu("למחוק את הבוט מהאפליקציה?", listOf("כן, מחק" to {
                        store.removeBot(bot.optLong("id")); showBots()
                    }))
                })
                addView(row)
            })
        }
        content.addView(tv("טיפ: כדי שצ'אט יופיע, שלח הודעה לבוט או הוסף אותו לקבוצה. אפשר גם להוסיף צ'אט ידנית לפי מזהה או @username.", 13f, MUTED)
            .apply { setPadding(dp(20), dp(12), dp(20), dp(4)) })
    }

    private fun addBotDialog() {
        val tokenIn = input("טוקן מה־BotFather, למשל 123456:ABC…")
        dialog("הוספת בוט", form(tokenIn), "חבר") {
            val token = tokenIn.text.toString().trim()
            if (token.isEmpty()) return@dialog
            bgTask {
                val me = TelegramApi(token).callObj("getMe")
                val bot = JSONObject()
                    .put("token", token).put("id", me.optLong("id"))
                    .put("username", me.optString("username"))
                    .put("name", me.optString("first_name"))
                val bots = store.bots().filter { it.optLong("id") != me.optLong("id") }.toMutableList()
                bots.add(bot); store.saveBots(bots)
                startPolling(bot)
                ui.post { showBots() }
                "הבוט @${me.optString("username")} חובר ✅"
            }
        }
    }

    // ---------- polling ----------
    private fun startPolling(bot: JSONObject) {
        val botId = bot.optLong("id")
        synchronized(polling) { if (!polling.add(botId)) return }
        thread {
            val api = api(bot)
            while (store.bots().any { it.optLong("id") == botId }) {
                try {
                    val params = JSONObject()
                        .put("offset", store.offset(botId) + 1)
                        .put("timeout", 25)
                        .put("allowed_updates", JSONArray(listOf(
                            "message", "edited_message", "channel_post", "edited_channel_post",
                            "callback_query", "inline_query", "my_chat_member", "chat_member",
                            "chat_join_request", "poll_answer", "message_reaction")))
                    val updates = api.callArr("getUpdates", params)
                    for (i in 0 until updates.length()) {
                        val u = updates.optJSONObject(i) ?: continue
                        store.setOffset(botId, u.optLong("update_id"))
                        handleUpdate(bot, u)
                    }
                } catch (e: Exception) {
                    if ((e.message ?: "").contains("webhook", true) || (e.message ?: "").contains("409"))
                        toast("⚠️ לבוט @${bot.optString("username")} יש webhook פעיל, אי אפשר למשוך עדכונים. מחק אותו מניהול הבוט.")
                    Thread.sleep(5000)
                }
            }
            synchronized(polling) { polling.remove(botId) }
        }
    }

    private fun rememberChat(bot: JSONObject, chat: JSONObject?) {
        if (chat == null || chat.optLong("id") == 0L) return
        val botId = bot.optLong("id")
        val chats = store.chats(botId)
        val idx = chats.indexOfFirst { it.optLong("id") == chat.optLong("id") }
        val merged = if (idx >= 0) chats[idx] else JSONObject()
        chat.keys().forEach { merged.put(it, chat.opt(it)) }
        merged.put("last_seen", System.currentTimeMillis() / 1000)
        if (idx >= 0) chats[idx] = merged else chats.add(merged)
        store.saveChats(botId, chats.sortedByDescending { it.optLong("last_seen") })
    }

    private fun saveMessage(bot: JSONObject, msg: JSONObject, outgoing: Boolean = false, edited: Boolean = false) {
        val chat = msg.optJSONObject("chat") ?: return
        rememberChat(bot, chat)
        val botId = bot.optLong("id"); val chatId = chat.optLong("id")
        val msgs = store.messages(botId, chatId)
        val rec = JSONObject()
            .put("id", msg.optLong("message_id"))
            .put("from", userName(msg.optJSONObject("from")).ifEmpty { chatTitle(chat) })
            .put("from_id", msg.optJSONObject("from")?.optLong("id") ?: 0)
            .put("date", msg.optLong("date"))
            .put("outgoing", outgoing)
            .put("text", describeMessage(msg))
            .put("raw_text", msg.optString("text"))
            .put("reply_to", msg.optJSONObject("reply_to_message")?.optLong("message_id") ?: 0)
        val idx = msgs.indexOfFirst { it.optLong("id") == rec.optLong("id") && it.optLong("id") != 0L }
        if (idx >= 0) msgs[idx] = rec else msgs.add(rec)
        store.saveMessages(botId, chatId, msgs)
        ui.post {
            if (currentBot?.optLong("id") == botId) {
                if (currentChat?.optLong("id") == chatId) showChat(bot, currentChat!!, keepScroll = true)
                else if (currentChat == null) showChats(bot)
            }
        }
        if (edited) { /* already refreshed */ }
    }

    private fun describeMessage(m: JSONObject): String {
        val parts = mutableListOf<String>()
        if (m.has("text")) parts.add(m.optString("text"))
        if (m.has("caption")) parts.add(m.optString("caption"))
        val kinds = mapOf(
            "photo" to "🖼 תמונה", "document" to "📎 קובץ: ${m.optJSONObject("document")?.optString("file_name")}",
            "video" to "🎬 וידאו", "voice" to "🎤 הודעה קולית", "audio" to "🎵 אודיו",
            "sticker" to "🏷 מדבקה ${m.optJSONObject("sticker")?.optString("emoji")}",
            "animation" to "🎞 GIF", "video_note" to "⭕ וידאו עגול",
            "location" to "📍 מיקום", "contact" to "👤 איש קשר: ${m.optJSONObject("contact")?.optString("first_name")}",
            "poll" to "📊 סקר: ${m.optJSONObject("poll")?.optString("question")}",
            "dice" to "🎲 ${m.optJSONObject("dice")?.optString("emoji")} יצא ${m.optJSONObject("dice")?.optInt("value")}",
            "new_chat_members" to "➕ הצטרפו לצ'אט", "left_chat_member" to "➖ עזב את הצ'אט",
            "new_chat_title" to "✏️ כותרת חדשה: ${m.optString("new_chat_title")}",
            "pinned_message" to "📌 הודעה הוצמדה", "game" to "🎮 משחק", "venue" to "🏠 מקום",
            "invoice" to "🧾 חשבונית", "successful_payment" to "💳 תשלום בוצע")
        kinds.forEach { (k, label) -> if (m.has(k)) parts.add(label) }
        return parts.filter { it.isNotBlank() }.joinToString("\n").ifEmpty { "(הודעה)" }
    }

    private fun handleUpdate(bot: JSONObject, u: JSONObject) {
        when {
            u.has("message") -> saveMessage(bot, u.optJSONObject("message")!!)
            u.has("edited_message") -> saveMessage(bot, u.optJSONObject("edited_message")!!, edited = true)
            u.has("channel_post") -> saveMessage(bot, u.optJSONObject("channel_post")!!)
            u.has("edited_channel_post") -> saveMessage(bot, u.optJSONObject("edited_channel_post")!!, edited = true)
            u.has("my_chat_member") -> {
                val cm = u.optJSONObject("my_chat_member")!!
                rememberChat(bot, cm.optJSONObject("chat"))
                toast("ℹ️ סטטוס הבוט בצ'אט ${chatTitle(cm.optJSONObject("chat") ?: JSONObject())}: " +
                    (cm.optJSONObject("new_chat_member")?.optString("status") ?: ""))
                ui.post { if (currentBot?.optLong("id") == bot.optLong("id") && currentChat == null) showChats(bot) }
            }
            u.has("callback_query") -> {
                val cq = u.optJSONObject("callback_query")!!
                val msg = cq.optJSONObject("message")
                if (msg != null) {
                    val fake = JSONObject(msg.toString())
                        .put("text", "🔘 ${userName(cq.optJSONObject("from"))} לחץ: ${cq.optString("data")}")
                        .put("message_id", 0)
                    saveMessage(bot, fake)
                }
                // אישור אוטומטי כדי שהכפתור לא יסתובב
                try { api(bot).callBool("answerCallbackQuery", JSONObject().put("callback_query_id", cq.optString("id"))) }
                catch (_: Exception) {}
            }
            u.has("chat_join_request") -> {
                val r = u.optJSONObject("chat_join_request")!!
                rememberChat(bot, r.optJSONObject("chat"))
                toast("🙋 בקשת הצטרפות מ־${userName(r.optJSONObject("from"))} לצ'אט ${chatTitle(r.optJSONObject("chat") ?: JSONObject())}")
            }
            u.has("inline_query") -> {
                val q = u.optJSONObject("inline_query")!!
                try {
                    val results = JSONArray().put(JSONObject()
                        .put("type", "article").put("id", "1")
                        .put("title", "שליחת הטקסט")
                        .put("input_message_content", JSONObject().put("message_text", q.optString("query").ifEmpty { "שלום!" })))
                    api(bot).callBool("answerInlineQuery", JSONObject()
                        .put("inline_query_id", q.optString("id")).put("results", results).put("cache_time", 0))
                } catch (_: Exception) {}
            }
            u.has("poll_answer") -> {
                val p = u.optJSONObject("poll_answer")!!
                toast("📊 ${userName(p.optJSONObject("user"))} הצביע בסקר")
            }
        }
    }

    // ---------- chats screen ----------
    private fun showChats(bot: JSONObject) {
        currentBot = bot; currentChat = null; replyTo = null; editing = null
        val content = screen("💬 ${bot.optString("name")}", back = { showBots() },
            actions = listOf("➕ צ'אט" to { addChatDialog(bot) }, "⚙️" to { botActions(bot) }))
        val chats = store.chats(bot.optLong("id"))
        if (chats.isEmpty()) content.addView(card().apply {
            addView(tv("אין צ'אטים עדיין", 18f, INK, true))
            addView(tv("שלח הודעה לבוט @${bot.optString("username")} או הוסף אותו לקבוצה, והצ'אט יופיע כאן אוטומטית. בקבוצות הבוט רואה רק הודעות שמזכירות אותו, אלא אם כיבית Privacy Mode ב־BotFather (/setprivacy).", 14f, MUTED))
        })
        chats.forEach { chat ->
            val msgs = store.messages(bot.optLong("id"), chat.optLong("id"))
            val last = msgs.lastOrNull()
            content.addView(card().apply {
                addView(tv(chatTitle(chat), 18f, INK, true))
                addView(tv("${chat.optString("type")} · ${chat.optLong("id")}" +
                    (if (chat.optString("username").isNotEmpty()) " · @${chat.optString("username")}" else ""), 13f, MUTED))
                if (last != null) addView(tv(last.optString("text").take(90), 14f, MUTED))
                setOnClickListener { showChat(bot, chat) }
                setOnLongClickListener { chatActions(bot, chat); true }
            })
        }
    }

    private fun addChatDialog(bot: JSONObject) {
        val idIn = input("מזהה צ'אט או @username")
        dialog("הוספת צ'אט ידנית", form(idIn), "הוסף") {
            val v = idIn.text.toString().trim(); if (v.isEmpty()) return@dialog
            bgTask {
                val chat = api(bot).callObj("getChat", JSONObject().put("chat_id", v))
                rememberChat(bot, chat)
                ui.post { showChats(bot) }
                "הצ'אט ${chatTitle(chat)} נוסף ✅"
            }
        }
    }

    // ---------- chat screen ----------
    private fun showChat(bot: JSONObject, chat: JSONObject, keepScroll: Boolean = false) {
        currentBot = bot; currentChat = chat
        val content = screen(chatTitle(chat), back = { showChats(bot) },
            actions = listOf("ℹ️" to { chatInfo(bot, chat) }, "⚙️" to { chatActions(bot, chat) }))
        val msgs = store.messages(bot.optLong("id"), chat.optLong("id"))
        if (msgs.isEmpty()) content.addView(tv("אין הודעות עדיין. כתוב למטה כדי לשלוח.", 14f, MUTED)
            .apply { setPadding(dp(20), dp(10), dp(20), dp(4)) })
        msgs.forEach { m ->
            val out = m.optBoolean("outgoing")
            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = bg(if (out) Color.parseColor("#D9F0F2") else Color.WHITE, 16)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    (resources.displayMetrics.widthPixels * 0.82).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = if (out) Gravity.START else Gravity.END
                    setMargins(dp(12), dp(4), dp(12), dp(4))
                }
            }
            bubble.addView(tv("${if (out) "הבוט" else m.optString("from")} · ${fmtDate(m.optLong("date"))}" +
                (if (m.optLong("reply_to") != 0L) " · ↩️" else ""), 12f, MUTED, true))
            bubble.addView(tv(m.optString("text"), 16f))
            bubble.setOnLongClickListener { messageActions(bot, chat, m); true }
            content.addView(bubble)
        }
        // compose bar appended to outer layout
        val outer = content.parent.parent as LinearLayout
        if (replyTo != null || editing != null) {
            outer.addView(tv(if (editing != null) "✏️ עורך הודעה — שלח כדי לשמור" else "↩️ מגיב ל: ${replyTo!!.optString("text").take(60)}",
                13f, TEAL).apply { setPadding(dp(16), dp(6), dp(16), dp(0)) })
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE); setPadding(dp(8), dp(6), dp(8), dp(10))
        }
        val textIn = input("כתוב הודעה…", multi = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            minLines = 1; maxLines = 5
            if (editing != null) setText(editing!!.optString("raw_text"))
        }
        bar.addView(btn("➕", false) { attachMenu(bot, chat, textIn) })
        bar.addView(textIn)
        bar.addView(btn("שלח") { sendText(bot, chat, textIn) })
        outer.addView(bar)
        ui.post { (content.parent as? ScrollView)?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun sendText(bot: JSONObject, chat: JSONObject, textIn: EditText, extra: JSONObject? = null) {
        val text = textIn.text.toString()
        if (text.isBlank() && extra == null) return
        bgTask {
            val api = api(bot)
            if (editing != null) {
                val p = JSONObject().put("chat_id", chat.optLong("id"))
                    .put("message_id", editing!!.optLong("id")).put("text", text)
                parseMode?.let { p.put("parse_mode", it) }
                val res = api.callObj("editMessageText", p)
                saveMessage(bot, res, outgoing = true)
                editing = null
            } else {
                val p = JSONObject().put("chat_id", chat.optLong("id")).put("text", text)
                parseMode?.let { p.put("parse_mode", it) }
                if (silent) p.put("disable_notification", true)
                replyTo?.let { p.put("reply_parameters", JSONObject().put("message_id", it.optLong("id"))) }
                extra?.keys()?.forEach { p.put(it, extra.opt(it)) }
                val res = api.callObj("sendMessage", p)
                saveMessage(bot, res, outgoing = true)
                replyTo = null
            }
            ui.post { showChat(bot, chat) }
            null
        }
    }

    private fun attachMenu(bot: JSONObject, chat: JSONObject, textIn: EditText) {
        menu("שליחה / אפשרויות", listOf(
            "🖼 תמונה" to { pickFile("sendPhoto", "image/*") },
            "📎 קובץ" to { pickFile("sendDocument", "*/*") },
            "🎬 וידאו" to { pickFile("sendVideo", "video/*") },
            "🎵 אודיו" to { pickFile("sendAudio", "audio/*") },
            "🎤 קול (OGG)" to { pickFile("sendVoice", "audio/*") },
            "🎞 GIF" to { pickFile("sendAnimation", "image/gif") },
            "🏷 מדבקה לפי file_id" to { stickerDialog(bot, chat) },
            "📊 סקר" to { pollDialog(bot, chat) },
            "🎲 קובייה / משחק" to { diceMenu(bot, chat) },
            "📍 מיקום" to { locationDialog(bot, chat) },
            "👤 איש קשר" to { contactDialog(bot, chat) },
            "🔘 כפתורי Inline להודעה" to { inlineDialog(bot, chat, textIn) },
            "⌨️ מקלדת תשובה" to { replyKeyboardDialog(bot, chat, textIn) },
            "✍️ מצב עיצוב: ${parseMode ?: "רגיל"}" to {
                menu("עיצוב טקסט", listOf(
                    "רגיל" to { parseMode = null; toast("עיצוב רגיל") },
                    "HTML" to { parseMode = "HTML"; toast("HTML פעיל") },
                    "MarkdownV2" to { parseMode = "MarkdownV2"; toast("MarkdownV2 פעיל") }))
            },
            "🔕 שליחה שקטה: ${if (silent) "פעיל" else "כבוי"}" to { silent = !silent; toast(if (silent) "שליחה שקטה פעיל" else "שליחה שקטה כבוי") },
            "💬 פעולת צ'אט (מקליד…)" to {
                menu("פעולה", listOf("typing", "upload_photo", "upload_document", "record_voice", "find_location").map { a ->
                    a to { bgTask { api(bot).callBool("sendChatAction",
                        JSONObject().put("chat_id", chat.optLong("id")).put("action", a)); null } }
                })
            }
        ))
    }

    private fun pickFile(method: String, mime: String) {
        pendingUpload = method
        startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply {
            type = mime; addCategory(Intent.CATEGORY_OPENABLE)
        }, 42)
    }

    @Deprecated("deprecated")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 42 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val bot = currentBot ?: return; val chat = currentChat ?: return
        val method = pendingUpload ?: "sendDocument"
        val field = when (method) {
            "sendPhoto" -> "photo"; "sendVideo" -> "video"; "sendAudio" -> "audio"
            "sendVoice" -> "voice"; "sendAnimation" -> "animation"; else -> "document"
        }
        bgTask {
            var name = "file"
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (i >= 0) name = c.getString(i) ?: name
                }
            }
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw Exception("לא ניתן לקרוא את הקובץ")
            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
            val res = api(bot).upload(method, field, name, mime, bytes,
                JSONObject().put("chat_id", chat.optLong("id")))
            saveMessage(bot, res, outgoing = true)
            ui.post { showChat(bot, chat) }
            "נשלח ✅"
        }
    }

    // ---------- message / chat / bot actions ----------
    private fun messageActions(bot: JSONObject, chat: JSONObject, m: JSONObject) {
        val id = m.optLong("id")
        val items = mutableListOf<Pair<String, () -> Unit>>(
            "↩️ תגובה" to { replyTo = m; editing = null; showChat(bot, chat) },
            "📌 הצמד" to { bgTask { api(bot).callBool("pinChatMessage", JSONObject()
                .put("chat_id", chat.optLong("id")).put("message_id", id)); "הוצמד 📌" } },
            "📌 הסר הצמדה" to { bgTask { api(bot).callBool("unpinChatMessage", JSONObject()
                .put("chat_id", chat.optLong("id")).put("message_id", id)); "הוסר" } },
            "😀 תגובה (ריאקציה)" to {
                menu("ריאקציה", listOf("👍", "❤️", "🔥", "😂", "😮", "😢", "👎").map { e ->
                    e to { bgTask { api(bot).callBool("setMessageReaction", JSONObject()
                        .put("chat_id", chat.optLong("id")).put("message_id", id)
                        .put("reaction", JSONArray().put(JSONObject().put("type", "emoji").put("emoji", e)))); null } }
                })
            },
            "↪️ העבר לצ'אט אחר" to {
                val chats = store.chats(bot.optLong("id"))
                menu("העבר אל", chats.map { c -> chatTitle(c) to {
                    bgTask { val res = api(bot).callObj("forwardMessage", JSONObject()
                        .put("chat_id", c.optLong("id")).put("from_chat_id", chat.optLong("id")).put("message_id", id))
                        saveMessage(bot, res, outgoing = true); "הועבר ✅" }
                } })
            },
            "📋 העתק לצ'אט אחר" to {
                val chats = store.chats(bot.optLong("id"))
                menu("העתק אל", chats.map { c -> chatTitle(c) to {
                    bgTask { val res = api(bot).callObj("copyMessage", JSONObject()
                        .put("chat_id", c.optLong("id")).put("from_chat_id", chat.optLong("id")).put("message_id", id))
                        "הועתק ✅ (מזהה ${res.optLong("message_id")})" }
                } })
            },
            "🗑 מחק" to { bgTask {
                api(bot).callBool("deleteMessage", JSONObject()
                    .put("chat_id", chat.optLong("id")).put("message_id", id))
                val msgs = store.messages(bot.optLong("id"), chat.optLong("id"))
                    .filter { it.optLong("id") != id }
                store.saveMessages(bot.optLong("id"), chat.optLong("id"), msgs)
                ui.post { showChat(bot, chat) }; "נמחק" } }
        )
        if (m.optBoolean("outgoing") && m.optString("raw_text").isNotEmpty())
            items.add(1, "✏️ עריכה" to { editing = m; replyTo = null; showChat(bot, chat) })
        menu("פעולות הודעה", items)
    }

    private fun chatInfo(bot: JSONObject, chat: JSONObject) {
        bgTask {
            val api = api(bot)
            val full = api.callObj("getChat", JSONObject().put("chat_id", chat.optLong("id")))
            rememberChat(bot, full)
            val sb = StringBuilder()
            sb.append("${chatTitle(full)}\nסוג: ${full.optString("type")}\nמזהה: ${full.optLong("id")}\n")
            if (full.optString("username").isNotEmpty()) sb.append("@${full.optString("username")}\n")
            if (full.optString("description").isNotEmpty()) sb.append("תיאור: ${full.optString("description")}\n")
            if (full.optString("bio").isNotEmpty()) sb.append("ביו: ${full.optString("bio")}\n")
            try { sb.append("חברים: ${api.call("getChatMemberCount", JSONObject().put("chat_id", chat.optLong("id")))}\n") } catch (_: Exception) {}
            try {
                val admins = api.callArr("getChatAdministrators", JSONObject().put("chat_id", chat.optLong("id")))
                sb.append("מנהלים:\n")
                for (i in 0 until admins.length()) {
                    val a = admins.optJSONObject(i) ?: continue
                    sb.append("• ${userName(a.optJSONObject("user"))} (${a.optString("status")})\n")
                }
            } catch (_: Exception) {}
            ui.post {
                AlertDialog.Builder(this).setTitle("מידע על הצ'אט").setMessage(sb.toString())
                    .setPositiveButton("סגור", null).show()
            }
            null
        }
    }

    private fun chatActions(bot: JSONObject, chat: JSONObject) {
        val cid = chat.optLong("id")
        menu("פעולות צ'אט — ${chatTitle(chat)}", listOf(
            "ℹ️ מידע" to { chatInfo(bot, chat) },
            "✏️ שנה כותרת" to {
                val inp = input("כותרת חדשה")
                dialog("כותרת צ'אט", form(inp)) { bgTask {
                    api(bot).callBool("setChatTitle", JSONObject().put("chat_id", cid).put("title", inp.text.toString()))
                    "הכותרת שונתה ✅" } }
            },
            "📝 שנה תיאור" to {
                val inp = input("תיאור חדש", multi = true)
                dialog("תיאור צ'אט", form(inp)) { bgTask {
                    api(bot).callBool("setChatDescription", JSONObject().put("chat_id", cid).put("description", inp.text.toString()))
                    "התיאור שונה ✅" } }
            },
            "🔗 קישור הזמנה חדש" to { bgTask {
                val link = api(bot).call("exportChatInviteLink", JSONObject().put("chat_id", cid))
                ui.post { AlertDialog.Builder(this).setTitle("קישור הזמנה").setMessage(link.toString())
                    .setPositiveButton("סגור", null).show() }; null } },
            "🔇 השתק משתמש / 🔈 שחרר" to { restrictDialog(bot, chat, mute = true) },
            "🚫 חסום משתמש / ✅ שחרר חסימה" to { restrictDialog(bot, chat, mute = false) },
            "👑 קדם/הורד מנהל" to { promoteDialog(bot, chat) },
            "🙋 אשר/דחה בקשת הצטרפות" to { joinRequestDialog(bot, chat) },
            "📌 הסר את כל ההצמדות" to { bgTask {
                api(bot).callBool("unpinAllChatMessages", JSONObject().put("chat_id", cid)); "הוסרו" } },
            "🧹 נקה היסטוריה מקומית" to {
                store.saveMessages(bot.optLong("id"), cid, emptyList()); showChat(bot, chat) },
            "🚪 עזוב את הצ'אט" to {
                menu("הבוט יעזוב את הצ'אט?", listOf("כן, עזוב" to { bgTask {
                    api(bot).callBool("leaveChat", JSONObject().put("chat_id", cid))
                    ui.post { showChats(bot) }; "הבוט עזב" } }))
            },
            "🗑 הסר מהרשימה (מקומי)" to {
                store.saveChats(bot.optLong("id"),
                    store.chats(bot.optLong("id")).filter { it.optLong("id") != cid })
                showChats(bot)
            }
        ))
    }

    private fun restrictDialog(bot: JSONObject, chat: JSONObject, mute: Boolean) {
        val uid = input("מזהה משתמש (user_id)", type = InputType.TYPE_CLASS_NUMBER)
        dialog(if (mute) "השתקה / שחרור" else "חסימה / שחרור", form(uid), "בצע") {
            val id = uid.text.toString().toLongOrNull() ?: return@dialog
            menu("מה לעשות?", listOf(
                (if (mute) "🔇 השתק" else "🚫 חסום") to { bgTask {
                    if (mute) api(bot).callBool("restrictChatMember", JSONObject()
                        .put("chat_id", chat.optLong("id")).put("user_id", id)
                        .put("permissions", JSONObject().put("can_send_messages", false)))
                    else api(bot).callBool("banChatMember", JSONObject()
                        .put("chat_id", chat.optLong("id")).put("user_id", id))
                    "בוצע ✅" } },
                (if (mute) "🔈 שחרר השתקה" else "✅ שחרר חסימה") to { bgTask {
                    if (mute) api(bot).callBool("restrictChatMember", JSONObject()
                        .put("chat_id", chat.optLong("id")).put("user_id", id)
                        .put("permissions", JSONObject().put("can_send_messages", true)
                            .put("can_send_media_messages", true).put("can_send_other_messages", true)))
                    else api(bot).callBool("unbanChatMember", JSONObject()
                        .put("chat_id", chat.optLong("id")).put("user_id", id).put("only_if_banned", true))
                    "שוחרר ✅" } }
            ))
        }
    }

    private fun promoteDialog(bot: JSONObject, chat: JSONObject) {
        val uid = input("מזהה משתמש", type = InputType.TYPE_CLASS_NUMBER)
        dialog("ניהול מנהל", form(uid), "המשך") {
            val id = uid.text.toString().toLongOrNull() ?: return@dialog
            menu("פעולה", listOf(
                "👑 קדם למנהל (הרשאות מלאות)" to { bgTask {
                    api(bot).callBool("promoteChatMember", JSONObject()
                        .put("chat_id", chat.optLong("id")).put("user_id", id)
                        .put("can_manage_chat", true).put("can_delete_messages", true)
                        .put("can_pin_messages", true).put("can_invite_users", true)
                        .put("can_restrict_members", true).put("can_change_info", true))
                    "קודם ✅" } },
                "⬇️ הורד מניהול" to { bgTask {
                    api(bot).callBool("promoteChatMember", JSONObject()
                        .put("chat_id", chat.optLong("id")).put("user_id", id)
                        .put("can_manage_chat", false).put("can_delete_messages", false)
                        .put("can_pin_messages", false).put("can_invite_users", false)
                        .put("can_restrict_members", false).put("can_change_info", false))
                    "הורד ✅" } },
                "🏷 כותרת מנהל מותאמת" to {
                    val t = input("כותרת")
                    dialog("כותרת מנהל", form(t)) { bgTask {
                        api(bot).callBool("setChatAdministratorCustomTitle", JSONObject()
                            .put("chat_id", chat.optLong("id")).put("user_id", id)
                            .put("custom_title", t.text.toString())); "נקבעה ✅" } }
                }
            ))
        }
    }

    private fun joinRequestDialog(bot: JSONObject, chat: JSONObject) {
        val uid = input("מזהה משתמש שביקש להצטרף", type = InputType.TYPE_CLASS_NUMBER)
        dialog("בקשת הצטרפות", form(uid), "המשך") {
            val id = uid.text.toString().toLongOrNull() ?: return@dialog
            menu("החלטה", listOf(
                "✅ אשר" to { bgTask { api(bot).callBool("approveChatJoinRequest", JSONObject()
                    .put("chat_id", chat.optLong("id")).put("user_id", id)); "אושר ✅" } },
                "❌ דחה" to { bgTask { api(bot).callBool("declineChatJoinRequest", JSONObject()
                    .put("chat_id", chat.optLong("id")).put("user_id", id)); "נדחה" } }
            ))
        }
    }

    // ---------- compose extras ----------
    private fun pollDialog(bot: JSONObject, chat: JSONObject) {
        val q = input("שאלת הסקר")
        val opts = input("אפשרויות, אחת בכל שורה", multi = true)
        val anon = CheckBox(this).apply { text = "אנונימי"; isChecked = true }
        val multi = CheckBox(this).apply { text = "בחירה מרובה" }
        val quiz = CheckBox(this).apply { text = "חידון (האפשרות הראשונה נכונה)" }
        dialog("סקר חדש", form(q, opts, anon, multi, quiz), "שלח סקר") {
            val options = opts.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (options.size < 2) { toast("צריך לפחות שתי אפשרויות"); return@dialog }
            bgTask {
                val p = JSONObject().put("chat_id", chat.optLong("id"))
                    .put("question", q.text.toString())
                    .put("options", JSONArray(options.map { JSONObject().put("text", it) }))
                    .put("is_anonymous", anon.isChecked)
                    .put("allows_multiple_answers", multi.isChecked)
                if (quiz.isChecked) p.put("type", "quiz").put("correct_option_id", 0)
                val res = api(bot).callObj("sendPoll", p)
                saveMessage(bot, res, outgoing = true)
                ui.post { showChat(bot, chat) }; null
            }
        }
    }

    private fun diceMenu(bot: JSONObject, chat: JSONObject) {
        menu("שלח", listOf("🎲", "🎯", "🏀", "⚽", "🎳", "🎰").map { e ->
            e to { bgTask {
                val res = api(bot).callObj("sendDice", JSONObject()
                    .put("chat_id", chat.optLong("id")).put("emoji", e))
                saveMessage(bot, res, outgoing = true); ui.post { showChat(bot, chat) }; null } }
        })
    }

    private fun locationDialog(bot: JSONObject, chat: JSONObject) {
        val lat = input("קו רוחב, למשל 31.7767", type = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED)
        val lon = input("קו אורך, למשל 35.2345", type = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED)
        dialog("שליחת מיקום", form(lat, lon), "שלח") {
            bgTask {
                val res = api(bot).callObj("sendLocation", JSONObject()
                    .put("chat_id", chat.optLong("id"))
                    .put("latitude", lat.text.toString().toDoubleOrNull() ?: 0.0)
                    .put("longitude", lon.text.toString().toDoubleOrNull() ?: 0.0))
                saveMessage(bot, res, outgoing = true); ui.post { showChat(bot, chat) }; null
            }
        }
    }

    private fun contactDialog(bot: JSONObject, chat: JSONObject) {
        val phone = input("מספר טלפון", type = InputType.TYPE_CLASS_PHONE)
        val name = input("שם פרטי")
        dialog("שליחת איש קשר", form(phone, name), "שלח") {
            bgTask {
                val res = api(bot).callObj("sendContact", JSONObject()
                    .put("chat_id", chat.optLong("id"))
                    .put("phone_number", phone.text.toString()).put("first_name", name.text.toString()))
                saveMessage(bot, res, outgoing = true); ui.post { showChat(bot, chat) }; null
            }
        }
    }

    private fun stickerDialog(bot: JSONObject, chat: JSONObject) {
        val fid = input("file_id של מדבקה")
        dialog("שליחת מדבקה", form(fid), "שלח") {
            bgTask {
                val res = api(bot).callObj("sendSticker", JSONObject()
                    .put("chat_id", chat.optLong("id")).put("sticker", fid.text.toString().trim()))
                saveMessage(bot, res, outgoing = true); ui.post { showChat(bot, chat) }; null
            }
        }
    }

    private fun inlineDialog(bot: JSONObject, chat: JSONObject, textIn: EditText) {
        val spec = input("כפתור בכל שורה: טקסט | קישור או טקסט | callback:נתונים", multi = true)
        dialog("כפתורי Inline", form(spec), "שלח עם ההודעה") {
            val rows = JSONArray()
            spec.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                val parts = line.split("|").map { it.trim() }
                val b = JSONObject().put("text", parts[0])
                val target = parts.getOrNull(1) ?: ""
                if (target.startsWith("callback:")) b.put("callback_data", target.removePrefix("callback:"))
                else if (target.isNotEmpty()) b.put("url", target)
                else b.put("callback_data", parts[0])
                rows.put(JSONArray().put(b))
            }
            if (textIn.text.isBlank()) textIn.setText("בחר:")
            sendText(bot, chat, textIn, JSONObject().put("reply_markup",
                JSONObject().put("inline_keyboard", rows)))
        }
    }

    private fun replyKeyboardDialog(bot: JSONObject, chat: JSONObject, textIn: EditText) {
        val spec = input("כפתור בכל שורה", multi = true)
        dialog("מקלדת תשובה", form(spec), "שלח") {
            val rows = JSONArray()
            spec.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
                .forEach { rows.put(JSONArray().put(JSONObject().put("text", it))) }
            if (textIn.text.isBlank()) textIn.setText("בחר מהמקלדת:")
            sendText(bot, chat, textIn, JSONObject().put("reply_markup", JSONObject()
                .put("keyboard", rows).put("resize_keyboard", true).put("one_time_keyboard", true)))
        }
    }

    // ---------- bot management ----------
    private fun botActions(bot: JSONObject) {
        menu("ניהול @${bot.optString("username")}", listOf(
            "ℹ️ מידע על הבוט" to { bgTask {
                val me = api(bot).callObj("getMe")
                ui.post { AlertDialog.Builder(this).setTitle("הבוט")
                    .setMessage("${me.optString("first_name")}\n@${me.optString("username")}\nמזהה: ${me.optLong("id")}\n" +
                        "יכול להצטרף לקבוצות: ${me.optBoolean("can_join_groups")}\n" +
                        "קורא כל הודעות קבוצה: ${me.optBoolean("can_read_all_group_messages")}\n" +
                        "Inline: ${me.optBoolean("supports_inline_queries")}")
                    .setPositiveButton("סגור", null).show() }; null } },
            "✏️ שם הבוט" to { textSetting(bot, "setMyName", "name", "שם חדש") },
            "📝 תיאור הבוט" to { textSetting(bot, "setMyDescription", "description", "תיאור") },
            "📝 תיאור קצר" to { textSetting(bot, "setMyShortDescription", "short_description", "תיאור קצר") },
            "⌨️ פקודות (תפריט /)" to { commandsDialog(bot) },
            "🪝 Webhook: מידע" to { bgTask {
                val info = api(bot).callObj("getWebhookInfo")
                ui.post { AlertDialog.Builder(this).setTitle("Webhook")
                    .setMessage(info.toString(2)).setPositiveButton("סגור", null).show() }; null } },
            "🪝 Webhook: קביעה" to {
                val url = input("https://…")
                dialog("קביעת Webhook (יעצור משיכת עדכונים כאן)", form(url), "קבע") { bgTask {
                    api(bot).callBool("setWebhook", JSONObject().put("url", url.text.toString().trim()))
                    "ה־Webhook נקבע" } }
            },
            "🪝 Webhook: מחיקה (חזרה ל־polling)" to { bgTask {
                api(bot).callBool("deleteWebhook", JSONObject().put("drop_pending_updates", false))
                "נמחק, ה־polling חוזר לעבוד ✅" } },
            "📥 משוך עדכונים ממתינים עכשיו" to { toast("האפליקציה מושכת עדכונים ברקע כל הזמן") },
            "🗑 מחק בוט מהאפליקציה" to {
                store.removeBot(bot.optLong("id")); showBots() }
        ))
    }

    private fun textSetting(bot: JSONObject, method: String, field: String, hint: String) {
        val inp = input(hint, multi = true)
        dialog(hint, form(inp), "שמור") { bgTask {
            api(bot).callBool(method, JSONObject().put(field, inp.text.toString())); "נשמר ✅" } }
    }

    private fun commandsDialog(bot: JSONObject) {
        bgTask {
            val current = try { api(bot).callArr("getMyCommands") } catch (_: Exception) { JSONArray() }
            val sb = StringBuilder()
            for (i in 0 until current.length()) {
                val c = current.optJSONObject(i) ?: continue
                sb.append("${c.optString("command")} - ${c.optString("description")}\n")
            }
            ui.post {
                val inp = input("פקודה בכל שורה: start - התחלה", multi = true)
                inp.setText(sb.toString().trim())
                dialog("פקודות הבוט", form(inp), "שמור") {
                    val cmds = JSONArray()
                    inp.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                        val p = line.split("-", limit = 2).map { it.trim() }
                        cmds.put(JSONObject().put("command", p[0].removePrefix("/"))
                            .put("description", p.getOrNull(1) ?: p[0]))
                    }
                    bgTask {
                        if (cmds.length() == 0) api(bot).callBool("deleteMyCommands")
                        else api(bot).callBool("setMyCommands", JSONObject().put("commands", cmds))
                        "הפקודות נשמרו ✅"
                    }
                }
            }
            null
        }
    }
}
