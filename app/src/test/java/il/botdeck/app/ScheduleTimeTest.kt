package il.botdeck.app

import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class ScheduleTimeTest {
    @Test fun invalidDatesAndAmbiguousOrSkippedHoursAreRejected() {
        val time = ScheduleTime(ZoneId.of("Europe/Berlin"))
        assertNull(time.parse("31022030", "0930"))
        assertNull(time.parse("01012030", "2400"))
        assertNull(time.parse("01012030", ""))
        assertNull(time.parse("30032025", "0230"))
        assertNull(time.parse("26102025", "0230"))
        assertEquals("30/03/2025 03:30", time.display(time.parse("30032025", "0330")!!))
    }
}
