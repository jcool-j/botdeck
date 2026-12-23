package il.botdeck.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

class ApiException(msg: String) : Exception(msg)

/** לקוח Telegram Bot API מינימלי על HttpURLConnection, בלי תלויות. */
class TelegramApi(private val token: String) {
    private val base = "https://api.telegram.org/bot$token"

    fun call(method: String, params: JSONObject = JSONObject()): Any? {
        val conn = (URL("$base/$method").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            connectTimeout = 15000
            readTimeout = if (method == "getUpdates") 40000 else 30000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(params.toString().toByteArray(Charsets.UTF_8)) }
        return parse(conn)
    }

    fun callObj(method: String, params: JSONObject = JSONObject()): JSONObject =
        call(method, params) as? JSONObject ?: JSONObject()
    fun callArr(method: String, params: JSONObject = JSONObject()): JSONArray =
        call(method, params) as? JSONArray ?: JSONArray()
    fun callBool(method: String, params: JSONObject = JSONObject()): Boolean =
        call(method, params) as? Boolean ?: false

    /** שליחת קובץ multipart: sendPhoto / sendDocument / sendVideo / sendAudio / sendVoice / sendAnimation / sendSticker */
    fun upload(method: String, field: String, fileName: String, mime: String,
               data: ByteArray, extra: JSONObject = JSONObject()): JSONObject {
        val boundary = "----BotDeck" + UUID.randomUUID().toString().replace("-", "")
        val conn = (URL("$base/$method").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; instanceFollowRedirects = false; connectTimeout = 15000; readTimeout = 120000; doOutput = true
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        val out = ByteArrayOutputStream()
        fun part(name: String, value: String) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        extra.keys().forEach { k -> part(k, extra.opt(k)?.toString() ?: "") }
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$field\"; filename=\"$fileName\"\r\nContent-Type: $mime\r\n\r\n".toByteArray())
        out.write(data); out.write("\r\n--$boundary--\r\n".toByteArray())
        conn.outputStream.use { it.write(out.toByteArray()) }
        return parse(conn) as? JSONObject ?: JSONObject()
    }

    private fun parse(conn: HttpURLConnection): Any? {
        val code = conn.responseCode
        val stream: InputStream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        val text = stream.bufferedReader().use { it.readText() }
        val json = try { JSONObject(text) } catch (_: Exception) { throw ApiException("תשובה לא תקינה מהשרת ($code)") }
        if (!json.optBoolean("ok")) {
            val desc = json.optString("description", "שגיאה לא ידועה")
            throw ApiException("$desc (${json.optInt("error_code", code)})")
        }
        return json.opt("result")
    }
}
