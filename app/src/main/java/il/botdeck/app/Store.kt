package il.botdeck.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val chatFields = listOf("id", "type", "title", "first_name", "last_name", "username", "bot_blocked", "last_seen")

/** Never cache ChatFullInfo, which can include an invite link, bio, location and pinned message. */
internal fun chatSummary(chat: JSONObject): JSONObject = JSONObject().apply {
    chatFields.forEach { key -> if (!chat.isNull(key)) put(key, chat.get(key)) }
}

/** Local bot identities, encrypted credentials, discovered chats, messages and join requests. */
class Store internal constructor(ctx: Context, private val tokenCipher: BotTokenCipher = GcmBotTokenCipher()) {
    private val prefs = ctx.getSharedPreferences("botdeck", Context.MODE_PRIVATE)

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

    @Synchronized fun bots(): MutableList<JSONObject> = readList("bots").onEach { bot ->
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
        val fresh = JSONObject().put("id", botId).put("username", me.optString("username"))
            .put("name", me.optString("first_name")).put("credential_revision", UUID.randomUUID().toString())
        val records = readList("bots").filter { it.optLong("id") != botId } + JSONObject(fresh.toString()).put(
            "token_box", tokenCipher.encrypt(botId, token))
        check(prefs.edit().putString("bots", JSONArray(records).toString()).commit()) { "לא ניתן לשמור את הבוט" }
        return fresh.put("token", token)
    }

    @Synchronized fun isCurrentCredential(botId: Long, revision: String) = revision.isNotEmpty() &&
        readList("bots").any { it.optLong("id") == botId && it.optString("credential_revision") == revision }

    fun isCurrent(bot: JSONObject) = isCurrentCredential(bot.optLong("id"), bot.optString("credential_revision"))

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

    @Synchronized fun messages(botId: Long, chatId: Long): MutableList<JSONObject> = readList("msgs_${botId}_$chatId")
    @Synchronized fun saveMessages(botId: Long, chatId: Long, list: List<JSONObject>) =
        writeList("msgs_${botId}_$chatId", list.takeLast(500))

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
        check(prefs.edit().putString(key, JSONArray(next).toString()).commit()) { "לא ניתן לשמור בקשת הצטרפות" }
    }
    @Synchronized fun removeJoinRequest(bot: JSONObject, chatId: Long, userId: Long, date: Long) {
        if (!isCurrent(bot)) return
        val botId = bot.getLong("id")
        val key = "joins_${botId}_$chatId"
        val next = readList(key).filter { it.optLong("user_id") != userId || it.optLong("date") != date }
        check(prefs.edit().putString(key, JSONArray(next).toString()).commit()) { "לא ניתן לעדכן את תור הבקשות" }
    }

    @Synchronized fun offset(botId: Long): Long = prefs.getLong("offset_$botId", -1)
    @Synchronized fun advanceOffset(bot: JSONObject, value: Long) {
        val botId = bot.getLong("id")
        if (isCurrent(bot) && value > offset(botId)) prefs.edit().putLong("offset_$botId", value).apply()
    }

    @Synchronized fun removeBot(botId: Long) {
        val editor = prefs.edit().putString("bots", JSONArray(readList("bots").filter { it.optLong("id") != botId }).toString())
        prefs.all.keys.filter { it == "chats_$botId" || it == "offset_$botId" ||
            it.startsWith("msgs_${botId}_") || it.startsWith("joins_${botId}_") }.forEach { editor.remove(it) }
        check(editor.commit()) { "לא ניתן להסיר את הבוט" }
    }

    private fun readList(key: String): MutableList<JSONObject> {
        val raw = prefs.getString(key, "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        return MutableList(arr.length()) { arr.optJSONObject(it) ?: JSONObject() }
    }
    private fun writeList(key: String, list: List<JSONObject>) {
        prefs.edit().putString(key, JSONArray(list).toString()).apply()
    }
}
