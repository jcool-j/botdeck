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

    @Test fun uploadCountsPayloadBytesSeparatelyFromAcknowledgement() {
        val events = mutableListOf<Pair<Int, Boolean>>()
        val bytes = ByteArray(1024 * 1024 + 7)
        assertThrows(ApiException::class.java) {
            api(null).upload("sendDocument", "document", "test", "application/octet-stream", bytes.inputStream()) { n, done ->
                events.add(n to done)
            }
        }
        assertEquals(listOf(524288 to false, 1048576 to false, bytes.size to true), events)
        assertTrue(conn.closed)
    }

    @Test fun uploadCancellationAndFirstWriteAreMutuallyExclusive() {
        val draft = Composer("fixture", 22)
        val first = UploadAttempt(draft, null)
        assertTrue(first.cancel())
        assertFalse(first.startWriting { fail("Cancelled before claim") })
        val cancelled = first.run({ error("private") }, { fail() })
        assertFalse(cancelled.uncertain)
        assertFalse(cancelled.accepted)
        assertEquals("שליחת הקובץ בוטלה", cancelled.label)
        val second = UploadAttempt(draft, null)
        assertTrue(second.startWriting { assertFalse(second.cancel()) })
        assertFalse(second.cancel())
        val unknown = second.run({ throw IOException("private") }, { fail() })
        assertTrue(unknown.uncertain)
        assertFalse(unknown.label.contains("private"))
    }

    @Test fun mismatchedFileAcknowledgementsStayUncertainAndLocalFailureIsNotARetry() {
        val draft = Composer("fixture", -100, 20)
        fun submit(response: String): UploadResult {
            val attempt = UploadAttempt(draft, null)
            assertTrue(attempt.startWriting {})
            return attempt.run({ JSONObject(response) }, { error("storage") })
        }
        for (response in listOf("{}", """{"message_id":1,"chat":{"id":-101}}""",
            """{"message_id":2,"chat":{"id":-100,"type":"supergroup"},"is_topic_message":true,"message_thread_id":10}""")) {
            assertTrue(submit(response).uncertain)
        }
        val result = submit("""{"message_id":7,"chat":{"id":-100}}""")
        assertTrue(result.accepted)
        assertFalse(result.uncertain)
        assertTrue(result.label.contains("השמירה במכשיר נכשלה"))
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
