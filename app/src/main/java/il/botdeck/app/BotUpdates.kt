package il.botdeck.app

import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

internal fun retrySeconds(failures: Int, retryAfter: Int?) =
    maxOf(retryAfter ?: 0, (2 shl failures.coerceIn(0, 5)).coerceAtMost(60))

internal fun chatTitle(c: JSONObject): String =
    c.optString("title").ifEmpty {
        listOf(c.optString("first_name"), c.optString("last_name")).filter { it.isNotEmpty() }
            .joinToString(" ").ifEmpty { c.optString("username").ifEmpty { "צ'אט ${c.optLong("id")}" } }
    }
internal fun userName(u: JSONObject?): String {
    if (u == null) return ""
    return listOf(u.optString("first_name"), u.optString("last_name")).filter { it.isNotEmpty() }
        .joinToString(" ").ifEmpty { u.optString("username") }
}

/** Process-scoped. No Activity, View or dialog may be retained by a polling thread. */
internal class BotUpdates(
    private val store: Store,
    private val client: (String) -> TelegramApi,
    private val changed: (Long, Long, Boolean) -> Unit,
    private val toast: (String) -> Unit
) {
    private val polling = mutableSetOf<Pair<Long, String>>()

    fun api(bot: JSONObject): TelegramApi {
        val token = bot.optString("token")
        if (token.isBlank()) throw ApiException("הטוקן לא זמין. חבר את הבוט מחדש דרך מסך הבוטים.")
        if (!store.isCurrent(bot)) throw ApiException("חיבור הבוט השתנה. יש לפתוח את הבוט מחדש.")
        return client(token)
    }
    // ---------- polling ----------
    fun startPolling(bot: JSONObject) {
        val botId = bot.optLong("id")
        val revision = bot.optString("credential_revision")
        if (bot.optString("token").isBlank() || revision.isBlank()) return
        val pollKey = botId to revision
        synchronized(polling) { if (!polling.add(pollKey)) return }
        thread(name = "BotDeck polling") {
            try {
                poll(bot, api(bot))
            } catch (_: ApiException) {
                // The bot may have been removed before this thread started.
            } finally {
                synchronized(polling) { polling.remove(pollKey) }
            }
        }
    }

    private fun poll(bot: JSONObject, client: TelegramApi) {
        val botId = bot.getLong("id")
        var failures = 0
        var warned = false
        while (store.isCurrent(bot)) {
            try {
                val params = JSONObject()
                    .put("offset", store.offset(botId) + 1)
                    .put("timeout", 25)
                    .put("allowed_updates", JSONArray(listOf(
                        "message", "edited_message", "channel_post", "edited_channel_post",
                        "callback_query", "inline_query", "my_chat_member", "chat_join_request", "poll_answer")))
                val updates = client.callArr("getUpdates", params)
                for (i in 0 until updates.length()) {
                    val u = updates.getJSONObject(i)
                    val id = u.getLong("update_id")
                    if (!store.isCurrent(bot)) return
                    if (id <= store.offset(botId)) continue
                    try {
                        handleUpdate(bot, u)
                    } catch (e: ApiException) {
                        // A failed callback acknowledgement must not replay the local event.
                        store.advanceOffset(bot, id)
                        throw e
                    }
                    store.advanceOffset(bot, id)
                }
                failures = 0
                warned = false
            } catch (e: Exception) {
                if (!store.isCurrent(bot)) return
                val error = e as? ApiException
                if (!warned && error?.code in listOf(401, 404, 409)) {
                    val reason = when {
                        error?.message.orEmpty().contains("webhook", true) -> "יש Webhook פעיל. אפשר להסיר אותו בניהול הבוט."
                        error?.code == 409 -> "תהליך אחר מושך עדכונים מהבוט."
                        else -> "הטוקן נדחה. יש לחבר את הבוט מחדש."
                    }
                    toast("@${bot.optString("username")} · $reason")
                    warned = true
                }
                val seconds = retrySeconds(failures++, error?.retryAfter)
                // Stop retaining a removed credential during long rate limits.
                repeat(seconds) {
                    if (!store.isCurrent(bot)) return
                    Thread.sleep(1000)
                }
            }
        }
    }

    fun rememberChat(bot: JSONObject, chat: JSONObject?) = synchronized(store) {
        if (chat == null || chat.optLong("id") == 0L || !store.isCurrent(bot)) return@synchronized
        val botId = bot.optLong("id")
        val chats = store.chats(botId)
        val idx = chats.indexOfFirst { it.optLong("id") == chat.optLong("id") }
        val merged = if (idx >= 0) chats[idx] else JSONObject()
        chatSummary(chat).let { summary -> summary.keys().forEach { merged.put(it, summary.opt(it)) } }
        merged.put("last_seen", System.currentTimeMillis() / 1000)
        if (idx >= 0) chats[idx] = merged else chats.add(merged)
        store.saveChats(botId, chats.sortedByDescending { it.optLong("last_seen") })
    }

    fun saveMessage(bot: JSONObject, msg: JSONObject, outgoing: Boolean = false) = synchronized(store) {
        if (!store.isCurrent(bot)) return@synchronized
        val chat = msg.optJSONObject("chat") ?: return@synchronized
        rememberChat(bot, chat)
        val botId = bot.optLong("id"); val chatId = chat.optLong("id")
        val msgs = store.messages(botId, chatId)
        val rec = JSONObject()
            .put("id", msg.optLong("message_id"))
            .put("from", userName(msg.optJSONObject("from")).ifEmpty { chatTitle(chat) })
            .put("from_id", msg.optJSONObject("from")?.optLong("id") ?: 0)
            .put("date", msg.optLong("date"))
            .put("outgoing", outgoing || msg.optJSONObject("from")?.optLong("id") == botId)
            .put("dice", msg.has("dice"))
            .put("send_kind", when {
                msg.has("animation") -> SendKind.OTHER // Telegram also supplies document for animations.
                msg.has("photo") -> SendKind.PHOTO; msg.has("document") -> SendKind.DOCUMENT
                msg.has("video_note") -> SendKind.VIDEO_NOTE
                msg.has("video") -> SendKind.VIDEO
                msg.has("audio") -> SendKind.AUDIO; msg.has("voice") -> SendKind.VOICE
                msg.has("poll") -> SendKind.POLL
                listOf("sticker", "game", "dice").any { msg.has(it) } -> SendKind.OTHER
                else -> SendKind.TEXT
            }.name)
            .put("service", serviceFields.any { msg.has(it) })
            .put("protected", msg.optBoolean("has_protected_content"))
            .put("undeletable", listOf("supergroup_chat_created", "channel_chat_created", "forum_topic_created").any { msg.has(it) })
            .put("text", describeMessage(msg))
            .put("raw_text", msg.optString("text"))
            .put("reply_to", msg.optJSONObject("reply_to_message")?.optLong("message_id") ?: 0)
        val idx = msgs.indexOfFirst { it.optLong("id") == rec.optLong("id") && it.optLong("id") != 0L }
        if (idx >= 0) {
            if (msgs[idx].optBoolean("outgoing")) rec.put("outgoing", true)
            msgs[idx] = rec
        } else msgs.add(rec)
        store.saveMessages(botId, chatId, msgs)
        changed(botId, chatId, false)
    }

    private val serviceFields = setOf("new_chat_members", "left_chat_member", "new_chat_title", "new_chat_photo",
        "delete_chat_photo", "group_chat_created", "supergroup_chat_created", "channel_chat_created",
        "forum_topic_created", "forum_topic_edited", "forum_topic_closed", "forum_topic_reopened",
        "pinned_message", "message_auto_delete_timer_changed", "migrate_to_chat_id", "migrate_from_chat_id")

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
        kinds.forEach { (k, label) -> if (m.has(k) && !(k == "document" && m.has("animation"))) parts.add(label) }
        return parts.filter { it.isNotBlank() }.joinToString("\n").ifEmpty { "(הודעה)" }
    }

    private fun handleUpdate(bot: JSONObject, u: JSONObject) {
        when {
            u.has("message") -> saveMessage(bot, u.optJSONObject("message") ?: return)
            u.has("edited_message") -> saveMessage(bot, u.optJSONObject("edited_message") ?: return)
            u.has("channel_post") -> saveMessage(bot, u.optJSONObject("channel_post") ?: return)
            u.has("edited_channel_post") -> saveMessage(bot, u.optJSONObject("edited_channel_post") ?: return)
            u.has("my_chat_member") -> {
                val cm = (u.optJSONObject("my_chat_member") ?: return)
                val updatedChat = cm.optJSONObject("chat") ?: return
                if (updatedChat.optString("type") == "private") {
                    val status = cm.optJSONObject("new_chat_member")?.optString("status")
                    updatedChat.put("bot_blocked", status in setOf("left", "kicked"))
                }
                rememberChat(bot, updatedChat)
                changed(bot.getLong("id"), updatedChat.getLong("id"), true)
            }
            u.has("callback_query") -> {
                val cq = (u.optJSONObject("callback_query") ?: return)
                val msg = cq.optJSONObject("message")
                if (msg != null) {
                    val fake = JSONObject().put("chat", msg.optJSONObject("chat"))
                        .put("date", System.currentTimeMillis() / 1000)
                        .put("text", "🔘 ${userName(cq.optJSONObject("from"))} לחץ: ${cq.optString("data")}")
                        .put("message_id", 0)
                    saveMessage(bot, fake)
                }
                // אישור אוטומטי כדי שהכפתור לא יסתובב
                try { api(bot).callBool("answerCallbackQuery", JSONObject().put("callback_query_id", cq.optString("id"))) }
                catch (e: ApiException) { if (e.retryAfter != null) throw e }
            }
            u.has("chat_join_request") -> {
                val r = (u.optJSONObject("chat_join_request") ?: return)
                val chat = r.optJSONObject("chat") ?: return
                val requester = r.optJSONObject("from") ?: return
                if (chat.optLong("id") == 0L || requester.optLong("id") <= 0) return
                rememberChat(bot, chat)
                val req = JSONObject().put("user_id", requester.optLong("id"))
                    .put("name", userName(requester)).put("username", requester.optString("username"))
                    .put("date", r.optLong("date"))
                store.addJoinRequest(bot, chat.optLong("id"), req)
                toast("בקשת הצטרפות חדשה לצ'אט ${chatTitle(chat)}")
                changed(bot.getLong("id"), chat.getLong("id"), false)
            }
            u.has("inline_query") -> {
                val q = (u.optJSONObject("inline_query") ?: return)
                try {
                    val results = JSONArray().put(JSONObject()
                        .put("type", "article").put("id", "1")
                        .put("title", "שליחת הטקסט")
                        .put("input_message_content", JSONObject().put("message_text", q.optString("query").ifEmpty { "שלום!" })))
                    api(bot).callBool("answerInlineQuery", JSONObject()
                        .put("inline_query_id", q.optString("id")).put("results", results).put("cache_time", 0).put("is_personal", true))
                } catch (e: ApiException) { if (e.retryAfter != null) throw e }
            }
            u.has("poll_answer") -> {
                val p = (u.optJSONObject("poll_answer") ?: return)
                toast("📊 ${userName(p.optJSONObject("user"))} הצביע בסקר")
            }
        }
    }
}
