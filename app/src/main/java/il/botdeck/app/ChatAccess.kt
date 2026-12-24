package il.botdeck.app

/** Telegram remains the authority; this is a fail-closed client policy for supported chats. */
internal enum class ChatKind { PRIVATE, GROUP, SUPERGROUP, CHANNEL, UNKNOWN }
internal enum class BotRole { OWNER, ADMIN, MEMBER, RESTRICTED, LEFT, BANNED, UNKNOWN }
internal enum class ChatOp { INFO, TITLE, INVITE, BAN, UNBAN, RESTRICT, PROMOTE, PIN, LEAVE }
internal enum class SendKind(val permission: String) {
    TEXT("can_send_messages"), PHOTO("can_send_photos"), DOCUMENT("can_send_documents"),
    VIDEO("can_send_videos"), VIDEO_NOTE("can_send_video_notes"), AUDIO("can_send_audios"), VOICE("can_send_voice_notes"),
    POLL("can_send_polls"), OTHER("can_send_other_messages"), REACTION("can_react_to_messages")
}
internal data class ChatAccess(
    val kind: ChatKind, val role: BotRole = BotRole.UNKNOWN, val rights: Set<String> = emptySet(),
    val defaultPermissions: Set<String>? = null, val memberWhenRestricted: Boolean = false,
    val privateBlocked: Boolean = false, val protectedChat: Boolean = false,
    val allowedReactions: Set<String>? = null, val directMessages: Boolean = false
) {
    private val admin get() = role == BotRole.OWNER || role == BotRole.ADMIN
    private val group get() = kind == ChatKind.GROUP || kind == ChatKind.SUPERGROUP
    private val managedChat get() = group || kind == ChatKind.CHANNEL
    val present get() = admin || role == BotRole.MEMBER ||
        (role == BotRole.RESTRICTED && memberWhenRestricted)

    fun hasRight(right: String): Boolean = role == BotRole.OWNER || role == BotRole.ADMIN && right in rights

    fun allows(op: ChatOp): Boolean = !directMessages && when (op) {
        ChatOp.INFO -> true
        ChatOp.TITLE -> managedChat && hasRight("can_change_info")
        ChatOp.INVITE -> managedChat && hasRight("can_invite_users")
        ChatOp.BAN -> managedChat && hasRight("can_restrict_members")
        ChatOp.UNBAN -> kind in setOf(ChatKind.SUPERGROUP, ChatKind.CHANNEL) && hasRight("can_restrict_members")
        ChatOp.RESTRICT -> kind == ChatKind.SUPERGROUP && hasRight("can_restrict_members")
        ChatOp.PROMOTE -> kind in setOf(ChatKind.SUPERGROUP, ChatKind.CHANNEL) && hasRight("can_promote_members")
        ChatOp.PIN -> when (kind) {
            ChatKind.PRIVATE -> !privateBlocked && role != BotRole.LEFT
            ChatKind.GROUP, ChatKind.SUPERGROUP -> hasRight("can_pin_messages")
            ChatKind.CHANNEL -> hasRight("can_edit_messages")
            else -> false
        }
        ChatOp.LEAVE -> managedChat && present && role != BotRole.OWNER
    }

    fun canSend(action: SendKind): Boolean {
        if (directMessages) return false // Topic-aware channel DMs are not implemented.
        return when (kind) {
            ChatKind.PRIVATE -> !privateBlocked && role != BotRole.LEFT
            ChatKind.CHANNEL -> if (action == SendKind.REACTION) present else hasRight("can_post_messages")
            ChatKind.GROUP, ChatKind.SUPERGROUP -> when {
                admin -> true
                !present -> false
                role == BotRole.RESTRICTED -> action.permission in rights
                else -> defaultPermissions == null || action.permission in defaultPermissions
            }
            else -> false
        }
    }

    val canDeleteOthers get() = !directMessages && when (kind) {
        ChatKind.GROUP -> admin
        ChatKind.SUPERGROUP, ChatKind.CHANNEL -> hasRight("can_delete_messages")
        else -> false
    }

    fun canDelete(own: Boolean, date: Long, now: Long, dice: Boolean, undeletable: Boolean): Boolean {
        if (directMessages || date <= 0 || now - date !in 0 until 172800L || undeletable) return false
        return when (kind) {
            ChatKind.PRIVATE -> !privateBlocked && role != BotRole.LEFT && (!dice || now - date > 86400L)
            ChatKind.GROUP, ChatKind.SUPERGROUP -> canDeleteOthers || present && own
            ChatKind.CHANNEL -> canDeleteOthers || own && hasRight("can_post_messages")
            else -> false
        }
    }
}
