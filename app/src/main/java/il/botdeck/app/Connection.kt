package il.botdeck.app

internal enum class Connection(val label: String) {
    CONNECTING("מתחבר…"), ONLINE("מחובר"), NETWORK("אין חיבור · מנסה שוב"),
    RATE_LIMIT("המתנה לפי בקשת טלגרם"), WEBHOOK("שרת עדכונים פעיל · המשיכה מושהית"),
    CONFLICT("חיבור אחר מושך עדכונים"), TOKEN("הטוקן נדחה · נדרש חיבור מחדש"),
    STORAGE("שמירת העדכון נכשלה · מנסה שוב")
}

internal data class PollStatus(val state: Connection, val retrySeconds: Int = 0) {
    val label get() = if (state == Connection.RATE_LIMIT) "${state.label} · $retrySeconds שניות" else state.label
}

internal fun pollFailure(e: Exception, failures: Int): PollStatus {
    val api = e as? ApiException
    val state = when (api?.code) {
        401, 404 -> Connection.TOKEN
        409 -> if (api.message.orEmpty().contains("webhook", true)) Connection.WEBHOOK else Connection.CONFLICT
        429 -> Connection.RATE_LIMIT
        else -> if (e is IllegalStateException) Connection.STORAGE else Connection.NETWORK
    }
    return PollStatus(state, retrySeconds(failures, api?.retryAfter))
}
