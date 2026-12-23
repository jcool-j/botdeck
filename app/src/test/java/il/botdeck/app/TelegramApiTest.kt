package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class TelegramApiTest {
    private class Fake(url: URL, val status: Int, val response: String?) : HttpURLConnection(url) {
        val body = ByteArrayOutputStream()
        var closed = false
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() { closed = true }
        override fun getResponseCode() = status
        override fun getOutputStream() = body
        override fun getInputStream() = response?.byteInputStream() ?: throw IOException(url.toString())
        override fun getErrorStream() = response?.byteInputStream()
    }

    private lateinit var conn: Fake
    private val token = "1:fixture"
    private fun api(response: String?, code: Int = 200) = TelegramApi(token) {
        Fake(it, code, response).also { fake -> conn = fake }
    }

    @Test fun sendsUtf8WithoutRedirectsOrCaching() {
        val p = JSONObject().put("text", "היי 🌍")
        api("""{"ok":true,"result":{"message_id":7}}""").callObj("sendMessage", p)
        assertEquals("api.telegram.org", conn.url.host)
        assertFalse(conn.instanceFollowRedirects)
        assertFalse(conn.useCaches)
        assertTrue(conn.closed)
        assertEquals(p.toString(), conn.body.toString("UTF-8"))
    }

    @Test fun malformedOrFailedResultsAreNeverSuccess() {
        for (body in listOf(null, "invalid", """{"ok":true}""", """{"ok":true,"result":false}""")) {
            val error = assertThrows(ApiException::class.java) { api(body).callBool("deleteMessage") }
            assertFalse(error.message!!.contains(token))
            assertTrue(conn.closed)
        }
        assertThrows(ApiException::class.java) { api("""{"ok":true,"result":[]}""").callObj("getMe") }
        assertThrows(ApiException::class.java) { api(null, 302).callArr("getUpdates") }
    }

    @Test fun handlesTelegramErrorsWithoutLeakingCredentials() {
        val error = assertThrows(ApiException::class.java) {
            api("""{"ok":false,"description":"$token"}""", 401).callObj("getMe")
        }
        assertFalse(error.message!!.contains(token))
        val limit = assertThrows(ApiException::class.java) {
            api("""{"ok":false,"parameters":{"retry_after":80}}""", 429).callArr("getUpdates")
        }
        assertEquals(80, limit.retryAfter)
        assertTrue(conn.closed)
    }

    @Test fun uploadsStreamWithoutTrustingProviderHeaders() {
        api("""{"ok":true,"result":{}}""").upload("sendPhoto", "photo", "dir/דוגמה\"\r\n.jpg",
            "image/jpeg\r\nHeader: bad", "pixels".byteInputStream(), JSONObject().put("chat_id", -1))
        val body = conn.body.toString("UTF-8")
        assertTrue(body.contains("filename=\"דוגמה.jpg\"\r\nContent-Type: application/octet-stream"))
        assertTrue(body.contains("\r\n\r\npixels\r\n--"))
        assertTrue(body.contains("name=\"chat_id\"\r\n\r\n-1"))
        assertTrue(conn.closed)
    }

    @Test fun unknownSizeIsBoundedEvenWithoutMetadata() {
        val infinite = object : InputStream() {
            override fun read() = 0
            override fun read(bytes: ByteArray, offset: Int, len: Int) = len
        }
        assertThrows(ApiException::class.java) {
            api(null).upload("sendPhoto", "photo", "photo.jpg", "image/jpeg", infinite)
        }
        assertTrue(conn.closed)
        assertEquals(10 * 1024 * 1024, uploadLimit("sendPhoto"))
        assertEquals(50 * 1024 * 1024, uploadLimit("sendDocument"))
    }
}
