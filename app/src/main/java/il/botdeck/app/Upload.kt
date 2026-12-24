package il.botdeck.app

import android.net.Uri
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

internal interface SendAttempt {
    val owner: Composer
    val pending: String
}

internal enum class UploadType(val method: String, val field: String, val kind: SendKind,
                               val title: String, val mime: String) {
    PHOTO("sendPhoto", "photo", SendKind.PHOTO, "תמונה", "image/*"),
    DOCUMENT("sendDocument", "document", SendKind.DOCUMENT, "קובץ", "*/*"),
    VIDEO("sendVideo", "video", SendKind.VIDEO, "וידאו", "video/*"),
    AUDIO("sendAudio", "audio", SendKind.AUDIO, "אודיו", "audio/*"),
    VOICE("sendVoice", "voice", SendKind.VOICE, "הודעה קולית", "audio/*"),
    ANIMATION("sendAnimation", "animation", SendKind.OTHER, "הנפשה", "image/gif")
}

// Retained only until the operator confirms or cancels. No URI or quote in saved state.
internal class ChosenFile(val uri: Uri, val type: UploadType, val reply: JSONObject?, val parameters: JSONObject)
internal data class UploadResult(val label: String, val accepted: Boolean = false, val uncertain: Boolean = false)

internal class UploadAttempt(override val owner: Composer, val reply: JSONObject?) : SendAttempt {
    private enum class Stage { CHECKING, CANCELLED, RESERVING, WRITING, WAITING, FINISHED }
    private val stage = AtomicReference(Stage.CHECKING)
    @Volatile var bytesRead = 0
        private set
    val canCancel get() = stage.get() == Stage.CHECKING
    fun cancel() = stage.compareAndSet(Stage.CHECKING, Stage.CANCELLED)
    val cancelled get() = stage.get() == Stage.CANCELLED

    override val pending get() = when (stage.get()) {
        Stage.CHECKING -> "מכין את הקובץ לשליחה…"
        Stage.CANCELLED -> "שליחת הקובץ בוטלה"
        Stage.RESERVING -> "שומר את מצב השליחה במכשיר…"
        Stage.WRITING -> "מעלה את הקובץ…"
        Stage.WAITING -> "ממתין לאישור הקובץ מטלגרם…"
        Stage.FINISHED -> "מסיים את הפעולה…"
    }

    // Cancellation must not free the pending slot while a durable claim is being
    // written. A failed claim is a local failure, not an ambiguous network write.
    fun startWriting(reserve: () -> Unit): Boolean {
        if (!stage.compareAndSet(Stage.CHECKING, Stage.RESERVING)) return false
        reserve()
        stage.set(Stage.WRITING)
        return true
    }
    fun progress(count: Int, complete: Boolean) {
        bytesRead = count
        if (complete) stage.set(Stage.WAITING)
    }

    fun run(submit: () -> JSONObject, save: (JSONObject) -> Unit): UploadResult {
        val response = try {
            submit().also {
                val topic = forumThread(it)
                if (it.optLong("message_id") <= 0 || it.optJSONObject("chat")?.optLong("id") != owner.chatId ||
                    (topic != 0L && topic != owner.threadId)) throw ApiException("תשובה לא תקינה מטלגרם")
            }
        } catch (e: Exception) {
            return when (stage.getAndSet(Stage.FINISHED)) {
                Stage.CANCELLED -> UploadResult("שליחת הקובץ בוטלה")
                Stage.CHECKING, Stage.RESERVING -> {
                    val detail = (e as? ApiException)?.displayMessage() ?: "לא ניתן לפתוח את הקובץ או לבדוק הרשאות"
                    UploadResult("הקובץ לא נשלח. $detail")
                }
                else -> if (e is ApiException && e.rejected) UploadResult("הקובץ נדחה. " + e.displayMessage())
                    else UploadResult("אין אישור מטלגרם. ייתכן שהקובץ נשלח. בדקו לפני ניסיון חוזר.", uncertain = true)
            }
        }
        stage.set(Stage.FINISHED)
        return try {
            save(response)
            UploadResult("טלגרם אישרה את שליחת הקובץ", accepted = true)
        } catch (_: Exception) {
            UploadResult("טלגרם אישרה את שליחת הקובץ, אך השמירה במכשיר נכשלה", accepted = true)
        }
    }
}
