package il.botdeck.app

import org.junit.Assert.*
import org.junit.Test

class ChatAccessTest {
    @Test fun privateAllowsPinAndSendButNotModeration() {
        val dm = ChatAccess(ChatKind.PRIVATE)
        assertTrue(dm.allows(ChatOp.PIN))
        assertTrue(dm.canSend(SendKind.TEXT))
        assertFalse(dm.allows(ChatOp.INVITE))
        assertFalse(dm.allows(ChatOp.TITLE))
        assertFalse(dm.allows(ChatOp.LEAVE))
        assertFalse(dm.copy(privateBlocked = true).canSend(SendKind.TEXT))
    }
    @Test fun memberAndAdminHaveDifferentPermissions() {
        val member = ChatAccess(ChatKind.SUPERGROUP, BotRole.MEMBER)
        val moderator = member.copy(role = BotRole.ADMIN, rights = setOf("can_restrict_members"))
        assertTrue(member.canSend(SendKind.TEXT))
        assertFalse(member.allows(ChatOp.BAN))
        assertTrue(moderator.allows(ChatOp.BAN))
        assertTrue(moderator.allows(ChatOp.UNBAN))
        assertTrue(moderator.allows(ChatOp.RESTRICT))
        assertFalse(moderator.allows(ChatOp.PIN))
        assertFalse(moderator.allows(ChatOp.INVITE))
        assertFalse(moderator.allows(ChatOp.PROMOTE))
        assertFalse(moderator.copy(kind = ChatKind.GROUP).allows(ChatOp.UNBAN))
        assertFalse(moderator.copy(kind = ChatKind.GROUP).allows(ChatOp.RESTRICT))
    }
    @Test fun channelPostingAndPinningRequireDifferentRights() {
        val poster = ChatAccess(ChatKind.CHANNEL, BotRole.ADMIN, setOf("can_post_messages"))
        val editor = poster.copy(rights = setOf("can_edit_messages"))
        assertTrue(poster.canSend(SendKind.PHOTO))
        assertFalse(poster.allows(ChatOp.PIN))
        assertFalse(editor.canSend(SendKind.TEXT))
        assertTrue(editor.allows(ChatOp.PIN))
        assertFalse(editor.allows(ChatOp.RESTRICT))
        assertFalse(poster.copy(directMessages = true).canSend(SendKind.TEXT))
    }
    @Test fun restrictAndUnknownFailClosed() {
        val restricted = ChatAccess(ChatKind.SUPERGROUP, BotRole.RESTRICTED,
            rights = setOf("can_send_photos"), memberWhenRestricted = true)
        assertTrue(restricted.canSend(SendKind.PHOTO))
        assertFalse(restricted.canSend(SendKind.TEXT))
        assertFalse(restricted.copy(memberWhenRestricted = false).canSend(SendKind.PHOTO))
        assertFalse(restricted.copy(role = BotRole.LEFT).canSend(SendKind.PHOTO))
        assertFalse(ChatAccess(ChatKind.UNKNOWN, BotRole.OWNER).allows(ChatOp.PROMOTE))
        val member = ChatAccess(ChatKind.GROUP, BotRole.MEMBER, defaultPermissions = emptySet())
        assertFalse(member.canSend(SendKind.TEXT))
        assertTrue(member.allows(ChatOp.LEAVE))
    }
    @Test fun deleteRespectsTimeOwnershipAndChatType() {
        val now = 200000L
        val group = ChatAccess(ChatKind.GROUP, BotRole.MEMBER)
        assertTrue(group.canDelete(true, now - 200, now, false, false))
        assertFalse(group.canDelete(false, now - 200, now, false, false))
        assertTrue(group.copy(role = BotRole.ADMIN).canDelete(false, now - 200, now, false, false))
        assertFalse(group.copy(kind = ChatKind.SUPERGROUP, role = BotRole.ADMIN).canDelete(false, now - 200, now, false, false))
        assertFalse(group.canDelete(true, now - 172800L, now, false, false))
        assertFalse(group.canDelete(true, now - 200, now, false, true))
        val dm = group.copy(kind = ChatKind.PRIVATE)
        assertFalse(dm.canDelete(false, now - 86400L, now, true, false))
        assertTrue(dm.canDelete(false, now - 86401L, now, true, false))
    }
}
