package il.botdeck.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** אחסון מקומי בלבד: בוטים, צ'אטים שהתגלו, הודעות ו-offset לכל בוט. */
class Store(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("botdeck", Context.MODE_PRIVATE)

    @Synchronized fun bots(): MutableList<JSONObject> = readList("bots")
    @Synchronized fun saveBots(list: List<JSONObject>) = writeList("bots", list)

    @Synchronized fun chats(botId: Long): MutableList<JSONObject> = readList("chats_$botId")
    @Synchronized fun saveChats(botId: Long, list: List<JSONObject>) = writeList("chats_$botId", list)

    @Synchronized fun messages(botId: Long, chatId: Long): MutableList<JSONObject> =
        readList("msgs_${botId}_$chatId")
    @Synchronized fun saveMessages(botId: Long, chatId: Long, list: List<JSONObject>) =
        writeList("msgs_${botId}_$chatId", list.takeLast(500))

    @Synchronized fun offset(botId: Long): Long = prefs.getLong("offset_$botId", 0)
    @Synchronized fun setOffset(botId: Long, v: Long) { prefs.edit().putLong("offset_$botId", v).apply() }

    @Synchronized fun removeBot(botId: Long) {
        saveBots(bots().filter { it.optLong("id") != botId })
        val e = prefs.edit()
        prefs.all.keys.filter { it.contains("_$botId") || it.endsWith("_$botId") }.forEach { e.remove(it) }
        e.apply()
    }

    private fun readList(key: String): MutableList<JSONObject> {
        val raw = prefs.getString(key, "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        return MutableList(arr.length()) { arr.optJSONObject(it) ?: JSONObject() }
    }
    private fun writeList(key: String, list: List<JSONObject>) {
        val arr = JSONArray(); list.forEach { arr.put(it) }
        prefs.edit().putString(key, arr.toString()).apply()
    }
}
