package il.botdeck.app

import org.junit.Assert.*
import org.junit.Test
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator

class BotTokenCipherTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = GcmBotTokenCipher { key }

    @Test fun encryptionRoundTrip() {
        val sample = "12345:unit_test_fixture"
        val stored = cipher.encrypt(12345, sample)
        assertTrue(stored.startsWith("v1:"))
        assertFalse(stored.contains(sample))
        assertEquals(sample, cipher.decrypt(12345, stored))
        assertNotEquals(stored, cipher.encrypt(12345, sample))
    }

    @Test(expected = GeneralSecurityException::class)
    fun recordBelongsToOneBot() {
        cipher.decrypt(2, cipher.encrypt(1, "fixture"))
    }
}
