package il.botdeck.app

import android.app.Application
import android.os.Handler
import android.os.Looper

open class BotDeckApp : Application() {
    internal open val store by lazy { Store(this) }
    internal val wallpapers by lazy { WallpaperStore(this) }
    internal open fun client(token: String) = TelegramApi(token)

    private val ui = Handler(Looper.getMainLooper())
    internal val updates by lazy {
        BotUpdates(store, ::client,
            { botId, chatId, role -> ui.post { listener?.onChanged(botId, chatId, role) } },
            { message -> ui.post { listener?.onNotice(message) } })
    }

    internal interface Listener {
        fun onChanged(botId: Long, chatId: Long, roleChanged: Boolean)
        fun onNotice(message: String)
    }
    internal var listener: Listener? = null
}
