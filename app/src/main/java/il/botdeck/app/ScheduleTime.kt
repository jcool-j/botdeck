package il.botdeck.app

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

// A local clock time in a DST gap or overlap must never silently move by an hour.
internal class ScheduleTime(private val zone: ZoneId = ZoneId.systemDefault()) {
    private val format = DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)

    fun display(ms: Long): String = format.format(Instant.ofEpochMilli(ms).atZone(zone))

    fun parse(day: String, hour: String): Long? {
        val date = day.trim().replace("/", "")
        val clock = hour.trim().replace(":", "")
        if (date.length != 8 || clock.length != 4 || !date.all(Char::isDigit) || !clock.all(Char::isDigit)) return null
        return try {
            val raw = "${date.take(2)}/${date.substring(2, 4)}/${date.takeLast(4)} ${clock.take(2)}:${clock.takeLast(2)}"
            val local = LocalDateTime.parse(raw, format)
            val offset = zone.rules.getValidOffsets(local).singleOrNull() ?: return null
            local.toInstant(offset).toEpochMilli()
        } catch (_: java.time.DateTimeException) { null }
    }
}
