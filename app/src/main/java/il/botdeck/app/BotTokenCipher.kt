package il.botdeck.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface BotTokenCipher {
    fun encrypt(botId: Long, token: String): String
    fun decrypt(botId: Long, box: String): String
}

/** AndroidKeyStore retains the AES key; preferences contain only versioned ciphertext. */
internal class GcmBotTokenCipher(private val key: () -> SecretKey = ::androidTokenKey) : BotTokenCipher {
    private fun aad(botId: Long) = "BotDeck bot token v1:$botId".toByteArray(Charsets.UTF_8)

    override fun encrypt(botId: Long, token: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(aad(botId))
        val plain = token.toByteArray(Charsets.UTF_8)
        return try {
            val encode = Base64.getEncoder()
            "v1:${encode.encodeToString(cipher.iv)}:${encode.encodeToString(cipher.doFinal(plain))}"
        } finally { plain.fill(0) }
    }

    override fun decrypt(botId: Long, box: String): String {
        val parts = box.split(':', limit = 3)
        require(parts.size == 3 && parts[0] == "v1")
        val decode = Base64.getDecoder()
        val iv = decode.decode(parts[1]); require(iv.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad(botId))
        val plain = cipher.doFinal(decode.decode(parts[2]))
        return try { String(plain, Charsets.UTF_8) } finally { plain.fill(0) }
    }
}

private const val TOKEN_KEY_ALIAS = "il.botdeck.app.bot-tokens.v1"
private val tokenKeyLock = Any()
private fun androidTokenKey(): SecretKey = synchronized(tokenKeyLock) {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (store.containsAlias(TOKEN_KEY_ALIAS)) {
        return@synchronized store.getKey(TOKEN_KEY_ALIAS, null) as SecretKey
    }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(KeyGenParameterSpec.Builder(TOKEN_KEY_ALIAS,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setRandomizedEncryptionRequired(true)
        .setKeySize(256)
        .build())
    generator.generateKey()
}
