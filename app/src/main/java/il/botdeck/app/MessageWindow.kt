package il.botdeck.app

import org.json.JSONObject

/** One topic, in chronological order. A jump replaces the range, scrolling grows it. */
internal class MessageWindow {
    companion object { const val PAGE = 60 }

    private var first = 0
    private var firstId = 0L
    private var count = PAGE
    var hasOlder = false
        private set
    var hasNewer = false
        private set

    fun visible(all: List<JSONObject>, prepend: Boolean = false, append: Boolean = false,
                jumpId: Long? = null, anchor: Long? = null): List<JSONObject> {
        fun index(id: Long?) = if (id == null || id <= 0) -1 else all.indexOfFirst { it.optLong("id") == id }
        val size = all.size
        val target = index(jumpId)
        val start = if (hasNewer) index(firstId).takeIf { it >= 0 } ?: first else size - count
        first = start.coerceIn(0, (size - count).coerceAtLeast(0))
        var end = (first + count).coerceAtMost(size)
        val reading = index(anchor)
        when {
            // Zero denotes the end of the conversation, never a Telegram message.
            jumpId == 0L -> { first = (size - PAGE).coerceAtLeast(0); end = size }
            target >= 0 || (reading >= 0 && reading !in first until end) -> {
                val center = if (target >= 0) target else reading
                first = (center - PAGE / 2).coerceIn(0, (size - PAGE).coerceAtLeast(0))
                // Snap a near-tail destination to the last page instead of hiding
                // just a few newer rows and losing the live end on the next update.
                if (size - (first + PAGE) < PAGE / 4) first = (size - PAGE).coerceAtLeast(0)
                end = (first + PAGE).coerceAtMost(size)
            }
            prepend -> first = (first - PAGE).coerceAtLeast(0)
            append -> end = (end + PAGE).coerceAtMost(size)
        }
        count = (end - first).coerceAtLeast(PAGE)
        firstId = all.getOrNull(first)?.optLong("id") ?: 0L
        hasOlder = first > 0
        hasNewer = end < size
        return all.subList(first, end)
    }
}
