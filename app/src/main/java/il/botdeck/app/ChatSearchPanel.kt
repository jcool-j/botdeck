/*
 * BotDeck, GPLv3. Search controls adapted 2026-12-24 from ChatActivity.java
 * in Telegram Android (Nikolai Kudashov and contributors, GPLv2 or later).
 * See docs/telegram for the pinned source and the local-only implementation.
 */
package il.botdeck.app

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** No Bot API client. Matches are read from the same store and scope as the displayed rows. */
internal class ChatSearchPanel(
    private val store: Store,
    private val botId: Long,
    private val owner: Composer,
    private val state: ChatSearchState,
    private val content: LinearLayout,
    private val input: EditText,
    private val status: TextView,
    private val older: View,
    private val newer: View,
    private val clear: View,
    private val loadRow: (Long) -> View?,
    private val onClose: () -> Unit
) {
    companion object {
        const val BODY = "chat_message_body"
    }

    private val scroll = content.parent as ScrollView
    private val worker = Executors.newSingleThreadExecutor()
    private var pending: Future<*>? = null
    private var version = 0
    private var disposed = false
    private var ids = emptyList<Long>()
    private var selected: View? = null
    private var previouslyActive = false
    private val runSearch = Runnable { search() }

    fun open() {
        input.setText(state.query)
        input.setSelection(state.cursor.coerceIn(0, input.length()))
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (disposed) return
                state.query = s.toString()
                state.selectedId = null
                refresh(debounce = true)
            }
        })
        clear.setOnClickListener { input.text.clear() }
        older.setOnClickListener { select(1) }
        newer.setOnClickListener { select(-1) }
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) false else {
                if (ids.isEmpty()) refresh() else select(1)
                true
            }
        }
        refresh()
    }

    fun refresh(debounce: Boolean = false) {
        if (disposed) return
        version++
        pending?.cancel(true)
        input.removeCallbacks(runSearch)
        unmark()
        ids = emptyList()
        buttons(-1)
        clear.visibility = if (state.query.isEmpty()) View.INVISIBLE else View.VISIBLE
        if (searchKey(state.query).isEmpty()) {
            state.selectedId = null
            status.text = if (owner.threadId == 0L) "בהודעות השמורות בלבד" else "בהודעות השמורות בנושא"
            if (debounce) restore()
            return
        }
        status.text = "מחפש במכשיר…"
        input.postDelayed(runSearch, if (debounce) 160L else 0L)
    }

    private fun search() {
        if (disposed) return
        val request = version
        val query = state.query
        pending = worker.submit {
            val matches = try {
                if (!store.isCurrentCredential(botId, owner.revision)) null else {
                    val local = store.messages(botId, owner.chatId)
                    val found = chatMatches(local, owner.threadId, query)
                    if (store.isCurrentCredential(botId, owner.revision)) found else null
                }
            } catch (_: Exception) { null }
            if (Thread.currentThread().isInterrupted) return@submit
            input.post {
                if (disposed || version != request || owner.inChatSearch !== state) return@post
                if (matches == null) {
                    status.text = "החיפוש אינו זמין כרגע"
                    return@post
                }
                // Results cover the whole local topic, including rows not yet inflated.
                ids = matches
                select(0)
            }
        }
    }

    private fun buttons(index: Int) {
        older.isEnabled = index >= 0 && index < ids.lastIndex
        newer.isEnabled = index > 0
        for (button in listOf(older, newer)) button.alpha = if (button.isEnabled) 1f else .35f
    }

    private fun select(delta: Int) {
        if (disposed) return
        unmark()
        val index = state.select(ids, delta)
        val row = state.selectedId?.let(loadRow)
        if (index >= 0 && row == null) {
            // A deletion can race a completed search. Avoid a synchronous walk
            // through all stale matches while a fresh update is pending.
            ids = emptyList()
            state.selectedId = null
            buttons(-1)
            status.text = "התוצאה כבר אינה זמינה במכשיר"
            return
        }
        buttons(index)
        status.text = if (index < 0) "אין התאמות במכשיר" else "${index + 1} מתוך ${ids.size}"
        if (row != null) mark(row, center = true)
    }

    fun onPrepend() {
        val old = selected ?: return
        if (disposed || old.parent === content) return
        // The old page's first bubble may have gained a same-sender neighbour.
        unmark()
        val id = state.selectedId ?: return
        content.findViewWithTag<View>(id)?.let { mark(it, center = false) }
    }

    private fun mark(row: View, center: Boolean) {
        val body = row.findViewWithTag<TextView>(BODY) ?: return
        selected = row
        previouslyActive = row.isActivated
        row.isActivated = true
        row.foreground = GradientDrawable().apply {
            setColor(0x21229AF0)
            cornerRadius = 14 * content.resources.displayMetrics.density
        }
        val raw = body.text.toString()
        val ranges = highlightRanges(raw, state.query)
        val styled = SpannableString(raw)
        for (range in ranges) {
            styled.setSpan(BackgroundColorSpan(0xFFFFDB64.toInt()), range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            styled.setSpan(ForegroundColorSpan(Color.BLACK), range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        body.text = styled
        if (!center) return
        androidx.core.view.OneShotPreDrawListener.add(scroll) {
            if (disposed || selected !== row) return@add
            val layout = body.layout
            val first = ranges.firstOrNull()?.first
            val y = if (first != null && layout != null && row.height > scroll.height) {
                row.top + body.top + layout.getLineTop(layout.getLineForOffset(first))
            } else row.top + row.height / 2
            scroll.scrollTo(0, (y - scroll.height / 2).coerceAtLeast(0))
        }
    }

    private fun unmark() {
        val row = selected ?: return
        row.foreground = null
        row.isActivated = previouslyActive
        row.findViewWithTag<TextView>(BODY)?.let { it.text = it.text.toString() }
        selected = null
    }

    private fun restore() {
        val position = state.origin ?: return
        scroll.post {
            if (content.isAttachedToWindow && selected == null) scroll.scrollTo(0, position.resolve(content))
        }
    }

    fun close() {
        if (disposed) return
        owner.inChatSearch = null
        dispose()
        onClose()
        restore()
    }

    fun dispose() {
        disposed = true
        state.cursor = input.selectionStart.coerceAtLeast(0)
        input.removeCallbacks(runSearch)
        pending?.cancel(true)
        worker.shutdownNow()
        unmark()
    }
}
