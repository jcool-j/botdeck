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

    @Test fun localCancellationStopsBeforeAnotherChunkAndDeletesPartialCopy() {
        val dir = java.nio.file.Files.createTempDirectory("media").toFile()
        try {
            val cache = MediaCache(dir)
            lateinit var control: DownloadControl
            control = DownloadControl { n, expected ->
                assertEquals(3L, n)
                assertEquals(3L, expected)
                control.cancel()
            }
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                cache.fetch(7, api("file"), media, control)
            }
            assertTrue(dir.listFiles()!!.isEmpty())
            val retry = cache.fetch(7, api("file"), media)
            assertEquals("abc", retry.readText())
            cache.clean(8)
            assertTrue(retry.exists())
            cache.clean(7)
            assertFalse(retry.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun unknownLengthUsesActualByteCountAndPreCancelledWorkDoesNotOpenConnections() {
        val events = mutableListOf<Pair<Long, Long>>()
        val control = DownloadControl { bytes, size -> events += bytes to size }
        val data = ByteArray(300000)
        copyDownload(data.inputStream(), ByteArrayOutputStream(), -1, control)
        assertEquals(data.size.toLong() to -1L, events.last())
        assertTrue(events.zipWithNext().all { it.first.first < it.second.first })
        control.cancel()
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            api("file").download(media, ByteArrayOutputStream(), control)
        }
        assertTrue(paths.isEmpty())
    }

    @Test fun photoDismissUsesDensityDirectionAndTravelAfterTakeover() {
        for (sign in listOf(-1f, 1f)) {
            val drag = PhotoDismiss(2f)
            drag.start(100f, 400f)
            assertEquals(0f, drag.move(100f, 400f + sign * 59), 0f)
            assertEquals(0f, drag.move(100f, 400f + sign * 60), 0f)
            assertEquals(sign * 100, drag.move(100f, 400f + sign * 160), 0f)
            assertFalse(drag.release(100f, 400f + sign * 160, 600))
            drag.start(100f, 400f)
            drag.move(100f, 400f + sign * 60)
            assertTrue(drag.release(100f, 400f + sign * 161, 600))
            assertFalse(drag.release(100f, 400f + sign * 161, 600))
        }
    }

    @Test fun horizontalCancelledReversedAndDiagonalDragsStayOpen() {
        val drag = PhotoDismiss(1f)
        drag.start(0f, 0f)
        drag.move(50f, 5f)
        drag.move(0f, 60f)
        assertFalse(drag.release(0f, 200f, 300))
        drag.start(0f, 0f)
        drag.move(15f, 30f)
        assertFalse(drag.release(0f, 200f, 300))
        drag.start(0f, 0f)
        drag.move(0f, 32f)
        assertFalse(drag.release(0f, -80f, 300))
        drag.start(0f, 0f)
        drag.move(0f, 32f)
        drag.cancel()
        drag.move(0f, 40f)
        assertFalse(drag.release(0f, 200f, 300))
    }

    @Test fun zoomKeepsFocusClampsPanningAndFitsAgain() {
        val zoom = PhotoZoom()
        zoom.zoom(3f, 25f, 30f)
        assertEquals(-50f, zoom.x, 0f)
        zoom.move(-200f, 300f, 100f, 200f, 100f, 50f)
        assertEquals(-100f, zoom.x, 0f)
        assertEquals(0f, zoom.y, 0f)
        zoom.zoom(.5f, 0f, 0f)
        zoom.move(0f, 0f, 100f, 200f, 100f, 50f)
        assertEquals(1f, zoom.scale, 0f)
        assertEquals(0f, zoom.x, 0f)
    }

    @Test fun rejectOversizeBeforeNetworkAndTruncatedResponses() {
        assertThrows(ApiException::class.java) {
            api("file").download(media.put("size", MAX_DOWNLOAD + 1), ByteArrayOutputStream())
        }
        assertTrue(paths.isEmpty())
        assertThrows(ApiException::class.java) { copyDownload("a".byteInputStream(), ByteArrayOutputStream(), 2) }
    }
}
