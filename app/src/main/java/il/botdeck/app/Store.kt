package il.botdeck.app

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val chatFields = listOf("id", "type", "title", "first_name", "last_name", "username", "bot_blocked", "last_seen", "is_forum")

/** Never cache ChatFullInfo, which can include an invite link, bio, location and pinned message. */
internal fun chatSummary(chat: JSONObject): JSONObject = JSONObject().apply {
    chatFields.forEach { key -> if (!chat.isNull(key)) put(key, chat.get(key)) }
}

// A chat is one timeline, including all its forum topics. Sorting is stable: local
// events without a Telegram ID follow numbered messages in the same second.
private fun JSONObject.messageTime(): Long = optLong("date").takeIf { it > 0 }
    ?: optLong("saved_at").coerceAtLeast(0L)

private val chronological = Comparator<JSONObject> { a, b ->
    val byTime = a.messageTime().compareTo(b.messageTime())
    if (byTime != 0) byTime else {
        val left = a.optLong("id")
        val right = b.optLong("id")
        when {
            left > 0 && right > 0 -> left.compareTo(right)
            left > 0 -> -1
            right > 0 -> 1
            else -> 0
        }
    }
}

internal fun orderedHistory(rows: List<JSONObject>): List<JSONObject> {
    // Avoid allocating a sorted copy for a normal read or an in-order append.
    for (i in 1 until rows.size) {
        if (chronological.compare(rows[i - 1], rows[i]) > 0) return rows.sortedWith(chronological)
    }
    return rows
}

/** Local bot identities, encrypted credentials, discovered chats, messages and join requests. */
class Store internal constructor(
    ctx: Context,
    private val tokenCipher: BotTokenCipher = GcmBotTokenCipher(),
    private val clock: () -> PollTime = { PollTime(System.currentTimeMillis(), SystemClock.elapsedRealtime()) },
    retryCipherFactory: (String) -> BotTokenCipher = ::retryCipher,
    private val persistUpdate: (SharedPreferences.Editor) -> Boolean = { it.commit() }
) {
    private val prefs = ctx.getSharedPreferences("botdeck", Context.MODE_PRIVATE)
    internal val retryLedger by lazy { RetryLedger(ctx, retryCipherFactory) }

    // Serialize retirement with claiming a send. A delayed response can only
    // remove its own fingerprint and can never restore a retired revision.
    internal fun claimSend(botId: Long, scope: SendScope, message: SubmittedMessage, confirmed: Boolean) =
        synchronized(this) {
            if (!isCurrentCredential(botId, scope.credential)) throw ApiException("חיבור הבוט השתנה")
            if (message.isUpload) requireUploadChat(botId, scope)
            retryLedger.claim(scope, message, confirmed)
        }

    init {
        // Compact legacy chat records once, without rewriting a malformed list as an empty one.
        if (!prefs.getBoolean("compact_chats_v1", false)) {
            val editor = prefs.edit()
            prefs.all.forEach { (key, value) ->
                if (key.startsWith("chats_") && value is String) {
                    val chats = try { JSONArray(value) } catch (_: Exception) { return@forEach }
                    val compact = JSONArray()
                    for (i in 0 until chats.length()) {
                        compact.put(chatSummary(chats.optJSONObject(i) ?: return@forEach))
                    }
                    editor.putString(key, compact.toString())
                }
            }
            editor.putBoolean("compact_chats_v1", true).apply()
        }
    }

    /** Migrate atomically: if encryption fails no stored records are discarded or edited. */
    @Synchronized fun migrateLegacyTokens(): Boolean {
        val records = readList("bots")
        if (records.none { it.has("token") }) return true
        return try {
            records.forEach { record ->
                if (record.has("token")) {
                    val previous = record.optString("token")
                    if (previous.isNotBlank()) record.put("token_box", tokenCipher.encrypt(record.getLong("id"), previous))
                    record.put("credential_revision", UUID.randomUUID().toString())
                    record.remove("token")
                }
            }
            prefs.edit().putString("bots", JSONArray(records).toString()).commit()
        } catch (_: Exception) { false }
    }

    @Synchronized fun bots(): MutableList<JSONObject> = readList("bots").onEach(::unlock)

    @Synchronized fun credentialRevision(id: Long): String? =
        readList("bots").firstOrNull { it.optLong("id") == id }?.optString("credential_revision")

    @Synchronized fun currentBot(id: Long, revision: String): JSONObject? =
        readList("bots").firstOrNull { revision.isNotBlank() && it.optLong("id") == id &&
            it.optString("credential_revision") == revision }?.also(::unlock)

    private fun unlock(bot: JSONObject) {
        // Callers may use a plaintext token in memory, but never receive the encrypted box to save back.
        val box = bot.optString("token_box")
        bot.remove("token"); bot.remove("token_box")
        val clear = try {
            if (box.isBlank()) null else tokenCipher.decrypt(bot.getLong("id"), box)
        } catch (_: Exception) { null }
        if (clear.isNullOrBlank()) bot.put("credentials_unavailable", true) else bot.put("token", clear)
    }

    @Synchronized fun saveBot(me: JSONObject, token: String): JSONObject {
        val botId = me.getLong("id")
        val previous = credentialRevision(botId)
        val fresh = JSONObject().put("id", botId).put("username", me.optString("username"))
            .put("name", me.optString("first_name")).put("credential_revision", UUID.randomUUID().toString())
        val records = readList("bots").filter { it.optLong("id") != botId } + JSONObject(fresh.toString()).put(
            "token_box", tokenCipher.encrypt(botId, token))
        check(prefs.edit().putString("bots", JSONArray(records).toString()).commit()) { "לא ניתן לשמור את הבוט" }
        previous?.let { runCatching { retryLedger.forget(it) } }
        return fresh.put("token", token)
    }

    @Synchronized fun isCurrentCredential(botId: Long, revision: String) = revision.isNotEmpty() &&
        readList("bots").any { it.optLong("id") == botId && it.optString("credential_revision") == revision }

    fun isCurrent(bot: JSONObject) = isCurrentCredential(bot.optLong("id"), bot.optString("credential_revision"))

    @Synchronized internal fun requireUploadChat(botId: Long, scope: SendScope) {
        if (!isCurrentCredential(botId, scope.credential)) throw ApiException("חיבור הבוט השתנה")
        if (chats(botId).none { it.optLong("id") == scope.chat && !it.optBoolean("bot_blocked") })
            throw ApiException("השיחה הוסרה או שהבוט חסום")
    }

    @Synchronized fun hideChat(bot: JSONObject, chatId: Long) {
        if (!isCurrent(bot)) return
        val id = bot.getLong("id")
        saveChats(id, chats(id).filter { it.optLong("id") != chatId })
    }

    @Synchronized fun deleteMessage(bot: JSONObject, chatId: Long, messageId: Long) {
        if (!isCurrent(bot)) return
        val id = bot.getLong("id")
        saveMessages(id, chatId, messages(id, chatId).filter { it.optLong("id") != messageId })
    }

    @Synchronized fun chats(botId: Long): MutableList<JSONObject> = readList("chats_$botId")
    @Synchronized fun saveChats(botId: Long, list: List<JSONObject>) = writeList("chats_$botId", list)

    fun historyDays(botId: Long) = prefs.getInt("history_$botId", 0)

    internal fun receivedAt() = clock().wall / 1000

    private fun retained(list: List<JSONObject>, days: Int): List<JSONObject> {
        val ordered = orderedHistory(list)
        if (days == 0) return ordered.takeLast(500)
        val now = receivedAt()
        val cutoff = now - days * 86400L
        return ordered.filter { message ->
            // Start the retention age of undated legacy entries at opt-in, without
            // manufacturing a Telegram date or moving them ahead of known messages.
            val ageFrom = message.messageTime().takeIf { it > 0 }
                ?: message.optLong("retention_start").takeIf { it > 0 }
                ?: now.also { message.put("retention_start", it) }
            ageFrom > cutoff
        }.takeLast(500)
    }

    @Synchronized fun messages(botId: Long, chatId: Long): MutableList<JSONObject> =
        retained(readList("msgs_${botId}_$chatId"), historyDays(botId)).toMutableList()
    // Owned only by the current chat list. Weak identity checks avoid both hashing
    // the whole JSON string and retaining old histories after an edit or deletion.
    internal class ChatPreview(
        private val key: String, raw: String, private val days: Int,
        private val readAt: Long, message: JSONObject
    ) {
        private val source = java.lang.ref.WeakReference(raw)
        val date = message.optLong("date")
        val thread = message.optLong("thread")
        val outgoing = message.optBoolean("outgoing")
        val text = message.optString("text").take(256).replace('\n', ' ')
        private val timestamp = message.messageTime().takeIf { it > 0 } ?: message.optLong("retention_start")

        fun validFor(currentKey: String, raw: String, policy: Int, now: Long) =
            key == currentKey && source.get() === raw && days == policy &&
                (days == 0 || (now >= readAt && timestamp > now - days * 86400L))
    }

    @Synchronized internal fun chatPreview(botId: Long, chatId: Long, previous: ChatPreview?): ChatPreview? {
        val key = "msgs_${botId}_$chatId"
        val raw = prefs.getString(key, null) ?: return null
        val days = historyDays(botId)
        val now = if (days == 0) 0L else clock().wall / 1000
        if (previous != null && previous.validFor(key, raw, days, now)) return previous
        val last = retained(decodeList(raw), days).lastOrNull() ?: return null
        return ChatPreview(key, raw, days, now, last)
    }

    @Synchronized fun saveMessages(botId: Long, chatId: Long, list: List<JSONObject>) =
        writeList("msgs_${botId}_$chatId", retained(list, historyDays(botId)))

    @Synchronized fun setHistoryDays(bot: JSONObject, days: Int) {
        require(days == 0 || days == 7 || days == 30)
        check(isCurrent(bot))
        pruneHistory(bot.getLong("id"), days)
    }

    @Synchronized fun pruneExpired() {
        readList("bots").forEach { bot ->
            val id = bot.getLong("id")
            val days = historyDays(id)
            if (days > 0) pruneHistory(id, days)
        }
    }

    private fun pruneHistory(id: Long, days: Int) {
        val edit = prefs.edit().putInt("history_$id", days)
        // Include hidden chats. Never touch other bots, join requests or the polling cursor.
        prefs.all.forEach { (key, raw) ->
            if (key.startsWith("msgs_${id}_") && raw is String) {
                val array = JSONArray(raw)
                val messages = List(array.length()) { array.getJSONObject(it) }
                val oldDays = historyDays(id)
                val needsAge = days > 0 && messages.any { it.messageTime() == 0L && it.optLong("retention_start") <= 0L }
                val kept = retained(retained(messages, oldDays), days)
                if (kept.isEmpty()) edit.remove(key)
                else if (kept != messages || days != oldDays || needsAge)
                    edit.putString(key, JSONArray(kept).toString())
            }
        }
        if (!edit.commit()) throw ApiException("שמירת מדיניות ההיסטוריה נכשלה")
    }

    @Synchronized fun joinRequests(botId: Long, chatId: Long): List<JSONObject> = readList("joins_${botId}_$chatId")
    @Synchronized fun addJoinRequest(bot: JSONObject, chatId: Long, request: JSONObject) {
        if (!isCurrent(bot)) return
        val botId = bot.getLong("id")
        val key = "joins_${botId}_$chatId"
        val old = readList(key)
        val uid = request.optLong("user_id")
        if (uid <= 0 || old.any { it.optLong("user_id") == uid && it.optLong("date") > request.optLong("date") }) return
        val next = (old.filter { it.optLong("user_id") != uid } + request)
            .sortedByDescending { it.optLong("date") }.take(200)
        writeList(key, next)
    }
    @Synchronized fun removeJoinRequest(bot: JSONObject, chatId: Long, userId: Long, date: Long) {
        if (!isCurrent(bot)) return
        val botId = bot.getLong("id")
        val key = "joins_${botId}_$chatId"
        val next = readList(key).filter { it.optLong("user_id") != userId || it.optLong("date") != date }
        check(prefs.edit().putString(key, JSONArray(next).toString()).commit()) { "לא ניתן לעדכן את תור הבקשות" }
    }

    // Accessed only under the Store lock. One update and its cursor share one disk commit.
    private var staged: MutableMap<String, String>? = null

    @Synchronized internal fun nextOffset(bot: JSONObject): Long? {
        check(isCurrent(bot))
        val id = bot.getLong("id")
        if (!prefs.contains("offset_$id")) return null
        val last = prefs.getLong("offset_$id", -1)
        val handled = PollTime(prefs.getLong("offset_time_$id", 0), prefs.getLong("offset_elapsed_$id", -1))
        if (last in 0 until Long.MAX_VALUE && handled.freshAt(clock())) return last + 1

        // A later clock correction must not resurrect an expired or legacy cursor.
        check(clearCursor(id).commit())
        return null
    }

    private fun clearCursor(id: Long) = prefs.edit().remove("offset_$id")
        .remove("offset_time_$id").remove("offset_elapsed_$id")

    @Synchronized internal fun recordUpdate(bot: JSONObject, updateId: Long, handle: () -> Unit): Boolean {
        if (!isCurrent(bot)) return false
        val id = bot.getLong("id")
        val writes = mutableMapOf<String, String>()
        check(staged == null)
        staged = writes
        try {
            handle()
        } finally {
            staged = null
        }
        val now = clock()
        val edit = prefs.edit().putLong("offset_$id", updateId)
            .putLong("offset_time_$id", now.wall).putLong("offset_elapsed_$id", now.elapsed)
        // SharedPreferences publishes in-memory changes even if commit returns false.
        val undo = clearCursor(id)
        if (prefs.contains("offset_$id")) {
            undo.putLong("offset_$id", prefs.getLong("offset_$id", -1))
                .putLong("offset_time_$id", prefs.getLong("offset_time_$id", 0))
                .putLong("offset_elapsed_$id", prefs.getLong("offset_elapsed_$id", -1))
        }
        writes.forEach { (key, value) ->
            undo.putString(key, prefs.getString(key, null))
            edit.putString(key, value)
        }
        try {
            check(persistUpdate(edit)) { "לא ניתן לשמור את העדכון" }
        } catch (e: Exception) {
            undo.apply()
            throw e
        }
        return true
    }

    @Synchronized fun removeBot(botId: Long) {
        val previous = credentialRevision(botId)
        val editor = clearCursor(botId).remove("history_$botId").putString("bots", JSONArray(readList("bots").filter { it.optLong("id") != botId }).toString())
        prefs.all.keys.filter { it == "chats_$botId" ||
            it.startsWith("msgs_${botId}_") || it.startsWith("joins_${botId}_") }.forEach { editor.remove(it) }
        check(editor.commit()) { "לא ניתן להסיר את הבוט" }
        previous?.let { runCatching { retryLedger.forget(it) } }
    }

    private fun readList(key: String) = decodeList(prefs.getString(key, "[]") ?: "[]")

    private fun decodeList(raw: String): MutableList<JSONObject> {
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        return MutableList(arr.length()) { arr.optJSONObject(it) ?: JSONObject() }
    }
    private fun writeList(key: String, list: List<JSONObject>) {
        val value = JSONArray(list).toString()
        val pending = staged
        if (pending != null) pending[key] = value else prefs.edit().putString(key, value).apply()
    }
}

// Telegram may restart update IDs at a random number after a week of inactivity.
// Use a shorter horizon and reject wall-clock jumps relative to elapsed realtime.
internal data class PollTime(val wall: Long, val elapsed: Long) {
    fun freshAt(now: PollTime): Boolean {
        if (wall <= 0 || elapsed < 0 || now.wall < wall || now.elapsed < elapsed) return false
        val age = now.wall - wall
        val uptime = now.elapsed - elapsed
        val day = 24L * 60 * 60 * 1000
        return age < day && uptime < day && kotlin.math.abs(age - uptime) <= 60_000L
    }
}
