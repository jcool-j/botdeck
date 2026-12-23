package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BotUpdatesTest {
    @Test fun throttlesFailuresWithoutShorteningServerDelay() {
        assertEquals(listOf(2, 4, 8, 16, 32, 60, 60), (0..6).map { retrySeconds(it, null) })
        assertEquals(120, retrySeconds(0, 120))
    }

    @Test fun onlyKeepsChatListFields() {
        val full = JSONObject("""{"id":-1000000000001,"type":"supergroup","title":"בדיקה","invite_link":"secret",
            "pinned_message":{"text":"secret"},"bio":"secret","location":{"address":"secret"},"bot_blocked":true}""")
        val summary = chatSummary(full)
        assertFalse(summary.toString().contains("secret"))
        assertEquals(-1000000000001L, summary.getLong("id"))
        assertEquals("בדיקה", chatTitle(summary))
        assertTrue(summary.getBoolean("bot_blocked"))
    }

    @Test fun videoNotesAndRegularVideosHaveSeparateRights() {
        val access = ChatAccess(ChatKind.GROUP, BotRole.MEMBER, defaultPermissions = setOf("can_send_videos"))
        assertTrue(access.canSend(SendKind.VIDEO))
        assertFalse(access.canSend(SendKind.VIDEO_NOTE))
    }
}
