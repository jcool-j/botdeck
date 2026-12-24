package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessageWindowTest {
    private val messages = (1..500).map { JSONObject().put("id", it * 7L) }

    @Test fun windowsUseStoredOrderAndGrowWithoutSkippingRows() {
        val window = MessageWindow()
        assertEquals(messages.takeLast(60), window.visible(messages, false))
        for (page in 2..9) {
            assertTrue(window.hasOlder)
            assertEquals(messages.takeLast(60 * page), window.visible(messages, true))
        }
        assertFalse(window.hasOlder)
        assertEquals(messages.takeLast(5), window.visible(messages.takeLast(5), false))
        assertEquals(60, window.visible(messages, false).size)
    }

    @Test fun navigationAndNewMessagesPreserveAnAnchorOnlyInItsOwnComposer() {
        val composer = Composer("a", 42, 10)
        val window = composer.window
        val anchor = 441L * 7
        assertEquals(60, window.visible(messages, jumpId = 2).size)
        val shifted = messages.drop(1) + JSONObject().put("id", 3)
        assertTrue(window.visible(shifted, anchor = anchor).any { it.optLong("id") == anchor })
        assertEquals(messages.take(60), window.visible(messages, jumpId = 7))
        assertTrue(window.hasNewer)
        assertEquals(messages.take(120), window.visible(messages, append = true))
        assertEquals(messages.takeLast(60), window.visible(messages, jumpId = 0))
        for (other in listOf(Composer("b", 42, 10), Composer("a", 99, 10), Composer("a", 42, 20))) {
            assertEquals(60, other.window.visible(messages, false).size)
        }
    }
}
