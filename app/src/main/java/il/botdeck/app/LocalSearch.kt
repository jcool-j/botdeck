package il.botdeck.app

import org.json.JSONObject
import java.text.Normalizer

private val marks = Regex("[\\u0591-\\u05BD\\u05BF\\u05C1\\u05C2\\u05C4\\u05C5\\u05C7\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")
private val spaces = Regex("\\s+")
internal fun searchKey(value: String) = Normalizer.normalize(value, Normalizer.Form.NFD)
    .replace(marks, "").replace(spaces, " ").trim().lowercase()

/** Keys are only meaningful within one credential. Never retain a preview or a View. */
internal data class ResultKey(val chatId: Long, val threadId: Long, val messageId: Long?)

internal class DeviceSearchState(val botId: Long, val revision: String) {
    var query = ""
    var cursor = 0
    var selected: ResultKey? = null
    var anchor: ResultKey? = null
    var index = 0
    var offset = 0

    fun belongsTo(bot: JSONObject) = revision.isNotEmpty() &&
        bot.optLong("id") == botId && bot.optString("credential_revision") == revision

    fun change(text: String) {
        query = text
        selected = null
        anchor = null
        index = 0
        offset = 0
    }

    fun restore(hits: List<LocalHit>): Int {
        if (hits.none { it.key == selected }) selected = null
        if (hits.isEmpty()) {
            anchor = null
            offset = 0
            index = 0
            return 0
        }
        val first = hits.indexOfFirst { it.key == anchor }
        if (first >= 0) return first
        offset = 0
        val match = hits.indexOfFirst { it.key == selected }
        return if (match >= 0) match else index.coerceIn(hits.indices)
    }
}

internal data class LocalHit(val chat: JSONObject, val messageId: Long?, val preview: String, val threadId: Long = 0) {
    val key = ResultKey(chat.getLong("id"), threadId, messageId)
    val title get() = chatTitle(chat).take(60) + when {
        messageId == null || !chat.isForum() -> ""
        threadId == 0L -> " · כללי"
        else -> " · נושא ‎#$threadId"
    }
    val label get() = "$title\n" + if (messageId == null) "צ׳אט" else preview
}

private fun JSONObject.matchesTitle(query: String) = query in searchKey(chatTitle(this)) ||
    optString("username").let { it.isNotBlank() && query in searchKey("@$it") }

/** Resolve again at tap time. A row may have expired, been edited or hidden since binding. */
internal fun Store.resolveHit(bot: JSONObject, key: ResultKey, input: String): JSONObject? = synchronized(this) {
    val query = searchKey(input)
    if (query.isEmpty() || !isCurrent(bot)) return@synchronized null
    val id = bot.getLong("id")
    val chat = chats(id).find { it.optLong("id") == key.chatId } ?: return@synchronized null
    if (key.messageId == null) return@synchronized chat.takeIf { it.matchesTitle(query) }
    if (key.threadId != 0L && !chat.isForum()) return@synchronized null
    chat.takeIf {
        messages(id, key.chatId).any { m ->
            m.optLong("id") == key.messageId && m.optLong("thread") == key.threadId &&
                query in searchKey(m.optString("text"))
        }
    }
}

internal fun Store.search(bot: JSONObject, input: String): List<LocalHit> {
    val query = searchKey(input)
    if (query.isEmpty() || !isCurrent(bot)) return emptyList()
    val hits = mutableListOf<LocalHit>()
    val id = bot.getLong("id")
    val chats = chats(id)
    for (chat in chats) {
        if (Thread.currentThread().isInterrupted) return emptyList()
        if (chat.matchesTitle(query)) {
            hits.add(LocalHit(chat, null, ""))
            if (hits.size >= 100) return hits
        }
    }
    for (chat in chats) {
        if (!isCurrent(bot)) return emptyList()
        for (m in messages(id, chat.getLong("id")).asReversed()) {
            if (Thread.currentThread().isInterrupted) return emptyList()
            val messageId = m.optLong("id")
            if (messageId <= 0) continue
            val text = m.optString("text")
            val index = searchKey(text).indexOf(query)
            if (index < 0) continue
            val start = (index - 24).coerceAtLeast(0)
            val preview = (if (start > 0) "…" else "") + text.drop(start).take(96).replace('\n', ' ')
            hits.add(LocalHit(chat, messageId, preview, m.optLong("thread")))
            if (hits.size >= 100) return hits
        }
    }
    return hits
}
