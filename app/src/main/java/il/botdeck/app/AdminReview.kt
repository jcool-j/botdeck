package il.botdeck.app

import org.json.JSONObject

internal fun promotionRights(kind: ChatKind) = listOf(
    "can_manage_chat" to "ניהול הצ'אט", "can_delete_messages" to "מחיקת הודעות",
    "can_manage_video_chats" to "ניהול שיחות וידאו", "can_restrict_members" to "חסימה והגבלה",
    "can_promote_members" to "קידום מנהלים", "can_change_info" to "שינוי מידע", "can_invite_users" to "הזמנת משתמשים",
    "can_post_stories" to "פרסום סטוריז", "can_edit_stories" to "עריכת סטוריז", "can_delete_stories" to "מחיקת סטוריז"
) + if (kind == ChatKind.CHANNEL) listOf("can_post_messages" to "פרסום בערוץ", "can_edit_messages" to "עריכה והצמדה",
    "can_manage_direct_messages" to "ניהול הודעות ישירות") else listOf("can_pin_messages" to "הצמדת הודעות",
    "can_manage_topics" to "ניהול נושאים", "can_manage_tags" to "ניהול תגיות")

// These are the complete per-chat fields returned by json_store_administrator_rights
// in Telegram's Bot API server. Unlike a patch, promoteChatMember replaces the flags.
internal fun adminFields(kind: ChatKind) = promotionRights(kind).toMap() + mapOf(
    "can_send_welcome_messages" to "ניהול הודעות קבלת פנים",
    "is_anonymous" to "ניהול אנונימי"
)

internal data class AdminIdentity(
    val id: Long, val name: String, val username: String, val bot: Boolean, val title: String?,
    val editable: Boolean, val rights: Map<String, Boolean>
)

internal data class AdminReview(
    val chatId: Long, val chatName: String, val kind: ChatKind, val forum: Boolean,
    val bot: AdminIdentity, val target: AdminIdentity
) {
    val fields get() = adminFields(kind)
    val identities get() = listOf(
        managementIdentity("בוט", bot.name, bot.id),
        managementIdentity(if (kind == ChatKind.CHANNEL) "ערוץ" else "קבוצה", chatName, chatId),
        managementIdentity("מנהל", target.name, target.id)
    ).joinToString("\n\n")

    // Anonymity is a property of the target, not a right to grant. Keep the
    // implied management bit set so this editor can never demote a user.
    fun changeable(key: String) = key != "is_anonymous" && key != "can_manage_chat" && bot.rights[key] == true
    fun labels(keys: Collection<String>) = fields.filterKeys { it in keys }.values.joinToString(" · ")
    val existing get() = labels(target.rights.filterValues { it }.keys)
    val ungrantable get() = target.rights.filter { (key, enabled) ->
        enabled && key != "is_anonymous" && bot.rights[key] != true
    }.keys

    private fun params() = JSONObject().put("chat_id", chatId).put("user_id", target.id)

    fun editPayload(changes: Map<String, Boolean>): JSONObject {
        if (ungrantable.isNotEmpty()) throw ApiException("הבוט אינו יכול לשמר את כל ההרשאות הקיימות")
        if (changes.isEmpty()) throw ApiException("לא נבחר שינוי בהרשאות")
        if (changes.any { (key, value) -> !changeable(key) || target.rights[key] == value })
            throw ApiException("נבחרה הרשאה שהבוט אינו יכול לשנות")
        val result = params()
        for ((key, value) in target.rights) result.put(key, changes[key] ?: value)
        check(result.getBoolean("can_manage_chat"))
        return result
    }

    fun demotionPayload() = params().apply { fields.keys.forEach { put(it, false) } }
}

private fun invalidAdmin(): Nothing = throw ApiException("לא ניתן לאמת את הזהות ואת כל ההרשאות. הפעולה נעצרה")

internal fun JSONObject.matchesAdminUser(id: Long): Boolean {
    val user = optJSONObject("user") ?: return false
    return (user.opt("id") is Long || user.opt("id") is Int) && user.optLong("id") == id
}

private fun adminIdentity(member: JSONObject, id: Long, kind: ChatKind, self: Boolean): AdminIdentity {
    if (member.opt("status") != "administrator" || !member.matchesAdminUser(id)) invalidAdmin()
    val user = member.getJSONObject("user")
    val bot = user.opt("is_bot") as? Boolean ?: invalidAdmin()
    val editable = member.opt("can_be_edited") as? Boolean ?: invalidAdmin()
    if (self && !bot) invalidAdmin()
    if (!self && !editable) throw ApiException("לבוט אין הרשאה לערוך את המנהל הזה")
    if ((user.opt("first_name") as? String).isNullOrBlank()) invalidAdmin()
    val flags = adminFields(kind).mapValues { (key, _) -> member.opt(key) as? Boolean ?: invalidAdmin() }
    val metadata = setOf("status", "user", "custom_title", "can_be_edited", "can_manage_voice_chats")
    if (member.keys().asSequence().any { it !in flags && it !in metadata }) invalidAdmin()
    // The server also emits the old voice-chat alias. Never pass it back alongside the new flag.
    if (member.has("can_manage_voice_chats") && member.opt("can_manage_voice_chats") != flags["can_manage_video_chats"])
        invalidAdmin()
    if (flags["can_manage_chat"] != true) invalidAdmin()
    if (self && flags["can_promote_members"] != true) throw ApiException("לבוט אין עוד הרשאה למינוי מנהלים")
    return AdminIdentity(id, userName(user), user.optString("username"), bot,
        if (member.has("custom_title")) member.opt("custom_title") as? String ?: invalidAdmin() else null,
        editable, flags)
}

internal fun reviewAdmin(client: TelegramApi, botId: Long, chatId: Long, userId: Long, expected: ChatKind): AdminReview {
    if (botId <= 0 || chatId >= 0 || userId <= 0 || botId == userId) invalidAdmin()
    val chat = client.callObj("getChat", JSONObject().put("chat_id", chatId))
    val kind = when (chat.opt("type")) {
        "supergroup" -> ChatKind.SUPERGROUP
        "channel" -> ChatKind.CHANNEL
        else -> invalidAdmin()
    }
    if (kind != expected || (chat.opt("id") !is Long && chat.opt("id") !is Int) || chat.optLong("id") != chatId ||
        (chat.has("is_direct_messages") && chat.opt("is_direct_messages") != false)) invalidAdmin()
    val title = (chat.opt("title") as? String)?.takeIf { it.isNotBlank() } ?: invalidAdmin()
    fun member(id: Long) = client.callObj("getChatMember", JSONObject().put("chat_id", chatId).put("user_id", id))
    val bot = adminIdentity(member(botId), botId, kind, true)
    val target = adminIdentity(member(userId), userId, kind, false)
    return AdminReview(chatId, title, kind, chat.optBoolean("is_forum"), bot, target)
}
