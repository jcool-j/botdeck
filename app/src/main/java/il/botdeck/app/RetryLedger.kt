package il.botdeck.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * No outbox or replay worker. Only a random credential revision and an AES-GCM
 * envelope of fixed-size fingerprints. All operations run off the UI thread.
 */
internal class RetryLedger(
    private val context: Context,
    private val cipher: (String) -> BotTokenCipher = ::retryCipher
) : SQLiteOpenHelper(context, NAME, null, 1) {
    companion object {
        private const val NAME = "manual-retries.db"
        private const val LIMIT = 256
        private const val FULL = "נשמרו 256 אזהרות ללא אישור בחיבור הזה. אין מקום לשליחה חדשה. האזהרות הקיימות נשמרו"
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.execSQL("PRAGMA synchronous=FULL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE retries (revision TEXT PRIMARY KEY NOT NULL, box TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("גרסת אחסון לא נתמכת")

    private fun read(db: SQLiteDatabase, revision: String): MutableSet<String> {
        require(revision.isNotBlank())
        return db.query("retries", arrayOf("box"), "revision=?", arrayOf(revision), null, null, null).use {
            if (!it.moveToFirst()) return mutableSetOf()
            val entries = cipher(revision).decrypt(0, it.getString(0)).split('\n')
            check(entries.size <= LIMIT && entries.all { key -> key.length == 89 && key[44] == ':' })
            entries.toMutableSet()
        }
    }

    fun snapshot(revision: String) = MessageRetries(read(readableDatabase, revision))

    // Check before opening the content provider, then recheck atomically at claim.
    fun uploadWarning(scope: SendScope, type: UploadType): Boolean {
        val entries = read(readableDatabase, scope.credential)
        val prior = SubmittedMessage.forUpload(type).exactKey(scope) in entries
        if (!prior && entries.size >= LIMIT) throw ApiException(FULL)
        return prior
    }

    private fun change(revision: String, mutate: (MutableSet<String>) -> Boolean): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val entries = read(db, revision)
            val changed = mutate(entries)
            if (changed) {
                if (entries.size > LIMIT) throw ApiException(FULL)
                if (entries.isEmpty()) {
                    check(db.delete("retries", "revision=?", arrayOf(revision)) == 1)
                } else {
                    val envelope = cipher(revision).encrypt(0, entries.joinToString("\n"))
                    db.replaceOrThrow("retries", null, ContentValues().apply {
                        put("revision", revision)
                        put("box", envelope)
                    })
                }
            }
            db.setTransactionSuccessful()
            return changed
        } finally {
            db.endTransaction()
        }
    }

    // Recheck inside the transaction. The caller never writes to Telegram until
    // the commit returns. False means a preceding, explicitly confirmed attempt
    // already has this exact fence and a rejection must leave it intact.
    fun claim(scope: SendScope, message: SubmittedMessage, confirmed: Boolean): Boolean =
        change(scope.credential) { entries ->
            if (!confirmed && MessageRetries(entries).needsConfirmation(scope, message))
                throw ApiException("נמצא ניסיון קודם ללא אישור. יש לבדוק לפני שליחה נוספת")
            entries.add(message.exactKey(scope))
        }

    fun finish(scope: SendScope, message: SubmittedMessage, created: Boolean, result: MessageResult) {
        if (result.uncertain || (!result.accepted && !created)) return
        change(scope.credential) { it.remove(message.exactKey(scope)) }
    }

    // Only an exact match can be removed, never a content prefix or an entire scope.
    fun dismiss(scope: SendScope, message: SubmittedMessage): Boolean =
        change(scope.credential) { it.remove(message.exactKey(scope)) }

    fun forget(revision: String) {
        if (context.getDatabasePath(NAME).exists())
            writableDatabase.delete("retries", "revision=?", arrayOf(revision))
    }
}
