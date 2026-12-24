package il.botdeck.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

open class ApiException(msg: String, val code: Int? = null, val retryAfter: Int? = null, val rejected: Boolean = false) : Exception(msg)

// Keep raw protocol details for internal classification only.
internal fun ApiException.displayMessage(): String = when (code) {
    null -> message ?: "יש לבדוק את הפרטים"
    400 -> if (message.orEmpty().contains("quote", true)) "הציטוט אינו תואם למקור. יש לבחור אותו מחדש"
        else "טלגרם דחתה את הבקשה. יש לבדוק את הפרטים ואת עיצוב ההודעה"
    401, 404 -> "הטוקן או היעד אינם זמינים"
    403 -> "אין לבוט הרשאה לבצע את הפעולה"
    409 -> pollFailure(this, 0).label
    429 -> retryAfter?.let { "יש להמתין $it שניות לפני ניסיון נוסף" } ?: "נשלחו בקשות רבות מדי. יש להמתין"
    else -> "הפעולה בטלגרם נכשלה (קוד $code)"
}

internal class TelegramApi(
    private val token: String,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {
    init {
        if (!token.matches(Regex("[0-9]+:[A-Za-z0-9_-]+"))) throw ApiException("פורמט הטוקן אינו תקין")
    }

    private fun request(method: String, timeout: Int, transfer: DownloadControl? = null, write: (HttpURLConnection) -> Unit): Any {
        try {
            val conn = open(URL("https://api.telegram.org/bot$token/$method"))
            try {
                transfer?.watch(conn)
                conn.requestMethod = "POST"
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = 15000
                conn.readTimeout = timeout
                conn.doOutput = true
                write(conn)
                return parse(conn)
            } finally {
                transfer?.watch(null)
                conn.disconnect()
            }
        } catch (_: IOException) {
            // Transport exceptions can include the full URL, including the token.
            throw ApiException("החיבור נקטע. יש לבדוק את הרשת ואת מצב הפעולה לפני ניסיון נוסף.")
        }
    }

    fun call(method: String, params: JSONObject = JSONObject(), transfer: DownloadControl? = null): Any =
        request(method, if (method == "getUpdates") 40000 else 30000, transfer) { conn ->
            val bytes = params.toString().toByteArray()
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
        }

    private fun invalid(): Nothing = throw ApiException("תשובה לא תקינה מטלגרם")
    fun callObj(method: String, params: JSONObject = JSONObject()): JSONObject =
        call(method, params) as? JSONObject ?: invalid()
    fun callArr(method: String, params: JSONObject = JSONObject()): JSONArray =
        call(method, params) as? JSONArray ?: invalid()
    fun callBool(method: String, params: JSONObject = JSONObject()): Boolean =
        (call(method, params) as? Boolean)?.takeIf { it } ?: throw ApiException("טלגרם לא אישרה את הפעולה")

    fun upload(method: String, field: String, fileName: String, mime: String, data: InputStream,
               extra: JSONObject = JSONObject(), progress: (Int, Boolean) -> Unit = { _, _ -> }): JSONObject {
        val boundary = "----BotDeck${UUID.randomUUID()}"
        val name = fileName.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() || it == '"' }.take(200).ifBlank { "file" }
        val type = mime.takeIf { it.matches(Regex("[A-Za-z0-9.+_-]+/[A-Za-z0-9.+_-]+")) }
            ?: "application/octet-stream"
        val maxBytes = uploadLimit(method)
        return request(method, 120000) { conn ->
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setChunkedStreamingMode(32 * 1024)
            var total = 0
            var reported = 0
            conn.outputStream.buffered().use { out ->
                fun write(s: String) = out.write(s.toByteArray())
                extra.keys().forEach { key ->
                    write("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"\r\n\r\n${extra.get(key)}\r\n")
                }
                write("--$boundary\r\nContent-Disposition: form-data; name=\"$field\"; filename=\"$name\"\r\nContent-Type: $type\r\n\r\n")
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = data.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > maxBytes) throw ApiException("הקובץ גדול מהמותר (${maxBytes / 1048576} מגה־בייט)")
                    out.write(buffer, 0, count)
                    if (total - reported >= 512 * 1024) {
                        reported = total
                        progress(total, false)
                    }
                }
                if (total == 0) throw ApiException("הקובץ ריק")
                write("\r\n--$boundary--\r\n")
            }
            progress(total, true)
        } as? JSONObject ?: invalid()
    }

    fun download(media: JSONObject, output: java.io.OutputStream, control: DownloadControl = DownloadControl()) {
        control.checkActive()
        checkDownloadSize(media.optLong("size"))
        val file = call("getFile", JSONObject().put("file_id", media.getString("file_id")), control) as? JSONObject ?: invalid()
        control.checkActive()
        val size = file.optLong("file_size").takeIf { it > 0 } ?: media.optLong("size")
        checkDownloadSize(size)
        val path = file.optString("file_path")
        if (path.split('/').any { it == "." || it == ".." || !it.matches(Regex("[A-Za-z0-9_.-]+")) })
            throw ApiException("נתיב הקובץ אינו תקין")
        try {
            val conn = open(URL("https://api.telegram.org/file/bot$token/$path"))
            try {
                control.watch(conn)
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                if (conn.responseCode != 200) throw ApiException("הקובץ אינו זמין להורדה")
                checkDownloadSize(conn.contentLengthLong)
                conn.inputStream.use { copyDownload(it, output, if (size > 0) size else conn.contentLengthLong, control) }
            } finally {
                control.watch(null)
                conn.disconnect()
            }
        } catch (_: IOException) {
            throw ApiException("ההורדה נקטעה. אפשר לנסות שוב.")
        }
    }

    private fun parse(conn: HttpURLConnection): Any {
        val code = conn.responseCode
        val success = code in 200..299
        val stream = if (success) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        val json = try { JSONObject(text) } catch (_: Exception) {
            throw ApiException("תשובה לא תקינה מהשרת ($code)", code)
        }
        if (!success || json.opt("ok") != true) {
            val desc = json.optString("description", "שגיאה מטלגרם")
                .replace(token, "[טוקן מוסתר]").replace(Regex("[0-9]+:[A-Za-z0-9_-]+"), "[טוקן מוסתר]")
            val error = json.optInt("error_code", code)
            val retry = json.optJSONObject("parameters")?.optInt("retry_after")?.takeIf { it > 0 }
            val message = retry?.let { "יש להמתין $it שניות לפני ניסיון נוסף" } ?: "$desc ($error)"
            // A proxy error, timeout or malformed body cannot rule out a completed write.
            val rejected = json.opt("ok") == false && json.opt("error_code") is Number &&
                error in 400..499 && error != 408 && (success || code == error)
            throw ApiException(message, error, retry, rejected)
        }
        if (json.isNull("result")) invalid()
        return json.get("result")
    }
}

internal fun uploadLimit(method: String) = (if (method == "sendPhoto") 10 else 50) * 1024 * 1024
