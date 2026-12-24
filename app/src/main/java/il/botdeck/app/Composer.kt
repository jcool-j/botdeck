package il.botdeck.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Kept only in memory across configuration changes, never serialized into saved state. */
internal class Composer(val revision: String, val chatId: Long, val threadId: Long = 0) {
    var text = ""
    var reply: JSONObject? = null
    var mentions = emptyList<MentionLink>()
    var editMentions = emptyList<MentionLink>()
    var editText = ""
    var edit: JSONObject? = null
    var parseMode: String? = null
    var silent = false
    val scope = SendScope(revision, chatId, threadId)
    val writing = FieldPosition()
    var editing = FieldPosition()
    val position get() = if (edit == null) writing else editing
    var deliveryNotice: String? = null
    var uncertain: SubmittedText? = null
    var chosenFile: ChosenFile? = null
    var uncertainUpload = false

    fun recordUpload(result: UploadResult) {
        deliveryNotice = result.label
        if (result.uncertain) uncertainUpload = true
        if (result.accepted) uncertainUpload = false
    }
    // One local return point per active credential/chat/topic, never sent to Telegram.
    var returnMessageId: Long? = null
    val window = MessageWindow()
    var inChatSearch: ChatSearchState? = null

    fun parameters(): JSONObject = messageParameters(chatId, silent, reply?.optLong("id") ?: 0, reply?.optJSONObject("selection")).withThread(threadId)
}

internal fun messageParameters(chatId: Long, silent: Boolean, replyId: Long, selection: JSONObject? = null) = JSONObject().apply {
    put("chat_id", chatId)
    if (silent) put("disable_notification", true)
    if (replyId > 0) {
        val params = selection?.let { JSONObject(it.toString()) } ?: JSONObject()
        put("reply_parameters", params.put("message_id", replyId))
    }
}

internal fun coordinate(raw: String, limit: Double): Double? =
    raw.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it in -limit..limit }

internal fun validWebhook(raw: String): Boolean {
    val url = try { URI(raw) } catch (_: Exception) { return false }
    return url.scheme.equals("https", true) && !url.host.isNullOrBlank() && url.userInfo == null &&
        url.fragment == null && url.port in setOf(-1, 443, 80, 88, 8443)
}

internal fun inlineRows(lines: String): JSONArray {
    val rows = JSONArray()
    lines.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
        val label = line.substringBefore('|').trim()
        if (label.isBlank()) throw ApiException("חסר טקסט לכפתור")
        val target = line.substringAfter('|', "").trim()
        val button = JSONObject().put("text", label)
        if (target.isEmpty() || target.startsWith("callback:") || target.startsWith("נתונים:")) {
            val data = if (target.isEmpty()) label else target.substringAfter(':')
            if (data.toByteArray().size !in 1..64) throw ApiException("נתוני כפתור חייבים להכיל 1 עד 64 בתים")
            button.put("callback_data", data)
        } else {
            val url = try { URI(target) } catch (_: Exception) { null }
            if (url?.scheme?.lowercase() !in setOf("http", "https", "tg") || url?.host.isNullOrBlank())
                throw ApiException("קישור הכפתור אינו תקין")
            button.put("url", target)
        }
        rows.put(JSONArray().put(button))
    }
    if (rows.length() == 0) throw ApiException("יש להזין לפחות כפתור אחד")
    return rows
}

// Store only the entity types the Bot API requires for an exact plain-text quote.
private val quoteFormats = setOf("bold", "italic", "underline", "strikethrough", "spoiler", "custom_emoji", "date_time")

internal fun JSONObject.quotableText() = optString("raw_text").ifEmpty { optString("raw_caption") }

internal fun JSONObject.withQuote(start: Int, end: Int): JSONObject {
    val text = quotableText()
    fun splitsPair(at: Int) = at in 1 until text.length && text[at].isLowSurrogate() && text[at - 1].isHighSurrogate()
    if (start < 0 || end > text.length || start >= end || splitsPair(start) || splitsPair(end) ||
        text.codePointCount(start, end) > 1024 || text.substring(start, end).isBlank())
        throw ApiException("יש לסמן קטע של עד 1,024 תווים מתוך ההודעה")
    val chosen = JSONObject().put("quote", text.substring(start, end)).put("quote_position", start)
    val formats = JSONArray()
    val entities = optJSONArray("formats")
    for (i in 0 until (entities?.length() ?: 0)) {
        val entity = entities?.optJSONObject(i) ?: continue
        val type = entity.optString("type")
        if (type !in quoteFormats) continue
        val offset = entity.optInt("offset")
        val a = maxOf(offset, start)
        val b = minOf(offset + entity.optInt("length"), end)
        if (a < b) formats.put(JSONObject(entity.toString()).put("offset", a - start).put("length", b - a))
    }
    if (formats.length() > 0) chosen.put("quote_entities", formats)
    // Detached snapshot: no draft or selection is written back to stored history.
    return JSONObject(toString()).put("selection", chosen)
}

internal fun JSONObject.replySource(message: JSONObject) {
    val caption = message.optString("caption")
    if (caption.isNotEmpty()) put("raw_caption", caption)
    val entities = message.optJSONArray(if (caption.isEmpty()) "entities" else "caption_entities")
    val formats = JSONArray()
    for (i in 0 until (entities?.length() ?: 0)) {
        val e = entities?.optJSONObject(i) ?: continue
        if (e.optString("type") in quoteFormats) formats.put(e)
    }
    if (formats.length() > 0) put("formats", formats)
    message.optJSONObject("quote")?.optString("text")?.takeIf { it.isNotBlank() }?.let { put("quote", it) }
    if (message.has("external_reply")) put("external_reply", true)
}
