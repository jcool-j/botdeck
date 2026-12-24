package il.botdeck.app

/** These rows describe the existing actions. They never authorize a write. */
internal data class ManagementRow(val label: String, val available: Boolean?, val reason: String) {
    val status get() = when (available) {
        true -> "זמין"
        false -> "חסום"
        null -> "לא ידוע"
    } + if (reason.isBlank()) "" else " · $reason"
}

internal val ChatAccess.roleLabel get() = when (role) {
    BotRole.OWNER -> "בעלים"
    BotRole.ADMIN -> "מנהל"
    BotRole.MEMBER -> "חבר"
    BotRole.RESTRICTED -> if (memberWhenRestricted) "חבר מוגבל" else "מוגבל ואינו חבר"
    BotRole.LEFT -> "אינו חבר"
    BotRole.BANNED -> "חסום"
    BotRole.UNKNOWN -> "לא ידוע"
}

internal fun ChatAccess.managementRows(): List<ManagementRow> = buildList {
    val channel = kind == ChatKind.CHANNEL
    val admin = role == BotRole.ADMIN || role == BotRole.OWNER
    fun row(label: String, available: Boolean, required: String, detail: String = "",
            unsupported: String? = null, unknown: Boolean = false, adminOnly: Boolean = true) {
        val reason = when {
            directMessages -> "ניהול הודעות ישירות של ערוץ אינו נתמך"
            role == BotRole.UNKNOWN || kind == ChatKind.UNKNOWN || unknown -> null
            !present -> "הבוט אינו חבר בצ׳אט"
            unsupported != null -> unsupported
            available -> detail
            adminOnly && !admin -> "נדרש תפקיד מנהל"
            else -> required
        }
        add(ManagementRow(label, if (reason == null) null else available && !directMessages && present &&
            unsupported == null, reason ?: "לא ניתן לאמת את ההרשאה"))
    }

    row(if (channel) "פרסום בערוץ" else "שליחת טקסט", canSend(SendKind.TEXT),
        if (channel) "נדרשת הרשאת פרסום בערוץ" else "אין הרשאה לשליחת טקסט",
        unknown = !channel && role == BotRole.MEMBER && defaultPermissions == null, adminOnly = channel)
    row("שינוי כותרת ותיאור", allows(ChatOp.TITLE), "נדרשת הרשאה לשינוי פרטי הצ׳אט")
    row("קישורי הזמנה ובקשות הצטרפות", allows(ChatOp.INVITE), "נדרשת הרשאה להזמנת משתמשים")
    row("הצמדה והסרת הצמדות", allows(ChatOp.PIN),
        if (channel) "נדרשת הרשאה לעריכת הודעות בערוץ" else "נדרשת הרשאה להצמדת הודעות")
    row("מחיקת הודעות של אחרים", canDeleteOthers, "נדרשת הרשאה למחיקת הודעות",
        "בכפוף לסוג ההודעה ולמגבלת 48 שעות")
    val restrict = "נדרשת הרשאה להגבלת משתמשים"
    row("חסימת משתמש", allows(ChatOp.BAN), restrict)
    row("שחרור חסימה", allows(ChatOp.UNBAN), restrict,
        unsupported = if (kind == ChatKind.GROUP) "זמין רק בקבוצת־על או בערוץ" else null)
    row("השתקה ואיפוס הגבלות", allows(ChatOp.RESTRICT), restrict,
        unsupported = if (kind != ChatKind.SUPERGROUP) "זמין רק בקבוצת־על" else null)
    row("קידום, עריכת הרשאות והסרה מניהול", allows(ChatOp.PROMOTE), "נדרשת הרשאה למינוי מנהלים",
        "בכפוף למעמד המשתמש ולהרשאות הבוט",
        unsupported = if (kind == ChatKind.GROUP) "זמין רק בקבוצת־על או בערוץ" else null)
    row("עזיבת הצ׳אט", allows(ChatOp.LEAVE), "בעלים אינם יכולים לעזוב ישירות", adminOnly = false)
}
