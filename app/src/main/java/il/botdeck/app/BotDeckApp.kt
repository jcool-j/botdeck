package il.botdeck.app

import android.app.Application
import android.os.Handler
import android.os.Looper

internal open class BotDeckApp : Application() {
    internal open val store by lazy { Store(this) }
    internal open val schedules by lazy { ScheduleQueue(this) }
    internal val wallpapers by lazy { WallpaperStore(this) }
    internal open fun client(token: String) = TelegramApi(token)

    private val ui = Handler(Looper.getMainLooper())
    internal val downloadsWorker by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "BotDeck incoming media").apply { isDaemon = true }
        }
    }
    internal val mediaCache by lazy { MediaCache(java.io.File(cacheDir, "incoming")) }
    private val cleanup = object : Runnable {
        override fun run() {
            kotlin.concurrent.thread(name = "BotDeck local cleanup") {
                mediaCache.clean()
                try { store.pruneExpired() } catch (_: Exception) {
                    ui.post { listener?.onNotice("ניקוי ההיסטוריה המקומית נכשל") }
                }
            }
            ui.postDelayed(this, MEDIA_TTL)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ui.post(cleanup)
    }

    internal val updates by lazy {
        BotUpdates(store, ::client,
            { botId, chatId, role -> ui.post { listener?.onChanged(botId, chatId, role) } },
            { message -> ui.post { listener?.onNotice(message) } },
            { revision, status -> ui.post { listener?.onConnection(revision, status) } })
    }

    // Only accessed on the main thread, including after a rotation or reopening a topic.
    private val pending = mutableMapOf<SendScope, SendAttempt>()
    fun pendingSend(owner: Composer) = pending[owner.scope]

    fun beginSend(attempt: SendAttempt): Boolean =
        pending.putIfAbsent(attempt.owner.scope, attempt) == null

    fun requestRetry(attempt: MessageAttempt, prompt: () -> Unit) {
        ui.post {
            val scope = attempt.owner.scope
            if (!pending.remove(scope, attempt)) return@post
            listener?.onUploadProgress(scope)
            prompt()
        }
    }

    fun finishSend(attempt: MessageAttempt, result: MessageResult) {
        ui.post {
            val owner = attempt.owner
            if (!pending.remove(owner.scope, attempt)) return@post
            attempt.finish(result)
            if (attempt.submitted.extra != null) owner.deliveryNotice?.let {
                extraNotices[owner.scope] = it
                if (extraNotices.size > 32) extraNotices.remove(extraNotices.keys.first())
            }
            listener?.onSent(owner)
        }
    }

    // Short-lived, bounded feedback for a topic reopened after completion. No file references.
    private val extraNotices = linkedMapOf<SendScope, String>()
    fun takeExtraNotice(owner: Composer) = extraNotices.remove(owner.scope)
    private val unseen = linkedMapOf<SendScope, UploadResult>()
    fun takeUploadResult(owner: Composer) = unseen.remove(owner.scope)

    fun uploadChanged(attempt: UploadAttempt) {
        ui.post {
            if (pendingSend(attempt.owner) === attempt) listener?.onUploadProgress(attempt.owner.scope)
        }
    }

    fun finishUpload(attempt: UploadAttempt, result: UploadResult) {
        ui.post {
            val owner = attempt.owner
            if (!pending.remove(owner.scope, attempt)) return@post
            if (result.accepted && owner.reply === attempt.reply) owner.reply = null
            unseen[owner.scope] = result
            if (unseen.size > 32) unseen.remove(unseen.keys.first())
            listener?.onSent(owner)
        }
    }

    internal interface Listener {
        fun onConnection(revision: String, status: PollStatus)
        fun onSent(owner: Composer)
        fun onUploadProgress(scope: SendScope)
        fun onChanged(botId: Long, chatId: Long, roleChanged: Boolean)
        fun onNotice(message: String)
    }
    internal var listener: Listener? = null
}
