package il.botdeck.app

import org.json.JSONObject

// Keep untrusted names on a single line, isolated from the independently rendered IDs.
internal fun managementIdentity(label: String, name: String, id: Long): String {
    val clean = name.replace(Regex("[\\p{Cc}\\p{Zl}\\p{Zp}\\u061c\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]"), " ")
    return "$label: \u2068$clean\u2069\nמזהה: \u2066$id\u2069"
}

/** Transient values for one explicitly entered ID. Neither the user nor the lookup is stored. */
internal data class BanReview(
    val botId: Long, val chatId: Long, val userId: Long, val release: Boolean,
    val botName: String, val chatName: String, val userName: String,
    val kind: ChatKind, val role: BotRole, val status: String
) {
    val action get() = if (release) "שחרור חסימה" else "חסימת משתמש"
    fun summary(): String {
        val group = if (kind == ChatKind.CHANNEL) "ערוץ" else "קבוצה"
        val effect = when {
            release -> "שחרור החסימה יאפשר למשתמש להצטרף מחדש. הוא לא יחזור באופן אוטומטי."
            kind == ChatKind.SUPERGROUP || kind == ChatKind.CHANNEL ->
                "החסימה תסיר את המשתמש ותמחק גם את הודעות המשתמש. שחרור החסימה לא ישחזר אותן."
            else -> "המשתמש יוסר מהקבוצה."
        }
        return listOf(managementIdentity("בוט", botName, botId), managementIdentity(group, chatName, chatId),
            managementIdentity("משתמש", userName, userId), effect).joinToString("\n\n")
    }
}

internal fun reviewBan(client: TelegramApi, botId: Long, chatId: Long, userId: Long, release: Boolean): BanReview {
    fun invalid(): Nothing = throw ApiException("לא ניתן לאמת את הבוט, השיחה או המשתמש. הפעולה נעצרה")
    fun JSONObject.matches(id: Long) = (opt("id") is Long || opt("id") is Int) && optLong("id") == id
    fun member(id: Long) = client.callObj("getChatMember", JSONObject().put("chat_id", chatId).put("user_id", id))
    fun identity(data: JSONObject, id: Long): JSONObject {
        val user = data.optJSONObject("user") ?: invalid()
        if (!user.matches(id) || user.opt("is_bot") !is Boolean ||
            (user.opt("first_name") as? String).isNullOrBlank()) invalid()
        return user
    }
    if (botId <= 0 || chatId >= 0 || userId <= 0 || userId == botId) invalid()
    val chat = client.callObj("getChat", JSONObject().put("chat_id", chatId))
    val kind = when (chat.optString("type")) {
        "group" -> ChatKind.GROUP
        "supergroup" -> ChatKind.SUPERGROUP
        "channel" -> ChatKind.CHANNEL
        else -> invalid()
    }
    val title = (chat.opt("title") as? String)?.takeIf { it.isNotBlank() } ?: invalid()
    if (!chat.matches(chatId) || chat.has("is_direct_messages") && chat.opt("is_direct_messages") != false) invalid()
    val self = member(botId)
    val bot = identity(self, botId)
    if (bot.opt("is_bot") != true) invalid()
    val role = when (self.optString("status")) {
        "creator" -> BotRole.OWNER
        "administrator" -> BotRole.ADMIN
        else -> BotRole.UNKNOWN
    }
    val rights = if (self.opt("can_restrict_members") == true) setOf("can_restrict_members") else emptySet()
    if (!ChatAccess(kind, role, rights).allows(if (release) ChatOp.UNBAN else ChatOp.BAN))
        throw ApiException("אין לבוט הרשאה מתאימה. הפעולה נעצרה")
    val target = member(userId)
    val user = identity(target, userId)
    val status = target.optString("status")
    val eligible = if (release) status == "kicked" else status == "member" ||
        status == "restricted" && target.opt("is_member") == true
    if (!eligible) throw ApiException("מעמד המשתמש אינו מתאים לפעולה. הפעולה נעצרה")
    return BanReview(botId, chatId, userId, release, userName(bot), title, userName(user), kind, role, status)
}
