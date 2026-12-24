package il.botdeck.app

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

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
internal class SubmittedMessage(payload: String, private val editId: Long?, params: JSONObject,
                                val extra: ExtraType? = null, private val upload: UploadType? = null) {
    companion object {
        // A single warning per upload method and scope, never a file identity.
        fun forUpload(type: UploadType) = SubmittedMessage("", null, JSONObject(), upload = type)
    }

    private val operation = extra?.method ?: upload?.method
    val isUpload get() = upload != null
    private val content = fingerprint(payload)
    private val request = fingerprint(params.toString())

    private fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

    // Scope and operation are hashed too. Only the enclosing encrypted set is persisted.
    fun contentKey(scope: SendScope): String {
        val address = "${scope.credential}:${scope.chat}:${scope.topic}:$operation:$editId:"
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(address.toByteArray())
        return Base64.getEncoder().encodeToString(digest.digest(content))
    }

    fun exactKey(scope: SendScope) = contentKey(scope) + ":" + Base64.getEncoder().encodeToString(request)

    fun sameContent(other: SubmittedMessage) = operation == other.operation && editId == other.editId && content.contentEquals(other.content)
    fun sameRequest(other: SubmittedMessage) = sameContent(other) && request.contentEquals(other.request)
}

// One snapshot per credential revision. A different reply or formatting option
// still requires confirmation, but its success cannot clear another request.
internal class MessageRetries(private val unresolved: MutableSet<String> = mutableSetOf()) {
    fun exact(scope: SendScope, submitted: SubmittedMessage) = submitted.exactKey(scope) in unresolved

    fun needsConfirmation(scope: SendScope, submitted: SubmittedMessage): Boolean {
        val prefix = submitted.contentKey(scope) + ":"
        return unresolved.any { it.startsWith(prefix) }
    }

    fun record(scope: SendScope, submitted: SubmittedMessage, result: MessageResult) {
        val key = submitted.exactKey(scope)
        if (result.uncertain) unresolved.add(key)
        else if (result.accepted) unresolved.remove(key)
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
