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
    private val toast: (String) -> Unit,
    private val statusChanged: (String, PollStatus) -> Unit = { _, _ -> }
) {
    private val polling = mutableSetOf<Pair<Long, String>>()

    private val states = java.util.concurrent.ConcurrentHashMap<String, PollStatus>()

    fun status(revision: String) = states[revision] ?: PollStatus(Connection.CONNECTING)

    private fun report(bot: JSONObject, status: PollStatus) {
        val key = bot.getString("credential_revision")
        if (store.isCurrent(bot) && states.put(key, status) != status) statusChanged(key, status)
    }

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
                states.remove(revision)
                synchronized(polling) { polling.remove(pollKey) }
            }
        }
    }

    private fun poll(bot: JSONObject, client: TelegramApi) {
        var failures = 0
        while (store.isCurrent(bot)) {
            try {
                pollOnce(bot, client)
                failures = 0
                report(bot, PollStatus(Connection.ONLINE))
            } catch (e: Exception) {
                if (!store.isCurrent(bot)) return
                val status = pollFailure(e, failures++)
                report(bot, status)
                val seconds = status.retrySeconds
                // Stop retaining a removed credential during long rate limits.
                repeat(seconds) {
                    if (!store.isCurrent(bot)) return
                    Thread.sleep(1000)
                }
            }
        }
    }

    internal fun pollOnce(bot: JSONObject, client: TelegramApi = api(bot)) {
        // A high offset confirms and discards older updates before we see the response.
        // Use the same snapshot for the request and duplicate filtering, including a reset.
        val offset = store.nextOffset(bot)
        val params = JSONObject().put("timeout", 25)
            .put("allowed_updates", JSONArray(listOf(
                "message", "edited_message", "channel_post", "edited_channel_post",
                "callback_query", "inline_query", "my_chat_member", "chat_join_request", "poll_answer")))
        if (offset != null) params.put("offset", offset)
        val updates = client.callArr("getUpdates", params)
        var next = offset ?: 0L
        val batch = (0 until updates.length()).map { updates.getJSONObject(it) }.sortedBy { it.getLong("update_id") }
        for (update in batch) {
            if (!store.isCurrent(bot)) return
            val id = update.getLong("update_id")
            require(id in 0 until Long.MAX_VALUE)
            if (id < next) continue
            // Network work must not hold the store lock. A transient failure leaves the update pending.
            answerQuery(bot, update)
            var notify: (() -> Unit)? = null
            if (!store.recordUpdate(bot, id) { notify = handleUpdate(bot, update) }) return
            next = id + 1
            notify?.invoke()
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

    fun saveMessage(bot: JSONObject, msg: JSONObject, outgoing: Boolean = false, notify: Boolean = true, sentThread: Long = 0) = synchronized(store) {
        if (!store.isCurrent(bot)) return@synchronized
        val chat = msg.optJSONObject("chat") ?: return@synchronized
        val threadId = forumThread(msg).takeIf { it > 0 } ?: sentThread
        if (threadId > 0) chat.put("is_forum", true)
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
        rec.replySource(msg)
        if (rec.optBoolean("outgoing")) {
            // Retain only ranges and IDs for editing, never the full user object from an entity.
            val links = mentionLinks(rec.optString("raw_text"), msg.optJSONArray("entities"))
            if (links.isNotEmpty()) rec.put("mention_links", JSONArray(links.map { it.entity() }))
        } else if (chat.optString("type") in setOf("group", "supergroup")) {
            val sender = msg.optJSONObject("from")
            if (msg.has("sender_chat") || sender?.optBoolean("is_bot") == true) rec.put("non_user_sender", true)
            else if (!rec.optBoolean("protected") && !rec.optBoolean("service")) {
                sender?.optString("username")?.takeIf { it.isNotBlank() }?.let { rec.put("from_username", it) }
            }
        }
        if (threadId > 0) {
            rec.put("thread", threadId)
            val name = msg.optJSONObject("forum_topic_created")?.optString("name")
                ?: msg.optJSONObject("forum_topic_edited")?.optString("name")
            if (!name.isNullOrBlank()) rec.put("topic_name", name).put("text", "נושא: $name")
        }
        if (!rec.optBoolean("outgoing")) incomingMedia(msg)?.let { rec.put("media", it) }
        val id = rec.optLong("id")
        val idx = if (id > 0) msgs.indexOfFirst { it.optLong("id") == id } else -1
        if (idx >= 0) {
            val original = msgs[idx]
            // Edits replace the original row. Neither edit_date nor receipt time
            // changes its position, including an edit missing its topic or date.
            if (original.optBoolean("outgoing")) rec.put("outgoing", true)
            if (original.optLong("date") > 0) rec.put("date", original.getLong("date"))
            if (original.optLong("thread") > 0) rec.put("thread", original.getLong("thread"))
            if (rec.optLong("date") <= 0) {
                for (key in listOf("saved_at", "retention_start")) {
                    if (original.has(key)) rec.put(key, original.getLong(key))
                }
            }
            msgs[idx] = rec
        } else {
            if (rec.optLong("date") <= 0) rec.put("saved_at", store.receivedAt())
            msgs.add(rec)
        }
        store.saveMessages(botId, chatId, msgs)
        if (notify) changed(botId, chatId, false)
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
            "animation" to "🎞 הנפשה", "video_note" to "⭕ וידאו עגול",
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

    private fun answerQuery(bot: JSONObject, u: JSONObject) {
        try {
            u.optJSONObject("callback_query")?.let { query ->
                api(bot).callBool("answerCallbackQuery", JSONObject().put("callback_query_id", query.getString("id")))
            }
            u.optJSONObject("inline_query")?.let { query ->
                val result = JSONObject().put("type", "article").put("id", "1")
                    .put("title", "שליחת הטקסט")
                    .put("input_message_content", JSONObject().put("message_text", query.optString("query").ifEmpty { "שלום!" }))
                api(bot).callBool("answerInlineQuery", JSONObject()
                    .put("inline_query_id", query.getString("id")).put("results", JSONArray().put(result))
                    .put("cache_time", 0).put("is_personal", true))
            }
        } catch (e: ApiException) {
            // Expired queries cannot be answered again. Still keep the local callback event.
            if (e.code != 400 || e.retryAfter != null) throw e
        }
    }

    /** Stage local changes, returning only the UI work to dispatch after commit. */
    private fun handleUpdate(bot: JSONObject, u: JSONObject): (() -> Unit)? {
        val botId = bot.getLong("id")
        fun message(msg: JSONObject): () -> Unit {
            val chatId = msg.getJSONObject("chat").getLong("id")
            require(chatId != 0L)
            saveMessage(bot, msg, notify = false)
            return { changed(botId, chatId, false) }
        }
        for (field in listOf("message", "edited_message", "channel_post", "edited_channel_post")) {
            if (u.has(field)) return message(u.getJSONObject(field))
        }
        when {
            u.has("my_chat_member") -> {
                val cm = u.getJSONObject("my_chat_member")
                val chat = cm.getJSONObject("chat")
                val chatId = chat.getLong("id")
                if (chat.optString("type") == "private") {
                    val status = cm.getJSONObject("new_chat_member").getString("status")
                    chat.put("bot_blocked", status in setOf("left", "kicked"))
                }
                rememberChat(bot, chat)
                return { changed(botId, chatId, true) }
            }
            u.has("callback_query") -> {
                val cq = u.getJSONObject("callback_query")
                val msg = cq.optJSONObject("message") ?: return null
                return message(JSONObject().put("chat", msg.getJSONObject("chat"))
                    .put("is_topic_message", msg.optBoolean("is_topic_message")).withThread(forumThread(msg))
                    .put("date", System.currentTimeMillis() / 1000)
                    .put("text", "🔘 ${userName(cq.optJSONObject("from"))} לחץ: ${cq.optString("data")}")
                    .put("message_id", 0))
            }
            u.has("chat_join_request") -> {
                val r = u.getJSONObject("chat_join_request")
                val chat = r.getJSONObject("chat")
                val requester = r.getJSONObject("from")
                val chatId = chat.getLong("id")
                require(chatId != 0L && requester.getLong("id") > 0)
                rememberChat(bot, chat)
                val req = JSONObject().put("user_id", requester.getLong("id"))
                    .put("name", userName(requester)).put("username", requester.optString("username"))
                    .put("date", r.getLong("date"))
                store.addJoinRequest(bot, chatId, req)
                return {
                    toast("בקשת הצטרפות חדשה לצ'אט ${chatTitle(chat)}")
                    changed(botId, chatId, false)
                }
            }
            u.has("poll_answer") -> {
                val p = u.getJSONObject("poll_answer")
                return { toast("📊 ${userName(p.optJSONObject("user"))} הצביע בסקר") }
            }
            else -> return null
        }
    }
}
