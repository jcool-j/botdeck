package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection

class BanReviewTest {
    private val admin = JSONObject("""{"status":"administrator","can_restrict_members":true,"user":{"id":7,"is_bot":true,"first_name":"Fixture"}}""")
    private val user = JSONObject("""{"status":"member","user":{"id":42,"is_bot":false,"first_name":"דנה"}}""")
    private val group = JSONObject("""{"id":-100,"type":"supergroup","title":"קבוצה"}""")

    private fun inspect(release: Boolean = false, id: Long = 42): BanReview {
        val api = TelegramApi("7:fixture") { target ->
            object : HttpURLConnection(target) {
                private val body = java.io.ByteArrayOutputStream()
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() = Unit
                override fun getResponseCode() = 200
                override fun getOutputStream() = body
                override fun getInputStream(): java.io.InputStream {
                    val params = JSONObject(body.toString("UTF-8"))
                    assertEquals(-100L, params.getLong("chat_id"))
                    val result = when (target.path.substringAfterLast('/')) {
                        "getChat" -> group
                        "getChatMember" -> if (params.getLong("user_id") == 7L) admin else user
                        else -> error("Unexpected operation")
                    }
                    return JSONObject().put("ok", true).put("result", result).toString().byteInputStream()
                }
            }
        }
        return reviewBan(api, 7, -100, id, release)
    }

    @Test fun warningsDistinguishBasicGroupsSupergroupsChannelsAndRelease() {
        for (type in listOf("supergroup", "channel")) {
            group.put("type", type)
            user.put("status", "member")
            assertTrue(inspect().summary().contains("תמחק גם את הודעות המשתמש"))
            user.put("status", "kicked")
            val release = inspect(true).summary()
            assertTrue(release.contains("להצטרף מחדש"))
            assertTrue(release.contains("לא יחזור באופן אוטומטי"))
            assertFalse(release.contains("תמחק"))
        }
        group.put("type", "group")
        user.put("status", "member")
        assertFalse(inspect().summary().contains("תמחק"))
    }

    @Test fun invalidIdentityOrUncertainRightStopsReview() {
        assertThrows(ApiException::class.java) { inspect(id = 7) }
        admin.put("can_restrict_members", "true")
        assertThrows(ApiException::class.java) { inspect() }
        admin.put("can_restrict_members", true)
        admin.getJSONObject("user").put("id", 8)
        assertThrows(ApiException::class.java) { inspect() }
        admin.getJSONObject("user").put("id", 7)
        group.put("id", -101)
        assertThrows(ApiException::class.java) { inspect() }
    }

    @Test fun targetStatusMustMatchOperationAndRemainIdentical() {
        val initial = inspect()
        assertThrows(ApiException::class.java) { inspect(true) }
        for (status in listOf("administrator", "creator", "left", "restricted", "unknown", "kicked")) {
            user.put("status", status)
            assertThrows(ApiException::class.java) { inspect() }
        }
        assertTrue(inspect(true).release)
        user.put("status", "restricted").put("is_member", true)
        assertNotEquals(initial, inspect())
        user.getJSONObject("user").put("id", "42")
        assertThrows(ApiException::class.java) { inspect() }
    }
}
