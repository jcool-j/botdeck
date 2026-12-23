package il.botdeck.app

import org.json.JSONArray
import org.json.JSONObject

internal data class MentionTarget(val id: Long, val name: String, val username: String?) {
    val insertion get() = username?.let { "@$it" } ?: name
    fun matches(query: String) = query in searchKey(name) || username?.lowercase()?.contains(query) == true
}

private val usernamePattern = Regex("[a-zA-Z0-9_]{1,32}")
private val unsafeName = Regex("[@\\p{Cc}\\p{Cf}]+")
private val reserved = setOf("all", "everyone", "here")

private fun target(id: Long, name: String, username: String): MentionTarget? {
    // Anonymous group administrators and channel posts can have synthetic sender IDs.
    if (id <= 0 || id == 1087968824L || id == 136817688L) return null
    val handle = username.takeIf { usernamePattern.matches(it) && it.lowercase() !in reserved }
    val label = name.replace(unsafeName, " ").trim().ifBlank { handle ?: return null }
    return MentionTarget(id, label, handle)
}

internal fun localMentions(messages: List<JSONObject>, botId: Long, threadId: Long): List<MentionTarget> {
    val seen = mutableSetOf<Long>()
    return messages.asReversed().mapNotNull { m ->
        val id = m.optLong("from_id")
        if (m.optLong("thread") != threadId || m.optLong("id") <= 0 || m.optBoolean("outgoing") ||
            m.optBoolean("service") || m.optBoolean("protected") || m.optBoolean("non_user_sender") ||
            id == botId || !seen.add(id)) null
        else target(id, m.optString("from"), m.optString("from_username"))
    }
}

internal fun administratorMentions(members: JSONArray): List<MentionTarget> =
    (0 until members.length()).mapNotNull { i ->
        val member = members.optJSONObject(i) ?: return@mapNotNull null
        val user = member.optJSONObject("user") ?: return@mapNotNull null
        if (member.optBoolean("is_anonymous") || user.optBoolean("is_bot") ||
            member.optString("status") !in setOf("creator", "administrator")) null
        else target(user.optLong("id"), userName(user), user.optString("username"))
    }

internal fun ChatAccess.supportsMentions() =
    kind in setOf(ChatKind.GROUP, ChatKind.SUPERGROUP) && canSend(SendKind.TEXT) && !protectedChat

internal data class MentionQuery(val start: Int, val end: Int, val key: String)

internal fun mentionQuery(text: CharSequence, cursor: Int): MentionQuery? {
    if (cursor !in 1..text.length) return null
    fun part(c: Char) = c.isLetterOrDigit() || c == '_' || c.category == CharCategory.NON_SPACING_MARK
    var at = cursor - 1
    while (at >= 0 && part(text[at])) at--
    if (at < 0 || text[at] != '@' || (at > 0 && !text[at - 1].isWhitespace() && text[at - 1] !in "([{,:;")) return null
    var end = cursor
    while (end < text.length && part(text[end])) end++
    val key = searchKey(text.subSequence(at + 1, cursor).toString())
    return if (key in reserved) null else MentionQuery(at, end, key)
}

// Kotlin string indices and Bot API MessageEntity offsets both count UTF-16 units.
internal data class MentionLink(val id: Long, val start: Int, val label: String) {
    val end get() = start + label.length
    fun changed(at: Int, removed: Int, inserted: Int): MentionLink? = when {
        at + removed <= start -> copy(start = start + inserted - removed)
        at >= end -> this
        else -> null // Editing any part of the label revokes the link.
    }

    fun entity() = JSONObject().put("type", "text_link").put("url", "tg://user?id=$id")
        .put("offset", start).put("length", label.length)
}

internal fun mentionLinks(text: String, entities: JSONArray?): List<MentionLink> {
    if (entities == null) return emptyList()
    return (0 until entities.length()).mapNotNull { i ->
        val entity = entities.optJSONObject(i) ?: return@mapNotNull null
        val id = when (entity.optString("type")) {
            "text_mention" -> entity.optJSONObject("user")?.optLong("id")
            "text_link" -> entity.optString("url").takeIf { it.startsWith("tg://user?id=") }
                ?.substringAfter("tg://user?id=")?.toLongOrNull()
            else -> null
        } ?: return@mapNotNull null
        val start = entity.optInt("offset", -1)
        val length = entity.optInt("length")
        if (id <= 0 || start !in text.indices || length !in 1..(text.length - start)) null
        else MentionLink(id, start, text.substring(start, start + length))
    }
}
