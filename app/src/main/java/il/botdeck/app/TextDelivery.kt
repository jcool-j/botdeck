package il.botdeck.app

import org.json.JSONObject
import java.security.MessageDigest

internal class FieldPosition(var focus: Boolean = false) {
    var start = -1
    var end = -1
    var version = 0L
}

internal data class SendScope(val credential: String, val chat: Long, val topic: Long)

internal enum class ExtraType(val method: String, val kind: SendKind, val title: String) {
    STICKER("sendSticker", SendKind.OTHER, "מדבקה לפי מזהה קובץ"),
    POLL("sendPoll", SendKind.POLL, "סקר"),
    DICE("sendDice", SendKind.OTHER, "קובייה / משחק"),
    LOCATION("sendLocation", SendKind.TEXT, "מיקום"),
    CONTACT("sendContact", SendKind.TEXT, "איש קשר")
}

// Only fingerprints outlive a request. Warn even if the same content is retried with
// different formatting or reply options, but resolve only the exact accepted request.
internal class SubmittedMessage(payload: String, private val editId: Long?, params: JSONObject, val extra: ExtraType? = null) {
    private val content = fingerprint(payload)
    private val request = fingerprint(params.toString())

    private fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

    fun sameContent(other: SubmittedMessage) = extra == other.extra && editId == other.editId && content.contentEquals(other.content)
    fun sameRequest(other: SubmittedMessage) = sameContent(other) && request.contentEquals(other.request)
}

// Process memory only, owned by the main thread independently of any screen or draft.
internal class MessageRetries {
    private val unresolved = mutableMapOf<SendScope, MutableList<SubmittedMessage>>()

    fun needsConfirmation(scope: SendScope, submitted: SubmittedMessage) =
        unresolved[scope]?.any { it.sameContent(submitted) } == true

    fun record(scope: SendScope, submitted: SubmittedMessage, result: MessageResult) {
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

internal data class MessageResult(val accepted: Boolean, val notice: String? = null, val uncertain: Boolean = false)

// A server acknowledgement and writing the local history are separate operations.
internal fun messageResult(edit: Boolean, checkAccess: () -> TelegramApi, submit: (TelegramApi) -> JSONObject,
                        save: (JSONObject) -> Unit): MessageResult {
    val client = try { checkAccess() } catch (e: Exception) {
        val reason = (e as? ApiException)?.displayMessage() ?: "בדיקת ההרשאות נכשלה"
        return MessageResult(false, (if (edit) "העריכה לא נשלחה. " else "ההודעה לא נשלחה. ") + reason)
    }
    val response = try { submit(client) } catch (e: Exception) {
        if (e is ApiException && e.rejected) {
            return MessageResult(false, (if (edit) "העריכה נדחתה. " else "השליחה נדחתה. ") + e.displayMessage())
        }
        return MessageResult(false, if (edit) "אין אישור מטלגרם. ייתכן שהעריכה נשמרה."
            else "אין אישור מטלגרם. ייתכן שההודעה נשלחה.", uncertain = true)
    }
    return try {
        save(response)
        MessageResult(true)
    } catch (_: Exception) {
        MessageResult(true, "טלגרם אישרה את הפעולה, אך השמירה במכשיר נכשלה")
    }
}

// Main-thread snapshot. A new edit session or retyping identical words is a different draft.
internal class MessageAttempt(override val owner: Composer, val submitted: SubmittedMessage) : SendAttempt {
    private val edit = owner.edit
    private val reply = owner.reply.takeIf { edit == null }
    private val position = owner.position
    private val version = position.version
    override val pending = if (edit == null) "ממתין לאישור השליחה…" else "ממתין לאישור העריכה…"

    fun finish(result: MessageResult) {
        owner.deliveryNotice = result.notice ?: if (submitted.extra != null && result.accepted)
            "טלגרם אישרה את השליחה" else null
        if (!result.accepted) return
        if (submitted.extra == null && position.version == version) {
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
