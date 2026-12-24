package il.botdeck.app

import org.json.JSONObject

private fun keysTrue(json: JSONObject) = json.keys().asSequence().filter { json.opt(it) == true }.toSet()

internal fun fetchChatAccess(client: TelegramApi, bot: JSONObject, chat: JSONObject, target: SendScope? = null): ChatAccess {
    val cid = chat.optLong("id")
    val full = client.callObj("getChat", JSONObject().put("chat_id", cid))
    if (target != null && (full.optLong("id") != target.chat ||
            full.optString("type") != chat.optString("type") || full.isForum() != chat.isForum() ||
            (target.topic > 0 && !full.isForum()))) throw ApiException("הצ׳אט או הנושא השתנו")
    val kind = when (full.optString("type")) {
        "private" -> ChatKind.PRIVATE; "group" -> ChatKind.GROUP; "supergroup" -> ChatKind.SUPERGROUP
        "channel" -> ChatKind.CHANNEL; else -> ChatKind.UNKNOWN
    }
    val managed = kind in setOf(ChatKind.GROUP, ChatKind.SUPERGROUP, ChatKind.CHANNEL)
    fun JSONObject.matchesId(id: Long) = (opt("id") is Int || opt("id") is Long) && optLong("id") == id
    if ((managed || cid < 0) && (!managed || !full.matchesId(cid) ||
            full.optString("type") != chat.optString("type") ||
            (full.has("is_direct_messages") && full.opt("is_direct_messages") !is Boolean)))
        throw ApiException("לא ניתן לאמת את זהות הצ׳אט")
    val self = if (!managed) JSONObject() else {
        val botId = bot.getLong("id")
        val member = client.callObj("getChatMember", JSONObject().put("chat_id", cid).put("user_id", botId))
        val user = member.optJSONObject("user")
        if (user == null || !user.matchesId(botId) || user.opt("is_bot") != true ||
            member.keys().asSequence().any { it.startsWith("can_") && member.opt(it) !is Boolean } ||
            (member.optString("status") == "restricted" && member.opt("is_member") !is Boolean))
            throw ApiException("לא ניתן לאמת את הרשאות הבוט")
        member
    }
    val role = when (self.optString("status")) {
        "creator" -> BotRole.OWNER; "administrator" -> BotRole.ADMIN; "member" -> BotRole.MEMBER
        "restricted" -> BotRole.RESTRICTED; "left" -> BotRole.LEFT; "kicked" -> BotRole.BANNED
        else -> BotRole.UNKNOWN
    }
    val reactions = full.optJSONArray("available_reactions")?.let { values ->
        (0 until values.length()).mapNotNull { values.optJSONObject(it)?.optString("emoji") }.filter { it.isNotEmpty() }.toSet()
    }
    return ChatAccess(kind, role, keysTrue(self), full.optJSONObject("permissions")?.let { permissions ->
            if (!permissions.has("can_react_to_messages") && permissions.opt("can_send_messages") == true)
                keysTrue(permissions) + "can_react_to_messages" else keysTrue(permissions)
        },
        self.optBoolean("is_member"), chat.optBoolean("bot_blocked"), full.optBoolean("has_protected_content"),
        reactions, full.optBoolean("is_direct_messages"))
}
