package il.botdeck.app

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

internal const val MAX_DELAY_MS = 5 * 60_000L

internal enum class ScheduleState {
    WAITING, MISSED, BLOCKED, DUPLICATE_RISK, INTERRUPTED, REJECTED, UNCERTAIN, SENT, CANCELLED
}

// Keep sensitive fields out of toString, job parameters, logs and saved instance state.
internal class ScheduledText(
    val id: String, val bot: Long, val scope: SendScope, val due: Long, val text: String,
    val type: String, val forum: Boolean, val state: ScheduleState = ScheduleState.WAITING
) {
    val route: String get() = scheduleRoute(scope.credential, scope.chat) + "/" +
        tag("$bot:${scope.credential}:${scope.chat}:${scope.topic}")

    fun parameters(): JSONObject = messageParameters(scope.chat, false, 0).withThread(scope.topic).put("text", text)

    fun values(next: ScheduleState, cipher: (String) -> BotTokenCipher): ContentValues {
        val json = JSONObject().put("bot", bot).put("revision", scope.credential)
            .put("chat", scope.chat).put("topic", scope.topic).put("due", due)
            .put("type", type).put("forum", forum)
        // Keep the encrypted original until the user can recover or dismiss a failure.
        // UNCERTAIN is still a durable crash fence, never a retryable state.
        if (next != ScheduleState.SENT && next != ScheduleState.CANCELLED) json.put("text", text)
        return ContentValues().apply {
            put("id", id)
            put("route", route)
            put("state", next.name)
            put("box", cipher("$id:$route:$next").encrypt(0, json.toString()))
        }
    }
}

// Opaque prefixes allow credential/chat cleanup without opening any other message.
private fun tag(value: String) = java.util.Base64.getEncoder().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

private fun scheduleRoute(revision: String, chat: Long?) =
    tag(revision) + if (chat == null) "" else "/" + tag("$revision:$chat")

internal interface ScheduleWake {
    fun register(job: Int, id: String, delay: Long): Boolean
    fun cancel(job: Int)
    fun registered(job: Int, id: String): Boolean
}

/** One immutable, manually confirmed plain text per bot credential/chat/topic. All calls off the UI thread. */
internal class ScheduleQueue(
    private val app: BotDeckApp,
    private val wake: ScheduleWake = AndroidScheduleWake(app),
    private val now: () -> Long = System::currentTimeMillis,
    private val cipher: (String) -> BotTokenCipher = ::scheduleCipher
) : SQLiteOpenHelper(app, DATABASE, null, 1) {
    companion object {
        private const val DATABASE = "scheduled.db"
        fun exists(app: BotDeckApp) = app.getDatabasePath(DATABASE).exists()
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.execSQL("PRAGMA synchronous=FULL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE deliveries (job INTEGER PRIMARY KEY AUTOINCREMENT,
            id TEXT UNIQUE NOT NULL, route TEXT UNIQUE NOT NULL, state TEXT NOT NULL, box TEXT NOT NULL)""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("גרסת תור לא נתמכת")

    private fun read(db: SQLiteDatabase, column: String, key: String): Pair<Int, ScheduledText>? =
        db.query("deliveries", null, "$column=?", arrayOf(key), null, null, null).use { c ->
            if (c.moveToFirst()) decode(c) else null
        }

    private fun decode(c: Cursor): Pair<Int, ScheduledText> {
        fun value(name: String) = c.getString(c.getColumnIndexOrThrow(name))
        val id = value("id")
        val route = value("route")
        val state = ScheduleState.valueOf(value("state"))
        val json = JSONObject(cipher("$id:$route:$state").decrypt(0, value("box")))
        val scope = SendScope(json.getString("revision"), json.getLong("chat"), json.getLong("topic"))
        val item = ScheduledText(id, json.getLong("bot"), scope, json.getLong("due"),
            json.optString("text"), json.getString("type"), json.getBoolean("forum"), state)
        check(item.route == route)
        return value("job").toInt() to item
    }

    // A confirmed job can outlive the last retained message in its topic. Only
    // expose authenticated topic IDs to the chat switcher, never message bodies.
    fun forumTopics(bot: Long, revision: String, chat: Long): Set<Long> {
        if (!app.store.isCurrentCredential(bot, revision)) return emptySet()
        val prefix = scheduleRoute(revision, chat) + "/"
        val args = arrayOf(prefix.length.toString(), prefix)
        val topics = mutableSetOf<Long>()
        readableDatabase.query("deliveries", null, "substr(route, 1, ?) = ?", args, null, null, null).use { rows ->
            while (rows.moveToNext()) {
                val item = decode(rows).second
                if (item.bot == bot && item.scope.credential == revision && item.scope.chat == chat &&
                    item.forum && item.scope.topic > 0) topics.add(item.scope.topic)
            }
        }
        return topics
    }

    private fun currentChat(bot: Long, scope: SendScope, requireKnownTopic: Boolean = true): JSONObject {
        check(app.store.isCurrentCredential(bot, scope.credential))
        val chat = app.store.chats(bot).single { it.getLong("id") == scope.chat }
        check(!chat.optBoolean("bot_blocked") && scope.chat != 0L && scope.topic >= 0)
        if (scope.topic > 0) check(chat.isForum() && (!requireKnownTopic ||
            app.store.messages(bot, scope.chat).any { it.optLong("thread") == scope.topic }))
        return chat
    }

    fun lookup(bot: Long, scope: SendScope): ScheduledText? {
        if (!app.store.isCurrentCredential(bot, scope.credential)) return null
        val route = ScheduledText("", bot, scope, 0, "", "", false).route
        val (job, item) = read(readableDatabase, "route", route) ?: return null
        check(item.bot == bot && item.scope == scope)
        if (item.state == ScheduleState.WAITING) {
            val next = when {
                now() - item.due > MAX_DELAY_MS -> ScheduleState.MISSED
                item.id !in active && !wake.registered(job, item.id) -> ScheduleState.INTERRUPTED
                else -> null
            }
            if (next != null) {
                // Never silently recreate a missing job (for example after force stop).
                // The compare-and-set cannot overwrite an already claimed delivery.
                transition(item, next)
                return read(readableDatabase, "id", item.id)?.second
            }
        }
        return item
    }

    // Editing replaces the UUID. A stale wake-up cannot claim the replacement, even after a rollback.
    fun schedule(bot: Long, scope: SendScope, text: String, due: Long, replace: String? = null): String =
        synchronized(app.store) { scheduleLocked(bot, scope, text, due, replace) }

    private fun scheduleLocked(bot: Long, scope: SendScope, text: String, due: Long, replace: String?): String {
        require(text.isNotBlank() && text.length <= 4096 && due > now())
        // An edit may reuse only the exact authenticated topic of a pending job.
        // A new job still requires a topic seen in local message history.
        val chat = currentChat(bot, scope, requireKnownTopic = replace == null)
        val item = ScheduledText(UUID.randomUUID().toString(), bot, scope, due, text,
            chat.getString("type"), chat.isForum())
        // Recheck the confirmed text and target against the live ledger, with
        // the same Store lock used by foreground/background claims. Scheduling
        // never overrides a warning or reserves the text until it is due.
        app.store.retryLedger.requireClear(scope, SubmittedMessage(text, null, item.parameters()))
        val values = item.values(ScheduleState.WAITING, cipher)
        val db = writableDatabase
        var obsolete: Int? = null
        db.beginTransaction()
        try {
            val prior = read(db, "route", item.route)
            if (prior != null) {
                val old = prior.second
                check(old.id == replace && old.bot == bot && old.scope == scope &&
                    old.type == item.type && old.forum == item.forum &&
                    old.state == ScheduleState.WAITING && old.due > now())
                check(db.delete("deliveries", "id=?", arrayOf(old.id)) == 1)
                obsolete = prior.first
            } else check(replace == null)
            val job = Math.toIntExact(db.insertOrThrow("deliveries", null, values))
            val delay = due - now()
            check(delay > 0 && wake.register(job, item.id, delay))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        obsolete?.let { runCatching { wake.cancel(it) } }
        return item.id
    }

    fun cancel(bot: Long, scope: SendScope, id: String): Boolean {
        if (!app.store.isCurrentCredential(bot, scope.credential)) return false
        val (job, item) = read(readableDatabase, "id", id) ?: return false
        if (item.bot != bot || item.scope != scope || item.state != ScheduleState.WAITING ||
            !transition(item, ScheduleState.CANCELLED)) return false
        runCatching { wake.cancel(job) }
        return true
    }

    fun dismiss(bot: Long, scope: SendScope, id: String): Boolean {
        val item = lookup(bot, scope) ?: return false
        if (item.id != id || item.state == ScheduleState.WAITING || id in active) return false
        return writableDatabase.delete("deliveries", "id=? AND state=?", arrayOf(id, item.state.name)) == 1
    }

    fun forget(revision: String, chat: Long? = null) {
        if (!exists(app)) return
        val db = writableDatabase
        val prefix = scheduleRoute(revision, chat) + "/"
        val args = arrayOf(prefix.length.toString(), prefix)
        val where = "substr(route, 1, ?) = ?"
        val jobs = db.query("deliveries", arrayOf("job"), where, args, null, null, null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getInt(0)) }
        }
        db.delete("deliveries", where, args)
        jobs.forEach { runCatching { wake.cancel(it) } }
    }

    private fun transition(item: ScheduledText, next: ScheduleState, from: ScheduleState = ScheduleState.WAITING) =
        writableDatabase.update("deliveries", item.values(next, cipher),
            "id=? AND state=?", arrayOf(item.id, from.name)) == 1

    // The encrypted scope was checked against a known local topic at confirmation.
    // Local retention must not invalidate a still-valid Telegram topic. Always send
    // the exact confirmed thread ID; Telegram can reject a deleted/closed topic.
    private fun verify(item: ScheduledText) = currentChat(item.bot, item.scope, requireKnownTopic = false).also {
        check(it.getString("type") == item.type && it.isForum() == item.forum)
    }

    // Do not allow a user to dismiss the crash fence while this process is awaiting a reply.
    private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** True only if a concurrent preflight still owns an unclaimed row.
     * A redelivered job must not report success and disappear in this case. */
    fun deliver(id: String, stopped: () -> Boolean = { false }): Boolean {
        if (!active.add(id)) return read(readableDatabase, "id", id)?.second?.state == ScheduleState.WAITING
        try { execute(id, stopped) } finally { active.remove(id) }
        return false
    }

    private fun execute(id: String, stopped: () -> Boolean) {
        val item = read(readableDatabase, "id", id)?.second ?: return
        if (item.state != ScheduleState.WAITING || stopped()) return
        fun timely(): Boolean {
            val delta = now() - item.due
            if (delta in 0..MAX_DELAY_MS) return true
            transition(item, if (delta < 0) ScheduleState.BLOCKED else ScheduleState.MISSED)
            return false
        }
        if (!timely()) return
        val scope = item.scope
        val bot: JSONObject
        val client: TelegramApi
        val params = item.parameters()
        try {
            bot = checkNotNull(app.store.currentBot(item.bot, scope.credential))
            client = app.updates.api(bot)
            val access = fetchChatAccess(client, bot, verify(item), scope)
            check(access.canSend(SendKind.TEXT) &&
                !(access.role == BotRole.MEMBER && access.defaultPermissions == null))
            verify(item)
        } catch (_: Exception) {
            if (timely()) transition(item, ScheduleState.BLOCKED)
            return
        }
        if (stopped() || !timely()) return
        val ledger = app.store.retryLedger
        val claim = try {
            app.store.claimSend(item.bot, scope, SubmittedMessage(item.text, null, params), confirmed = false)
        } catch (_: RetryConflict) {
            transition(item, ScheduleState.DUPLICATE_RISK)
            return
        } catch (_: Exception) {
            transition(item, ScheduleState.BLOCKED)
            return
        }
        var outcome = MessageResult(false)
        fun finish(state: ScheduleState) = transition(item, state, ScheduleState.UNCERTAIN)
        try {
            // Both durable fences are committed before the only network write.
            // Cancellation, editing or process death cannot replay this UUID.
            if (stopped() || !timely() || !transition(item, ScheduleState.UNCERTAIN)) return
            try {
                verify(item)
                check(!stopped())
            } catch (_: Exception) {
                finish(ScheduleState.BLOCKED)
                return
            }
            val late = now() - item.due
            if (late !in 0..MAX_DELAY_MS) {
                finish(if (late < 0) ScheduleState.BLOCKED else ScheduleState.MISSED)
                return
            }
            outcome = MessageResult(false, uncertain = true)
            val result = try { client.callObj("sendMessage", params) } catch (e: Exception) {
                if (e is ApiException && e.rejected) {
                    outcome = MessageResult(false)
                    finish(ScheduleState.REJECTED)
                }
                return
            }
            if (result.optLong("message_id") <= 0 || result.optJSONObject("chat")?.optLong("id") != scope.chat ||
                forumThread(result) != scope.topic) return
            outcome = MessageResult(true)
            finish(ScheduleState.SENT)
            app.updates.saveMessage(bot, result, outgoing = true, sentThread = scope.topic)
        } finally {
            ledger.complete(claim, outcome)
        }
    }
}
