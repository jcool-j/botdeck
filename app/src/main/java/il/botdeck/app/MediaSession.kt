package il.botdeck.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File

/** Identity is local to the exact message and credential, even across recreation. */
internal class MediaTarget(val botId: Long, val scope: SendScope, val messageId: Long, val media: JSONObject) {
    val photo = media.optBoolean("photo")
    fun available(store: Store): Boolean =
        store.isCurrentCredential(botId, scope.credential) && store.messages(botId, scope.chat).any { message ->
            val item = message.optJSONObject("media")
            item != null && message.optLong("id") == messageId && message.optLong("thread") == scope.topic &&
                !message.optBoolean("outgoing") && (photo || !message.optBoolean("protected")) &&
                item.optString("file_id") == media.optString("file_id") && item.optBoolean("photo") == photo &&
                item.optString("mime") == media.optString("mime")
        }
}

// All public presentation state lives on the main thread. No Activity, URI or file path in saved state.
internal class MediaSession(val target: MediaTarget) {
    private val ui = Handler(Looper.getMainLooper())
    var changed: (() -> Unit)? = null
    var received = 0L
        private set
    var expected = 0L
        private set
    var bitmap: Bitmap? = null
        private set
    var document: File? = null
        private set
    var failure: String? = null
        private set
    val zoom = PhotoZoom()
    private val control = DownloadControl { bytes, total ->
        ui.post {
            received = bytes
            expected = total
            changed?.invoke()
        }
    }

    fun close() {
        changed = null
        control.cancel()
        document?.delete()
        document = null
        bitmap = null
    }

    fun handedToViewer() {
        document = null // The private copy now has a short-lived read grant.
        close()
    }

    fun start(app: BotDeckApp, bot: JSONObject) {
        app.downloadsWorker.execute {
            var temporary: File? = null
            try {
                control.checkActive()
                if (!target.available(app.store)) throw ApiException("הקובץ כבר אינו זמין בהיסטוריה המקומית")
                checkDownloadSize(target.media.optLong("size"))
                val api = app.updates.api(bot)
                fun checkSharing() {
                    if (target.photo) return
                    control.checkActive()
                    val chat = api.call("getChat", JSONObject().put("chat_id", target.scope.chat), control) as? JSONObject
                    if (chat == null || chat.optLong("id") != target.scope.chat || chat.optBoolean("has_protected_content"))
                        throw ApiException("אין אפשרות לפתוח מסמך מהשיחה ביישום חיצוני")
                }
                checkSharing()
                val file = app.mediaCache.fetch(target.botId, api, target.media, control)
                temporary = file
                control.checkActive()
                val image = if (target.photo) decode(file) else null
                if (!target.available(app.store)) throw ApiException("הקובץ כבר אינו זמין בהיסטוריה המקומית")
                checkSharing()
                control.checkActive()
                if (image == null) {
                    temporary = null
                    ui.postDelayed({ file.delete() }, MEDIA_TTL)
                }
                ui.post {
                    if (control.cancelled) file.delete()
                    else {
                        if (image != null) bitmap = image else document = file
                        changed?.invoke()
                    }
                }
            } catch (e: Exception) {
                val message = (e as? ApiException)?.displayMessage() ?: "לא ניתן להשלים את ההורדה"
                ui.post {
                    if (!control.cancelled) {
                        failure = message
                        changed?.invoke()
                    }
                }
            } finally {
                temporary?.delete()
            }
        }
    }

    private fun decode(file: File): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) throw ApiException("תמונה לא תקינה")
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1600)
            options.inSampleSize *= 2
        return BitmapFactory.decodeFile(file.path, options) ?: throw ApiException("לא ניתן לפתוח את התמונה")
    }
}
