/*
 * BotDeck, GPLv3. Adapted 2026-12-23 from the visible row + offset approach
 * in Telegram Android DialogsActivity (GPLv2 or later, Nikolai Kudashov
 * and contributors). See docs/telegram for the revision and changes.
 */
package il.botdeck.app

import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView

/** Direct rows carry stable Long IDs. Ignore headers and date separators. */
internal data class ReadingPosition(val id: Long?, val offset: Int, val fallbackY: Int) {
    companion object {
        val BOTTOM = ReadingPosition(null, 0, Int.MAX_VALUE)

        fun capture(content: LinearLayout, keepStart: Boolean = false): ReadingPosition? {
            val scroll = content.parent as? ScrollView ?: return null
            if (scroll.height <= 0) return null
            val y = scroll.scrollY
            if (keepStart && y == 0) return ReadingPosition(null, 0, 0)
            for (index in 0 until content.childCount) {
                val row = content.getChildAt(index)
                if (row.top >= y + scroll.height) break
                val key = row.tag as? Long ?: continue
                if (row.bottom > y) return ReadingPosition(key, row.top - y, y)
            }
            return ReadingPosition(null, 0, y)
        }
    }

    fun resolve(content: LinearLayout): Int {
        val row = id?.let { content.findViewWithTag<View>(it) } ?: return fallbackY.coerceAtMost(content.height)
        // A wrapped row can become much shorter after a rotation.
        return (row.top - offset.coerceAtLeast(1 - row.height)).coerceAtLeast(0)
    }
}
