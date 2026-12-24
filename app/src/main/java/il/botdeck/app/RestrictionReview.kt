package il.botdeck.app

import org.json.JSONObject

private val messagingPermissions = SendKind.entries.map { it.permission }.toSet() + "can_add_web_page_previews"
private val otherPermissions = setOf("can_edit_tag", "can_change_info", "can_invite_users",
    "can_pin_messages", "can_manage_topics")
private val restrictionPermissions = messagingPermissions + otherPermissions
private const val LEGACY_MEDIA = "can_send_media_messages"
private val mediaPermissions = listOf(SendKind.AUDIO, SendKind.DOCUMENT, SendKind.PHOTO,
    SendKind.VIDEO, SendKind.VIDEO_NOTE, SendKind.VOICE)

internal data class RestrictionReview(
    val botId: Long, val botName: String, val chatId: Long, val chatName: String,
    val userId: Long, val userName: String, val status: String, val release: Boolean,
    val permissions: Map<String, Boolean>, val defaults: Map<String, Boolean>, val untilDate: Long
) {
    val action get() = if (release) "איפוס הגבלות אישיות" else "השתקת משתמש"

    fun summary(): String {
        val statusLabel = if (status == "restricted") "חבר עם הגבלות אישיות" else "חבר רגיל"
        val end = if (untilDate == 0L) "ללא מועד סיום" else
            java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", java.util.Locale.ROOT).format(java.util.Date(untilDate * 1000))
        val effect = if (release) "כל ההגבלות האישיות, כולל הגבלות שאינן קשורות להודעות, יוסרו. לאחר מכן יחולו הרשאות ברירת המחדל של הקבוצה."
            else "המשתמש לא יוכל לשלוח הודעות או להגיב. יתר ההרשאות יישמרו. מועד סיום ההגבלה: $end."
        return listOf(managementIdentity("בוט", botName, botId), managementIdentity("קבוצה", chatName, chatId),
            managementIdentity("משתמש", userName, userId), "מצב נוכחי: $statusLabel", effect).joinToString("\n\n")
    }

    fun payload(now: Long = System.currentTimeMillis() / 1000): JSONObject {
        // Telegram treats durations below 30 seconds or beyond 366 days as indefinite.
        // Never extend an existing temporary restriction accidentally.
        if (!release && untilDate != 0L && untilDate - now !in 60L..(366L * 86400L))
            throw ApiException("מועד ההגבלה השתנה או קרוב לסיום. יש לפתוח מחדש את הפעולה")
        val data = JSONObject()
        restrictionPermissions.forEach { data.put(it, release || it in otherPermissions && permissions[it] == true) }
        return JSONObject().put("chat_id", chatId).put("user_id", userId)
            .put("permissions", data).put("use_independent_chat_permissions", true)
            .put("until_date", if (release) 0L else untilDate)
    }
}

internal fun reviewRestriction(client: TelegramApi, botId: Long, chatId: Long, userId: Long,
                               release: Boolean): RestrictionReview {
    fun invalid(): Nothing = throw ApiException("לא ניתן לאמת את הבוט, הקבוצה או ההגבלות. הפעולה נעצרה")
    fun JSONObject.matches(id: Long) = (opt("id") is Long || opt("id") is Int) && optLong("id") == id
    if (botId <= 0 || chatId >= 0 || userId <= 0 || userId == botId) invalid()
    val chat = client.callObj("getChat", JSONObject().put("chat_id", chatId))
    if (!chat.matches(chatId) || chat.opt("type") != "supergroup" ||
        chat.has("is_direct_messages") && chat.opt("is_direct_messages") != false) invalid()
    val chatName = (chat.opt("title") as? String)?.takeIf { it.isNotBlank() } ?: invalid()
    fun member(id: Long) = client.callObj("getChatMember", JSONObject().put("chat_id", chatId).put("user_id", id))
    fun checkedUser(member: JSONObject, id: Long): JSONObject {
        val user = member.optJSONObject("user") ?: invalid()
        if (!user.matches(id) || user.opt("is_bot") !is Boolean ||
            (user.opt("first_name") as? String).isNullOrBlank()) invalid()
        return user
    }
    val self = member(botId)
    val bot = checkedUser(self, botId)
    if (bot.opt("is_bot") != true) invalid()
    if (self.opt("status") != "creator" &&
        !(self.opt("status") == "administrator" && self.opt("can_restrict_members") == true))
        throw ApiException("אין לבוט הרשאה מתאימה. הפעולה נעצרה")
    val target = member(userId)
    val user = checkedUser(target, userId)
    val status = target.optString("status")
    val restricted = status == "restricted" && target.opt("is_member") == true
    if ((release && !restricted) || (!release && status != "member" && !restricted))
        throw ApiException("מעמד המשתמש אינו מתאים לפעולה. הפעולה נעצרה")

    fun flags(source: JSONObject, allRequired: Boolean): Map<String, Boolean> {
        if (source.keys().asSequence().any {
                it.startsWith("can_") && it != LEGACY_MEDIA && it !in restrictionPermissions
            }) invalid()
        fun flag(key: String): Boolean {
            if (source.has(key)) return source.opt(key) as? Boolean ?: invalid()
            if (allRequired) invalid()
            return when (key) {
                "can_edit_tag", "can_manage_topics" -> flag("can_pin_messages")
                "can_react_to_messages" -> flag("can_send_messages")
                else -> false
            }
        }
        val values = restrictionPermissions.associateWith(::flag)
        // Bot API Client::json_store_permissions also emits this legacy OR for
        // both ChatFullInfo and ChatMemberRestricted. Never grant or send it.
        if (source.has(LEGACY_MEDIA) &&
            source.opt(LEGACY_MEDIA) != mediaPermissions.any { values[it.permission] == true }) invalid()
        return values
    }
    val defaults = flags(chat.optJSONObject("permissions") ?: invalid(), false)
    val baseline = if (restricted) flags(target, true) else defaults
    val until = if (restricted) {
        if (target.opt("until_date") !is Int && target.opt("until_date") !is Long) invalid()
        target.optLong("until_date").takeIf { it >= 0 } ?: invalid()
    } else 0L
    return RestrictionReview(botId, userName(bot), chatId, chatName, userId, userName(user),
        status, release, baseline, defaults, until)
}
