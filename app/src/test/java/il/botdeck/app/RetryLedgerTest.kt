package il.botdeck.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OfflineApp::class)
class RetryLedgerTest {
    private val app get() = RuntimeEnvironment.getApplication() as OfflineApp
    private fun reopen() = RetryLedger(app, app::retryCipherForTest)
    private val scope = SendScope("revision-a", -12345678, 42)
    private val body = "טקסט פרטי לדוגמה"
    private fun request(edit: Long? = null, formatted: Boolean = false, extra: ExtraType? = null) =
        SubmittedMessage(body, edit, JSONObject().put("text", body).apply {
            if (formatted) put("parse_mode", "HTML")
        }, extra)

    @Test fun exactSuccessOnlyAndRejectionCannotResolveAnOlderAttempt() {
        val original = request()
        val formatted = request(formatted = true)
        val edit = request(33)
        reopen().use { db ->
            assertTrue(db.claim(scope, original, false))
            assertTrue(db.claim(scope, edit, false))
            assertTrue(runCatching { db.claim(scope, formatted, false) }.isFailure)
        }
        reopen().use { db ->
            val prior = db.claim(scope, original, true)
            assertFalse(prior)
            db.finish(scope, original, prior, MessageResult(false))
            val changed = db.claim(scope, formatted, true)
            assertTrue(changed)
            db.finish(scope, formatted, changed, MessageResult(true))
            val current = db.snapshot(scope.credential)
            assertTrue(current.needsConfirmation(scope, original))
            assertTrue(current.needsConfirmation(scope, formatted))
            assertTrue(current.needsConfirmation(scope, edit))
            assertFalse(current.needsConfirmation(scope, request(34)))
            assertFalse(current.needsConfirmation(scope.copy(chat = 23), original))
            assertFalse(current.needsConfirmation(scope.copy(topic = 43), original))
            assertFalse(current.needsConfirmation(scope.copy(credential = "other"), original))
            assertFalse(current.needsConfirmation(scope, request(extra = ExtraType.CONTACT)))
            db.finish(scope, original, db.claim(scope, original, true), MessageResult(true))
        }
        reopen().use { db ->
            assertFalse(db.snapshot(scope.credential).needsConfirmation(scope, original))
            assertTrue(db.snapshot(scope.credential).needsConfirmation(scope, edit))
        }
    }

    @Test fun onlyEncryptedFingerprintsPersistAndAnotherKeyCannotSilentlyStartOver() {
        val contact = request(extra = ExtraType.CONTACT)
        reopen().use { db ->
            db.claim(scope, contact, false)
            db.finish(scope, contact, true, MessageResult(false, uncertain = true))
            db.readableDatabase.rawQuery("SELECT box FROM retries", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                val box = cursor.getString(0)
                assertFalse(box.contains(contact.contentKey(scope)))
                assertFalse(box.contains(body))
                assertEquals(contact.exactKey(scope), app.retryCipherForTest(scope.credential).decrypt(0, box))
            }
        }
        val wrong = KeyGenerator.getInstance("AES").generateKey()
        RetryLedger(app) { name -> GcmBotTokenCipher(name) { wrong } }.use { db ->
            assertTrue(runCatching { db.claim(scope, contact, true) }.isFailure)
        }
        reopen().use { db ->
            assertTrue(db.snapshot(scope.credential).needsConfirmation(scope, contact))
            val location = request(extra = ExtraType.LOCATION)
            db.finish(scope, location, db.claim(scope, location, false), MessageResult(false))
            assertFalse(db.snapshot(scope.credential).needsConfirmation(scope, location))
        }
    }

    @Test fun replacingAndRemovingBotsRetiresOnlyTheirOwnClaims() {
        fun register(id: Long) = scope.copy(credential = app.store.saveBot(
            JSONObject().put("id", id), "$id:fixture").getString("credential_revision"))
        val a = register(7)
        val b = register(8)
        val message = request()
        app.store.claimSend(7, a, message, false)
        app.store.claimSend(8, b, message, false)
        val next = register(7)
        assertTrue(runCatching { app.store.claimSend(7, a, message, true) }.isFailure)
        app.store.claimSend(7, next, message, false)
        app.store.removeBot(7)
        app.store.retryLedger.finish(a, message, true, MessageResult(false, uncertain = true))
        reopen().use { db ->
            assertFalse(db.snapshot(a.credential).needsConfirmation(a, message))
            assertFalse(db.snapshot(next.credential).needsConfirmation(next, message))
            assertTrue(db.snapshot(b.credential).needsConfirmation(b, message))
        }
        assertTrue(app.store.isCurrentCredential(8, b.credential))
    }
}
