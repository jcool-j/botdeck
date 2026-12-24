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

    @Test fun uploadMarkerIsScopedAndCannotCollideWithAnEmptyTextOrAnExtra() {
        val marker = SubmittedMessage.forUpload(UploadType.DOCUMENT)
        reopen().use { db ->
            assertTrue(db.claim(scope, marker, false))
            assertTrue(runCatching { db.claim(scope, marker, false) }.isFailure)
            assertFalse(db.claim(scope, marker, true))
            db.finish(scope, marker, false, MessageResult(false))
        }
        reopen().use { db ->
            assertTrue(db.uploadWarning(scope, UploadType.DOCUMENT))
            assertFalse(db.uploadWarning(scope.copy(credential = "other"), UploadType.DOCUMENT))
            assertFalse(db.uploadWarning(scope.copy(chat = 22), UploadType.DOCUMENT))
            assertFalse(db.uploadWarning(scope.copy(topic = 0), UploadType.DOCUMENT))
            for (type in UploadType.entries.filterNot { it == UploadType.DOCUMENT })
                assertFalse(db.uploadWarning(scope, type))
            val active = db.snapshot(scope.credential)
            for (type in ExtraType.entries + listOf(null))
                assertFalse(active.needsConfirmation(scope, SubmittedMessage("", null, JSONObject(), type)))
            db.readableDatabase.rawQuery("SELECT box FROM retries", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                val box = cursor.getString(0)
                assertFalse(box.contains(marker.exactKey(scope)))
                assertEquals(marker.exactKey(scope), app.retryCipherForTest(scope.credential).decrypt(0, box))
            }
        }
    }

    @Test fun aDifferentSuccessfulUploadLeavesTheUnresolvedTypeWarning() {
        val marker = SubmittedMessage.forUpload(UploadType.DOCUMENT)
        reopen().use { db ->
            val first = db.begin(scope, marker, false)
            assertTrue(first.created)
            assertFalse(db.dismiss(scope, marker))
            db.complete(first, MessageResult(false, uncertain = true))
        }
        reopen().use { db ->
            val different = db.begin(scope, marker, true)
            assertFalse(different.created)
            db.complete(different, MessageResult(true))
            assertTrue(db.uploadWarning(scope, UploadType.DOCUMENT))
            assertTrue(db.dismiss(scope, marker))
            db.complete(db.begin(scope, marker, false), MessageResult(true))
            assertFalse(db.uploadWarning(scope, UploadType.DOCUMENT))
        }
    }

    @Test fun fullLedgerDoesNotEvictOrChargeAnExistingUploadTwice() {
        val marker = SubmittedMessage.forUpload(UploadType.PHOTO)
        reopen().use { db ->
            assertTrue(db.claim(scope, marker, false))
            for (i in 1L..255L) assertTrue(db.claim(scope, request(i), false))
            assertTrue(db.uploadWarning(scope, UploadType.PHOTO))
            assertFalse(db.claim(scope, marker, true))
            val error = runCatching { db.uploadWarning(scope, UploadType.AUDIO) }.exceptionOrNull()
            assertTrue(error is ApiException && error.displayMessage().contains("256 אזהרות"))
            val audio = SubmittedMessage.forUpload(UploadType.AUDIO)
            assertTrue(runCatching { db.claim(scope, audio, false) }.isFailure)
            val snapshot = db.snapshot(scope.credential)
            assertTrue(snapshot.needsConfirmation(scope, request(1)))
            assertTrue(snapshot.needsConfirmation(scope, request(255)))
            assertTrue(db.uploadWarning(scope, UploadType.PHOTO))
            assertFalse(db.dismiss(scope.copy(topic = scope.topic + 1), marker))
            assertTrue(db.dismiss(scope, marker))
            assertFalse(db.dismiss(scope, marker))
            assertTrue(db.claim(scope, audio, false))
            assertTrue(db.snapshot(scope.credential).exact(scope, request(255)))
        }
    }

    @Test fun hiddenChatKeepsItsWarningButAnOldBotRevisionCannotReclaimIt() {
        val me = JSONObject().put("id", 7)
        val bot = app.store.saveBot(me, "7:fixture")
        val target = scope.copy(credential = bot.getString("credential_revision"))
        val marker = SubmittedMessage.forUpload(UploadType.PHOTO)
        val chat = JSONObject().put("id", target.chat).put("type", "supergroup")
        app.store.saveChats(7, listOf(chat))
        assertTrue(app.store.claimSend(7, target, marker, false).created)
        app.store.hideChat(bot, target.chat)
        assertTrue(runCatching { app.store.claimSend(7, target, marker, true) }.isFailure)
        app.store.saveChats(7, listOf(chat))
        assertTrue(app.store.retryLedger.uploadWarning(target, UploadType.PHOTO))
        val next = target.copy(credential = app.store.saveBot(me, "7:replacement").getString("credential_revision"))
        assertFalse(app.store.retryLedger.uploadWarning(target, UploadType.PHOTO))
        assertFalse(app.store.retryLedger.uploadWarning(next, UploadType.PHOTO))
        assertTrue(runCatching { app.store.claimSend(7, target, marker, true) }.isFailure)
        assertTrue(app.store.claimSend(7, next, marker, false).created)
        app.store.removeBot(7)
        assertFalse(app.store.retryLedger.uploadWarning(next, UploadType.PHOTO))
    }

    @Test fun replacingAndRemovingBotsRetiresOnlyTheirOwnClaims() {
        fun register(id: Long) = scope.copy(credential = app.store.saveBot(
            JSONObject().put("id", id), "$id:fixture").getString("credential_revision"))
        val a = register(7)
        val b = register(8)
        val message = request()
        val retiredClaim = app.store.claimSend(7, a, message, false)
        app.store.claimSend(8, b, message, false)
        val next = register(7)
        assertTrue(runCatching { app.store.claimSend(7, a, message, true) }.isFailure)
        app.store.claimSend(7, next, message, false)
        app.store.removeBot(7)
        app.store.retryLedger.complete(retiredClaim, MessageResult(false, uncertain = true))
        reopen().use { db ->
            assertFalse(db.snapshot(a.credential).needsConfirmation(a, message))
            assertFalse(db.snapshot(next.credential).needsConfirmation(next, message))
            assertTrue(db.snapshot(b.credential).needsConfirmation(b, message))
        }
        assertTrue(app.store.isCurrentCredential(8, b.credential))
    }
}
