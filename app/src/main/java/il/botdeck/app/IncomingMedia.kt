package il.botdeck.app

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream

internal class IncomingProvider : androidx.core.content.FileProvider()

internal const val MAX_DOWNLOAD = 20L * 1024 * 1024
internal const val MEDIA_TTL = 15 * 60 * 1000L

internal fun incomingMedia(message: JSONObject): JSONObject? {
    val sizes = message.optJSONArray("photo")
    val photo = sizes?.let {
        (0 until it.length()).mapNotNull(it::optJSONObject)
            .filter { size -> size.optLong("file_size") <= MAX_DOWNLOAD }
            .maxByOrNull { size -> size.optLong("width") * size.optLong("height") }
    }
    val source = photo ?: message.optJSONObject("document")?.takeUnless {
        message.has("animation") || message.optBoolean("has_protected_content")
    } ?: return null
    val id = source.optString("file_id").takeIf { it.isNotBlank() } ?: return null
    val mime = source.optString("mime_type").lowercase()
    return JSONObject().put("file_id", id).put("photo", photo != null)
        .put("size", source.optLong("file_size"))
        .put("mime", if (photo != null) "image/jpeg" else when (mime) {
            "application/pdf", "text/plain", "text/csv", "application/zip",
            "application/msword", "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "image/png", "image/jpeg", "image/webp" -> mime
            else -> "application/octet-stream"
        })
}

internal fun checkDownloadSize(size: Long) {
    if (size > MAX_DOWNLOAD) throw ApiException("הקובץ גדול מ־20 מגה־בייט")
}

/** One user request, including metadata. Disconnect off the UI thread and
 * check the cancellation flag even if a transport ignores disconnect(). */
internal class DownloadControl(private val report: (Long, Long) -> Unit = { _, _ -> }) {
    @Volatile var cancelled = false
        private set
    @Volatile private var connection: java.net.HttpURLConnection? = null
    @Volatile private var partial: File? = null

    fun checkActive() {
        if (cancelled) throw java.util.concurrent.CancellationException()
    }

    fun watch(conn: java.net.HttpURLConnection?) {
        connection = conn
        if (conn != null) checkActive()
    }

    fun track(file: File?) {
        partial = file
        if (file != null) checkActive()
    }

    fun progress(bytes: Long, expected: Long) {
        checkActive()
        report(bytes, expected)
    }

    fun cancel() {
        if (cancelled) return
        cancelled = true
        val conn = connection
        val file = partial
        if (conn != null || file != null) kotlin.concurrent.thread(name = "BotDeck cancel download") {
            file?.delete()
            runCatching { conn?.disconnect() }
        }
    }
}

internal fun copyDownload(input: InputStream, output: OutputStream, expected: Long,
                          control: DownloadControl = DownloadControl()) {
    checkDownloadSize(expected)
    var last = 0L
    val bytes = ByteArray(32 * 1024)
    var total = 0L
    while (true) {
        control.checkActive()
        val count = input.read(bytes)
        control.checkActive()
        if (count < 0) break
        total += count
        checkDownloadSize(total)
        if (expected > 0 && total > expected) throw ApiException("גודל הקובץ אינו תואם")
        output.write(bytes, 0, count)
        if (last == 0L || total - last >= 256 * 1024) {
            control.progress(total, expected)
            last = total
        }
    }
    if (total == 0L || expected > 0 && expected != total) throw ApiException("הקובץ לא התקבל במלואו")
    if (last != total) control.progress(total, expected)
}

/** Private, random names only. No URLs or server filenames are passed to another app. */
internal class MediaCache(private val directory: File) {
    private var busy = false

    @Synchronized fun clean(botId: Long? = null) {
        val now = System.currentTimeMillis()
        directory.listFiles()?.forEach { file ->
            if (file.name.startsWith("${botId}_") || now - file.lastModified() !in 0 until MEDIA_TTL)
                file.delete()
        }
    }

    fun fetch(botId: Long, api: TelegramApi, media: JSONObject, control: DownloadControl = DownloadControl()): File {
        control.checkActive()
        val file = synchronized(this) {
            if (busy) throw ApiException("הורדה אחרת כבר מתבצעת")
            directory.mkdirs()
            clean()
            if (directory.listFiles().orEmpty().sumOf { it.length() } > MAX_DOWNLOAD)
                throw ApiException("אין מקום במטמון הזמני. נסו שוב בעוד כמה דקות.")
            File.createTempFile("${botId}_bd", ".bin", directory).also { busy = true }
        }
        try {
            control.track(file)
            file.outputStream().use { api.download(media, it, control) }
            control.checkActive()
            return file
        } catch (e: Exception) {
            file.delete()
            throw e
        } finally {
            control.track(null)
            synchronized(this) { busy = false }
        }
    }
}
