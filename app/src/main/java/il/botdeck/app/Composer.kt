package il.botdeck.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Kept only in memory across configuration changes, never serialized into saved state. */
internal class Composer(val revision: String, val chatId: Long, val threadId: Long = 0) {
    var text = ""
    var reply: JSONObject? = null
    var editText = ""
    var edit: JSONObject? = null
    var parseMode: String? = null
    var silent = false
    var sending = false

    fun parameters(): JSONObject = messageParameters(chatId, silent, reply?.optLong("id") ?: 0).withThread(threadId)
}

internal fun messageParameters(chatId: Long, silent: Boolean, replyId: Long) = JSONObject().apply {
    put("chat_id", chatId)
    if (silent) put("disable_notification", true)
    if (replyId > 0) put("reply_parameters", JSONObject().put("message_id", replyId))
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
