package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection

internal fun adminFixture(self: Boolean, channel: Boolean = false): JSONObject {
    val member = JSONObject("""{"status":"administrator","can_manage_chat":true,"can_delete_messages":false,
        "can_manage_video_chats":false,"can_restrict_members":false,"can_change_info":false,"can_invite_users":false,
        "can_manage_voice_chats":false,"can_post_stories":false,"can_edit_stories":false,
        "can_delete_stories":false,"can_send_welcome_messages":true}""")
        .put("is_anonymous", !self).put("can_be_edited", !self).put("can_promote_members", self)
        .put("user", JSONObject().put("id", if (self) 7 else 42).put("is_bot", self)
            .put("first_name", if (self) "Fixture" else "דנה"))
    return if (channel) member.put("can_post_messages", self).put("can_edit_messages", false)
        .put("can_manage_direct_messages", false)
    else member.put("can_pin_messages", self).put("can_manage_tags", false).put("can_manage_topics", false)
}

class AdminReviewTest {
    private var bot = adminFixture(true)
    private var target = adminFixture(false)
    private fun inspect(kind: ChatKind = ChatKind.SUPERGROUP): AdminReview {
        val api = TelegramApi("7:fixture") { url ->
            object : HttpURLConnection(url) {
                private val output = java.io.ByteArrayOutputStream()
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getOutputStream() = output
                override fun getInputStream(): java.io.InputStream {
                    val request = JSONObject(output.toString("UTF-8"))
                    assertEquals(-100, request.getInt("chat_id"))
                    val value = when (url.path.substringAfterLast('/')) {
                        "getChat" -> JSONObject().put("id", -100).put("title", "דוגמה").put("type", kind.name.lowercase())
                        "getChatMember" -> if (request.getInt("user_id") == 7) bot else target
                        else -> error("Unexpected write")
                    }
                    return JSONObject().put("ok", true).put("result", value).toString().byteInputStream()
                }
            }
        }
        return reviewAdmin(api, 7, -100, 42, kind)
    }

    @Test fun completePayloadOnlyChangesTheSelectedFlagAndCannotDemote() {
        for (channel in listOf(false, true)) {
            bot = adminFixture(true, channel)
            target = adminFixture(false, channel)
            val snapshot = inspect(if (channel) ChatKind.CHANNEL else ChatKind.SUPERGROUP)
            val key = if (channel) "can_post_messages" else "can_pin_messages"
            val payload = snapshot.editPayload(mapOf(key to true))
            assertEquals(17, payload.length())
            assertEquals(-100L, payload.getLong("chat_id"))
            assertEquals(42L, payload.getLong("user_id"))
            for (name in snapshot.fields.keys)
                assertEquals(name, if (name == key) true else target.getBoolean(name), payload.getBoolean(name))
            assertFalse(payload.has("can_manage_voice_chats"))
            assertFalse(payload.has("can_be_edited"))
            assertFalse(payload.has("message_thread_id"))
            assertThrows(ApiException::class.java) { snapshot.editPayload(emptyMap()) }
            for (change in listOf("can_manage_chat" to false, "is_anonymous" to false, "can_delete_messages" to true,
                    "can_future_right" to true, key to false))
                assertThrows(ApiException::class.java) { snapshot.editPayload(mapOf(change)) }
            assertTrue(snapshot.fields.keys.all { !snapshot.demotionPayload().getBoolean(it) })
        }
    }

    @Test fun missingUnknownOrContradictoryFlagsAndProtectedTargetsStopReview() {
        for (change in listOf<(JSONObject) -> Unit>(
            { it.remove("can_send_welcome_messages") }, { it.remove("is_anonymous") },
            { it.remove("can_manage_tags") }, { it.put("can_manage_voice_chats", true) },
            { it.put("can_new_privilege", true) }, { it.put("can_pin_messages", "true") },
            { it.put("can_be_edited", "true") }, { it.put("can_be_edited", false) },
            { it.put("status", "creator") }, { it.getJSONObject("user").put("id", 43) }
        )) {
            target = adminFixture(false).also(change)
            assertThrows(ApiException::class.java) { inspect() }
        }
    }

    @Test fun changedRightsAreDetectedEvenWhenTheTargetStillHasTheSameRole() {
        val initial = inspect()
        bot.put("can_pin_messages", false)
        assertNotEquals(initial, inspect())
        bot = adminFixture(true)
        target.put("can_send_welcome_messages", false)
        assertNotEquals(initial, inspect())
        target = adminFixture(false).put("can_restrict_members", true)
        assertThrows(ApiException::class.java) { inspect().editPayload(mapOf("can_pin_messages" to true)) }
        bot.put("can_promote_members", false)
        assertThrows(ApiException::class.java) { inspect() }
    }
}
