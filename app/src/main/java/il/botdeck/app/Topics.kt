package il.botdeck.app

import org.json.JSONObject

internal fun JSONObject.isForum() = optString("type") == "supergroup" && optBoolean("is_forum")

// Ordinary replies can have a message_thread_id too. Only route actual forum topics.
internal fun forumThread(message: JSONObject): Long {
    val chat = message.optJSONObject("chat") ?: return 0
    if (chat.optString("type") != "supergroup") return 0
    if (!message.optBoolean("is_topic_message") && !message.has("forum_topic_created") &&
        !message.has("forum_topic_edited")) return 0
    val id = message.optLong("message_thread_id")
    return if (id > 0) id else if (message.has("forum_topic_created")) message.optLong("message_id") else 0
}

internal fun JSONObject.withThread(threadId: Long) = apply {
    if (threadId > 0) put("message_thread_id", threadId)
}

internal fun topicLabels(messages: List<JSONObject>): Map<Long, String> {
    val topics = linkedMapOf(0L to "כללי")
    for (message in messages) {
        val id = message.optLong("thread")
        if (id <= 0) continue
        val name = message.optString("topic_name").trim().replace('\n', ' ')
            .filterNot { it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
        if (name.isNotBlank()) topics[id] = "$name · ‎#$id"
        else topics.putIfAbsent(id, "נושא ‎#$id")
    }
    return topics
}
