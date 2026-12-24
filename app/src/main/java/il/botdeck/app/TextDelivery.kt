package il.botdeck.app

import org.json.JSONObject
import java.security.MessageDigest

internal class FieldPosition(var focus: Boolean = false) {
    var start = -1
    var end = -1
    var version = 0L
}

internal data class SendScope(val credential: String, val chat: Long, val topic: Long)

// Only fingerprints outlive a request. Warn even if the same text is retried with
// different formatting or reply options, but resolve only the exact accepted request.
internal class SubmittedText(text: String, private val editId: Long?, params: JSONObject) {
    private val content = fingerprint(text)
    private val request = fingerprint(params.toString())

    private fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

    fun sameText(other: SubmittedText) = editId == other.editId && content.contentEquals(other.content)
    fun sameRequest(other: SubmittedText) = sameText(other) && request.contentEquals(other.request)
}

// Process memory only, owned by the main thread independently of any screen or draft.
internal class TextRetries {
    private val unresolved = mutableMapOf<SendScope, MutableList<SubmittedText>>()

    fun needsConfirmation(scope: SendScope, submitted: SubmittedText) =
        unresolved[scope]?.any { it.sameText(submitted) } == true

    fun record(scope: SendScope, submitted: SubmittedText, result: TextResult) {
        if (result.uncertain) {
            val entries = unresolved.getOrPut(scope) { mutableListOf() }
            if (entries.none { it.sameRequest(submitted) }) entries.add(submitted)
        } else if (result.accepted) {
            val entries = unresolved[scope] ?: return
            entries.removeAll { it.sameRequest(submitted) }
            if (entries.isEmpty()) unresolved.remove(scope)
        }
        // Rejection or a failed preflight says nothing about an earlier attempt.
    }
}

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
        if (!result.accepted) return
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
