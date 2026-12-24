package il.botdeck.app

import android.app.Application
import android.os.Handler
import android.os.Looper

internal open class BotDeckApp : Application() {
    internal open val store by lazy { Store(this) }
    internal val wallpapers by lazy { WallpaperStore(this) }
    internal open fun client(token: String) = TelegramApi(token)

    private val ui = Handler(Looper.getMainLooper())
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
    private val pending = mutableMapOf<SendScope, TextAttempt>()
    fun pendingText(owner: Composer) = pending[owner.scope]?.pending

    fun beginSend(attempt: TextAttempt): Boolean =
        pending.putIfAbsent(attempt.owner.scope, attempt) == null

    fun finishSend(attempt: TextAttempt, result: TextResult) {
        ui.post {
            val owner = attempt.owner
            if (!pending.remove(owner.scope, attempt)) return@post
            attempt.finish(result)
            listener?.onSent(owner)
        }
    }

    fun finishAttachment(owner: Composer, reply: org.json.JSONObject?) {
        ui.post {
            if (reply != null && owner.reply === reply) {
                owner.reply = null
                listener?.onSent(owner)
            }
        }
    }

    internal interface Listener {
        fun onConnection(revision: String, status: PollStatus)
        fun onSent(owner: Composer)
        fun onChanged(botId: Long, chatId: Long, roleChanged: Boolean)
        fun onNotice(message: String)
    }
    internal var listener: Listener? = null
}
