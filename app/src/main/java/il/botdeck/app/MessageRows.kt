package il.botdeck.app

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/** The listeners also depend on non-visible fields (permissions, quote data and media).
 * Check the entire stored record. Nested JSON has identity equality, so complex records
 * conservatively rebuild after decoding. No hashes or serialized message copies. */
internal class BubbleBinding(
    private val message: JSONObject, private val source: JSONObject?,
    private val above: Boolean, private val below: Boolean,
    private val focused: Boolean, private val width: Int, private val time: String
) {
    private fun same(a: JSONObject?, b: JSONObject?): Boolean {
        if (a === b) return true
        if (a == null || b == null || a.length() != b.length()) return false
        val keys = a.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!b.has(key) || a.opt(key) != b.opt(key)) return false
        }
        return true
    }

    fun matches(other: BubbleBinding) = above == other.above && below == other.below &&
        focused == other.focused && width == other.width && time == other.time &&
        same(message, other.message) && same(source, other.source)
}

/** One render pass over the existing container. A different chat, bot, topic or
 * configuration has its own container. Never move a bound listener across them. */
internal class MessageRows(private val content: LinearLayout) {
    private val cells = mutableMapOf<Long, ReplyCell>()
    private val dates = mutableMapOf<String, TextView>()
    private val next = ArrayList<View>(content.childCount)

    init {
        for (i in 0 until content.childCount) {
            val row = content.getChildAt(i)
            when (row) {
                is ReplyCell -> (row.tag as? Long)?.let { cells[it] = row }
                is TextView -> dates[row.text.toString()] = row
            }
        }
    }

    fun takeDate(day: String) = dates.remove(day)
    fun takeCell(id: Long, binding: BubbleBinding) =
        cells.remove(id)?.takeIf { it.binding?.matches(binding) == true }

    fun add(view: View) { next.add(view) }

    fun applyChanges() {
        // Remove obsolete rows first, so prepends, deletions and retention eviction
        // do not detach the remaining bubbles or interrupt a gesture on another row.
        if (content.childCount > 0) {
            val keep = next.toHashSet()
            for (i in content.childCount - 1 downTo 0) {
                if (content.getChildAt(i) !in keep) content.removeViewAt(i)
            }
        }
        next.forEachIndexed { index, view ->
            if (content.getChildAt(index) !== view) {
                if (view.parent === content) content.removeView(view)
                content.addView(view, index)
            }
        }
    }
}
