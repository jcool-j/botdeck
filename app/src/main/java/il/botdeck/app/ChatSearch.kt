package il.botdeck.app

import org.json.JSONObject

/** Owned by one composer (credential, chat and topic). No query or result enters saved state. */
internal class ChatSearchState(val origin: ReadingPosition?) {
    var query = ""
    var selectedId: Long? = null
    var cursor = 0

    fun select(ids: List<Long>, delta: Int = 0): Int {
        val current = selectedId?.let { ids.indexOf(it) } ?: -1
        val index = when {
            ids.isEmpty() -> -1
            current < 0 -> 0
            else -> (current + delta).coerceIn(ids.indices)
        }
        selectedId = ids.getOrNull(index)
        return index
    }
}

/** One result per rendered message, most recent first, as in the local conversation. */
internal fun chatMatches(messages: List<JSONObject>, threadId: Long, query: String): List<Long> {
    val key = searchKey(query)
    if (key.isBlank()) return emptyList()
    val result = mutableListOf<Long>()
    for (message in messages.asReversed()) {
        if (Thread.currentThread().isInterrupted) return emptyList()
        val id = message.optLong("id")
        if (id > 0 && message.optLong("thread") == threadId && key in searchKey(message.optString("text"))) {
            result.add(id)
        }
    }
    return result
}

// searchKey strips niqqud, collapses spaces and decomposes Unicode. Its indices cannot
// be applied directly to a TextView. Map back only for the selected message.
internal fun highlightRanges(text: String, query: String): List<IntRange> {
    val key = searchKey(query)
    if (key.isEmpty()) return emptyList()
    val normalized = StringBuilder()
    val positions = mutableListOf<Int>()
    var offset = 0
    while (offset < text.length) {
        val next = text.offsetByCodePoints(offset, 1)
        val part = if (text[offset].isWhitespace()) {
            if (normalized.isNotEmpty() && normalized.last() != ' ') " " else ""
        } else searchKey(text.substring(offset, next))
        normalized.append(part)
        repeat(part.length) { positions.add(offset) }
        offset = next
    }
    val ranges = mutableListOf<IntRange>()
    var start = normalized.indexOf(key)
    while (start >= 0) {
        val end = positions.getOrNull(start + key.length) ?: text.length
        if (end > positions[start]) ranges.add(positions[start] until end)
        start = normalized.indexOf(key, start + key.length)
    }
    return ranges
}
