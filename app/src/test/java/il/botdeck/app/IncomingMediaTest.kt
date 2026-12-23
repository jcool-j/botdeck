package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection

class IncomingMediaTest {
    private val media = JSONObject().put("file_id", "fixture")
    private val paths = mutableListOf<String>()
    private fun api(path: String, status: Int = 200) = TelegramApi("7:fixture") { target ->
        paths.add(target.path)
        object : HttpURLConnection(target) {
            val metadata = target.path.endsWith("/getFile")
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() = Unit
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getResponseCode() = if (metadata) 200 else status
            override fun getInputStream() = when {
                metadata -> """{"ok":true,"result":{"file_path":"$path","file_size":3}}""".byteInputStream()
                path == "lost" -> throw IOException(target.toString())
                else -> "abc".byteInputStream()
            }
        }
    }

    @Test fun fileIsRequestedOnlyOnDemandAndOnlyFromTelegram() {
        val photo = incomingMedia(JSONObject("""{"photo":[{"file_id":"s","width":2,"height":2},{"file_id":"l","width":3,"height":4}]}"""))!!
        assertEquals("l", photo.getString("file_id"))
        assertFalse(photo.has("file_path"))
        val client = api("photos/file_1.jpg")
        assertTrue(paths.isEmpty())
        val out = ByteArrayOutputStream()
        client.download(photo, out)
        assertEquals("abc", out.toString("UTF-8"))
        assertEquals(listOf("/bot7:fixture/getFile", "/file/bot7:fixture/photos/file_1.jpg"), paths)
    }

    @Test fun missingMetadataProtectedDocumentsAndUnsafePaths() {
        assertNull(incomingMedia(JSONObject("""{"document":{"file_name":"legacy"}}""")))
        assertNull(incomingMedia(JSONObject("""{"document":{"file_id":"id"},"has_protected_content":true}""")))
        for (path in listOf("../secret", "https://example.org/file", "files/%2e%2e", "a?key=secret"))
            assertThrows(ApiException::class.java) { api(path).download(media, ByteArrayOutputStream()) }
        assertTrue(paths.all { it.endsWith("/getFile") })
        val error = assertThrows(ApiException::class.java) { api("file", 302).download(media, ByteArrayOutputStream()) }
        assertFalse(error.message!!.contains("7:fixture"))
        val lost = assertThrows(ApiException::class.java) { api("lost").download(media, ByteArrayOutputStream()) }
        assertFalse(lost.message!!.contains("7:fixture"))
    }

    @Test fun rejectOversizeBeforeNetworkAndTruncatedResponses() {
        assertThrows(ApiException::class.java) {
            api("file").download(media.put("size", MAX_DOWNLOAD + 1), ByteArrayOutputStream())
        }
        assertTrue(paths.isEmpty())
        assertThrows(ApiException::class.java) { copyDownload("a".byteInputStream(), ByteArrayOutputStream(), 2) }
    }
}
