package il.botdeck.app

import org.json.JSONObject

/** A contiguous suffix of one composer's local topic. Never stores message text. */
internal class MessageWindow {
    companion object { const val PAGE = 60 }

    private var count = PAGE
    var hasOlder = false
        private set

    fun visible(all: List<JSONObject>, prepend: Boolean, vararg targets: Long?): List<JSONObject> {
        if (prepend) count += PAGE
        for (id in targets) {
            if (id == null || id <= 0) continue
            val index = all.indexOfFirst { it.optLong("id") == id }
            if (index >= 0 && index < all.size - count) {
                // Keep context above the destination, even for an exact boundary hit.
                count = all.size - index + PAGE / 2
            }
        }
        count = count.coerceAtMost(all.size).coerceAtLeast(PAGE)
        hasOlder = count < all.size
        return all.takeLast(count)
    }
}
