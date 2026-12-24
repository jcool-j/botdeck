package il.botdeck.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MentionsTest {
    @Test fun boundaryCursorAndHebrewMatching() {
        for (s in listOf("a@b", "@all", "@everyone", "@@", "סוף @שם ")) assertNull(mentionQuery(s, s.length))
        assertEquals(MentionQuery(3, 9, "yu"), mentionQuery("🎈 @Yuval כאן", 6))
        assertEquals("דנה", mentionQuery("@דָנָה", 6)?.key)
        assertFalse(ChatAccess(ChatKind.PRIVATE).supportsMentions())
        assertFalse(ChatAccess(ChatKind.GROUP, BotRole.LEFT).supportsMentions())
        assertFalse(ChatAccess(ChatKind.GROUP, BotRole.ADMIN, protectedChat = true).supportsMentions())
    }

    @Test fun legacyRecordsSkipProtectedAnonymousAndDuplicateSenders() {
        val base = JSONObject("""{"id":1,"from":"שם","from_id":44}""")
        val hidden = listOf("protected", "non_user_sender", "service", "outgoing").mapIndexed { index, key ->
            JSONObject(base.toString()).put("from_id", 100 + index).put(key, true)
        }
        val candidates = localMentions(hidden + base + base + JSONObject(base.toString()).put("from_id", 1087968824), 7, 0)
        assertEquals(listOf(MentionTarget(44, "שם", null)), candidates)
    }

    @Test fun restoredEditLinksKeepOnlyIdAndExactRange() {
        val raw = JSONArray("""[{"type":"text_mention","user":{"id":77,"first_name":"ignored"},"offset":3,"length":3}]""")
        val link = mentionLinks("🎈 דנה", raw).single()
        assertEquals(MentionLink(77, 3, "דנה"), link)
        assertEquals(5, link.changed(0, 0, 2)?.start)
        assertNull(link.changed(4, 1, 0))
        assertEquals(listOf(link), mentionLinks("🎈 דנה", JSONArray().put(link.entity())))
        assertFalse(link.entity().has("user"))
    }
}
