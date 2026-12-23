package il.botdeck.app

import org.json.JSONObject
import java.text.Normalizer

private val marks = Regex("[\\u0591-\\u05BD\\u05BF\\u05C1\\u05C2\\u05C4\\u05C5\\u05C7\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")
private val spaces = Regex("\\s+")
internal fun searchKey(value: String) = Normalizer.normalize(value, Normalizer.Form.NFD)
    .replace(marks, "").replace(spaces, " ").trim().lowercase()

internal data class LocalHit(val chat: JSONObject, val messageId: Long?, val preview: String, val threadId: Long = 0) {
    val label get() = chatTitle(chat).take(60) + if (messageId == null) " · צ׳אט" else "\n$preview"
}

internal fun Store.search(bot: JSONObject, input: String): List<LocalHit> {
    val query = searchKey(input)
    if (query.isEmpty()) return emptyList()
    val hits = mutableListOf<LocalHit>()
    val id = bot.getLong("id")
    val chats = chats(id)
    for (chat in chats) {
        if (query in searchKey(chatTitle(chat)) || query in searchKey("@" + chat.optString("username"))) {
            hits.add(LocalHit(chat, null, ""))
            if (hits.size >= 100) return hits
        }
    }
    for (chat in chats) {
        if (!isCurrent(bot)) return emptyList()
        for (m in messages(id, chat.getLong("id")).asReversed()) {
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
