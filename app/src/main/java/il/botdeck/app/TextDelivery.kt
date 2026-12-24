package il.botdeck.app

import org.json.JSONObject

internal class FieldPosition(var focus: Boolean = false) {
    var start = -1
    var end = -1
    var version = 0L
}

internal data class SendScope(val credential: String, val chat: Long, val topic: Long)
internal data class SubmittedText(val text: String, val editId: Long?)
internal data class TextResult(val accepted: Boolean, val notice: String? = null, val uncertain: Boolean = false)

// A server acknowledgement and writing the local history are separate operations.
internal fun textResult(edit: Boolean, checkAccess: () -> TelegramApi, submit: (TelegramApi) -> JSONObject,
                        save: (JSONObject) -> Unit): TextResult {
    val client = try { checkAccess() } catch (e: Exception) {
        val reason = (e as? ApiException)?.displayMessage() ?: "בדיקת ההרשאות נכשלה"
        return TextResult(false, (if (edit) "העריכה לא נשלחה. " else "ההודעה לא נשלחה. ") + reason)
    }
    val response = try { submit(client) } catch (e: Exception) {
        if (e is ApiException && e.rejected) {
            return TextResult(false, (if (edit) "העריכה נדחתה. " else "השליחה נדחתה. ") + e.displayMessage())
        }
        return TextResult(false, if (edit) "אין אישור מטלגרם. ייתכן שהעריכה נשמרה."
            else "אין אישור מטלגרם. ייתכן שההודעה נשלחה.", uncertain = true)
    }
    return try {
        save(response)
        TextResult(true)
    } catch (_: Exception) {
        TextResult(true, "טלגרם אישרה את הפעולה, אך השמירה במכשיר נכשלה")
    }
}

// Main-thread snapshot. A new edit session or retyping identical words is a different draft.
internal class TextAttempt(override val owner: Composer, val submitted: SubmittedText) : SendAttempt {
    private val edit = owner.edit
    private val reply = owner.reply.takeIf { edit == null }
    private val position = owner.position
    private val version = position.version
    override val pending = if (edit == null) "ממתין לאישור השליחה…" else "ממתין לאישור העריכה…"

    fun finish(result: TextResult) {
        owner.deliveryNotice = result.notice
        if (result.uncertain) owner.uncertain = submitted
        if (!result.accepted) return
        if (owner.uncertain == submitted) owner.uncertain = null
        if (position.version == version) {
            if (edit == null) {
                owner.text = ""
                owner.mentions = emptyList()
                position.start = 0
                position.end = 0
            } else if (owner.edit === edit && owner.editing === position) owner.edit = null
        }
        if (reply != null && owner.reply === reply) owner.reply = null
    }
}
