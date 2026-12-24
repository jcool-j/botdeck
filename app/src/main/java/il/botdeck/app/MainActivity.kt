package il.botdeck.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.LayerDrawable
import android.animation.ValueAnimator
import android.view.animation.PathInterpolator
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

internal class MainActivity : Activity(), BotDeckApp.Listener {
    private val app get() = application as BotDeckApp
    private val updates get() = app.updates
    private lateinit var store: Store
    private lateinit var wallpapers: WallpaperStore
    private var pendingWallpaper: WallpaperChat? = null
    private var savingWallpaper = false
    private val wallpaperPickerRequest = 73
    private fun wallpaperChat(bot: JSONObject, chat: JSONObject) = WallpaperChat(bot.optLong("id"), chat.optLong("id"))
    private fun activeWallpaperChat(): WallpaperChat? = currentBot?.let { bot -> currentChat?.let { wallpaperChat(bot, it) } }
    private val ui = Handler(Looper.getMainLooper())
    private var root: LinearLayout? = null
    private data class RetainedScreen(
        val revision: String,
        val list: DialogPosition?,
        val composer: Composer?,
        val reading: ReadingPosition? = null,
        val search: DeviceSearchState? = null,
        val media: MediaSession? = null
    )
    private var deviceState: DeviceSearchState? = null
    private var devicePanel: DeviceSearchPanel? = null
    private data class DialogPosition(val id: Long?, val index: Int, val offset: Int)
    private var listPosition: DialogPosition? = null
    private var dialogs: DialogAdapter? = null

    private fun captureList() {
        val list = dialogs?.list ?: return
        val first = list.getChildAt(0) ?: return
        listPosition = DialogPosition(first.tag as? Long, list.firstVisiblePosition, first.top - list.paddingTop)
    }
    private var currentBot: JSONObject? = null
    private var currentChat: JSONObject? = null
    // Non-null for a chat opened from local search, including a chat-title-only match.
    private data class LocalSearchView(val messageId: Long?)
    private var localSearchView: LocalSearchView? = null
    private var draft = Composer("", 0)
    @Volatile private var activeInput: EditText? = null
    private var chatSearch: ChatSearchPanel? = null
    private val accessByChat = mutableMapOf<Pair<Long, Long>, ChatAccess>() // UI thread only
    private fun accessKey(bot: JSONObject, chat: JSONObject) = bot.optLong("id") to chat.optLong("id")
    private fun loadAccess(bot: JSONObject, chat: JSONObject, target: SendScope? = null): ChatAccess =
        fetchChatAccess(api(bot), bot, chat, target)
    private fun accessNow(bot: JSONObject, chat: JSONObject): ChatAccess = loadAccess(bot,
        store.chats(bot.optLong("id")).firstOrNull { it.optLong("id") == chat.optLong("id") } ?: chat)
    private fun managementAccess(bot: JSONObject, chat: JSONObject): ChatAccess {
        val cid = chat.getLong("id")
        val current = store.chats(bot.getLong("id")).firstOrNull { it.optLong("id") == cid }
        if (current == null || current.optString("type") != chat.optString("type"))
            throw ApiException("הצ׳אט השתנה. יש לפתוח את הפעולה מחדש")
        return loadAccess(bot, current)
    }
    private fun requireOp(bot: JSONObject, chat: JSONObject, op: ChatOp): ChatAccess = managementAccess(bot, chat).also {
        if (!it.allows(op)) throw ApiException("לבוט אין הרשאה לפעולה הזאת בצ'אט")
    }
    private fun requireSend(bot: JSONObject, chat: JSONObject, kind: SendKind): ChatAccess = accessNow(bot, chat).also {
        if (!it.canSend(kind)) throw ApiException("לבוט אין הרשאת שליחה מתאימה בצ'אט")
    }
    // A quote may outlive a change of permissions or local history while the picker is open.
    // Plain replies carry only an ID and remain available for protected messages.
    private fun checkQuote(bot: JSONObject, owner: Composer, access: ChatAccess, params: JSONObject) {
        val reply = params.optJSONObject("reply_parameters") ?: return
        if (!reply.has("quote")) return
        val denied = "הציטוט מוגן או שהמקור השתנה. יש לבטל את הציטוט"
        if (access.protectedChat || !store.isCurrent(bot)) throw ApiException(denied)
        val source = store.messages(bot.getLong("id"), owner.chatId).firstOrNull {
            it.optLong("id") == reply.optLong("message_id") && it.optLong("thread") == owner.threadId
        }
        if (source == null || source.optBoolean("protected") ||
            !source.quotableText().startsWith(reply.getString("quote"), reply.getInt("quote_position"))) {
            throw ApiException(denied)
        }
    }

    private fun withAccess(bot: JSONObject, chat: JSONObject, show: (ChatAccess) -> Unit) {
        val owner = draft
        val screenBot = currentBot?.optLong("id")
        val screenChat = currentChat?.optLong("id")
        bgTask {
            val access = try { accessNow(bot, chat) } catch (_: Exception) {
                toast("לא ניתן לאמת את הרשאות הבוט. פעולות הדורשות הרשאה לא יוצגו.")
                ChatAccess(ChatKind.UNKNOWN)
            }
            post {
                if (owner === draft && store.isCurrent(bot) && currentBot?.optLong("id") == screenBot && currentChat?.optLong("id") == screenChat) show(access)
            }
            null
        }
    }
    private var permissionSheet: AlertDialog? = null
    private var permissionTarget: Pair<Long, Long>? = null
    @Volatile private var banRequest: Any? = null
    @Volatile private var adminRequest: Any? = null
    private var pendingUpload: Bundle? = null
    private var fileConfirmation: AlertDialog? = null
    private val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun color(light: String, night: String) = Color.parseColor(if (dark) night else light)
    // Adapted from Telegram Android ThemeColors and darkblue.attheme. See docs/telegram.
    private val TEAL get() = color("#116DAB", "#83CAFF")
    private val BLUE get() = color("#229AF0", "#388AC9")
    private val INK get() = color("#1A1D21", "#FAFAFA")
    private val MUTED get() = color("#60676E", "#A7B6C5")
    private val BG get() = color("#F1F3F5", "#151E27")
    private val SURFACE get() = color("#FFFFFF", "#1D2733")
    private val LINE get() = color("#D9D9D9", "#33404F")
    private val BAR get() = color("#FFFFFF", "#242D39")
    private val CHAT_BG get() = color("#DBDDBB", "#151E27")
    private val OUT get() = color("#EFFFDE", "#3E618A")
    private val IN get() = color("#FFFFFF", "#232E3B")
    private val SERVICE get() = color("#A43D563B", "#CC192633")
    private val pattern by lazy { BitmapFactory.decodeResource(resources, R.drawable.tg_pattern) }
    private fun wallpaper(): Drawable {
        val base = paletteWallpaper(0, dark)
        val mask = pattern ?: return base
        val overlay = WallpaperBitmapDrawable(mask, crop = true).apply {
            colorFilter = PorterDuffColorFilter(color("#2A31492A", "#354E799C"), PorterDuff.Mode.SRC_IN)
        }
        return LayerDrawable(arrayOf(base, overlay))
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        val hebrew = Locale.forLanguageTag("he")
        val config = Configuration().apply { setLocale(hebrew); setLayoutDirection(hebrew) }
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    private fun touch(fill: Int = Color.TRANSPARENT, radius: Int = 24) = RippleDrawable(
        ColorStateList.valueOf(0x26229AF0), bg(fill, radius), bg(Color.WHITE, radius))
    private fun avatar(title: String, id: Long, size: Int = 52) = tv(initials(title),
        if (size < 42) 15f else 20f, Color.WHITE, true).apply {
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        setPadding(0, 0, 0, 0)
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(10, if (size < 42) 15 else 20, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        background = avatarGradient(id)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun glyph(res: Int, ink: Int?, size: Int = 24) = requireNotNull(getDrawable(res)).mutate().apply {
        if (ink != null) setTint(ink)
        setBounds(0, 0, dp(size), dp(size))
    }

    private fun TextView.leading(res: Int, tint: Int? = TEAL, size: Int = 24) {
        setCompoundDrawablesRelative(glyph(res, tint, size), null, null, null)
        compoundDrawablePadding = dp(12)
    }

    private fun iconButton(kind: String, label: String, ink: Int, fill: Int = Color.TRANSPARENT,
                           action: () -> Unit) = ImageButton(this).apply {
        val size = if (kind == "add") 56 else 48
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        contentDescription = label
        tooltipText = label
        background = touch(fill, size / 2)
        val inset = if (size == 56) 12 else 11
        setPadding(dp(inset), dp(inset), dp(inset), dp(inset))
        scaleType = ImageView.ScaleType.FIT_CENTER
        setImageDrawable(if (kind == "back") TelegramBack(ink, resources.displayMetrics.density) else glyph(when (kind) {
            "add" -> if (currentBot == null) R.drawable.tg_outline_add_account else R.drawable.tg_filled_fab_compose_32
            "search" -> R.drawable.tg_outline_header_search
            "wallpaper" -> R.drawable.tg_msg_gallery
            "return" -> R.drawable.tg_menu_reply
            "send" -> R.drawable.tg_send_plane_24
            "save" -> R.drawable.tg_ic_ab_done
            "attach" -> R.drawable.tg_msg_input_attach2
            "close" -> R.drawable.tg_ic_ab_close
            "settings" -> R.drawable.tg_outline_profile_settings
            else -> R.drawable.tg_ic_ab_other
        }, ink))
        setOnClickListener { action() }
    }

    private val easeOut = PathInterpolator(.23f, 1f, .32f, 1f)
    private fun View.appear() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        alpha = .6f
        translationY = dp(8).toFloat()
        animate().alpha(1f).translationY(0f).setInterpolator(easeOut).setDuration(180).start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BAR
        window.navigationBarColor = SURFACE
        window.decorView.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        store = app.store
        wallpapers = app.wallpapers
        app.listener = this
        val migrated = store.migrateLegacyTokens()
        val bots = store.bots()
        bots.forEach { updates.startPolling(it) }
        val restoreBot = savedInstanceState?.getLong("active_bot")?.let { id ->
            val revision = savedInstanceState.getBundle("active_local_search")?.getString("revision")
            bots.find { it.optLong("id") == id && !it.optBoolean("credentials_unavailable") &&
                (revision == null || it.optString("credential_revision") == revision) }
        }
        val restoreChat = savedInstanceState?.getLong("active_chat")?.let { id ->
            restoreBot?.let { store.chats(it.optLong("id")).find { chat -> chat.optLong("id") == id } }
        }
        val previousScreen = lastNonConfigurationInstance as? RetainedScreen
        val retained = previousScreen?.takeIf {
            it.revision == restoreBot?.optString("credential_revision")
        }
        listPosition = retained?.list
        deviceState = retained?.search?.takeIf { restoreBot != null && it.belongsTo(restoreBot) }
        if (restoreBot != null && restoreChat != null) {
            val previous = retained?.composer
            if (previous?.revision == restoreBot.optString("credential_revision") && previous.chatId == restoreChat.optLong("id")) {
                draft = previous
                currentBot = restoreBot
                currentChat = restoreChat
            }
            val search = savedInstanceState?.getBundle("active_local_search")?.let { state ->
                LocalSearchView(state.getLong("message").takeIf { state.containsKey("message") })
            }
            showChat(restoreBot, restoreChat, threadId = savedInstanceState?.getLong("active_thread") ?: 0,
                fromSearch = search, resumeAt = retained?.reading?.takeIf { previous === draft })
        }
        else if (restoreBot != null && deviceState != null) openDeviceSearch(restoreBot)
        else if (restoreBot != null) showChats(restoreBot) else showBots()
        if (savedInstanceState?.getBoolean("wallpaper_gallery_open") == true) pendingWallpaper = activeWallpaperChat()
        pendingUpload = savedInstanceState?.getBundle("upload")
        previousScreen?.media?.let { session ->
            if (retained?.composer === draft && session.target.scope == draft.scope &&
                session.target.botId == currentBot?.optLong("id")) mediaSession = session
            else session.close()
        }
        if (!migrated) toast("לא ניתן להצפין טוקנים ישנים. הטוקנים לא נמחקו, נסה לפתוח מחדש את האפליקציה.")
    }

    override fun onRetainNonConfigurationInstance(): Any? {
        val bot = currentBot ?: return null
        captureList()
        devicePanel?.capture()
        rememberInput()
        val active = draft.takeIf { currentChat != null }
        return RetainedScreen(bot.getString("credential_revision"), listPosition, active,
            if (active != null) root?.let(::readingPosition) else null, deviceState,
            mediaSession?.also { it.changed = null; mediaSession = null })
    }

    @Suppress("DEPRECATION")
    @Deprecated("Legacy back navigation for Android 8 and later")
    override fun onBackPressed() {
        val bot = currentBot
        when {
            mediaSession != null -> closeMedia()
            chatSearch != null -> chatSearch?.close()
            bot == null -> super.onBackPressed()
            devicePanel != null -> showChats(bot)
            currentChat != null -> backFromChat(bot)
            else -> showBots()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        currentBot?.let { outState.putLong("active_bot", it.optLong("id")) }
        currentChat?.let { outState.putLong("active_chat", it.optLong("id")) }
        outState.putLong("active_thread", draft.threadId)
        localSearchView?.let { search ->
            outState.putBundle("active_local_search", Bundle().apply {
                putString("revision", currentBot?.optString("credential_revision"))
                search.messageId?.let { putLong("message", it) }
            })
        }
        outState.putBundle("upload", pendingUpload)
        outState.putBoolean("wallpaper_gallery_open", pendingWallpaper != null)
    }

    override fun onResume() {
        super.onResume()
        mediaSession?.let { observeMedia(it) }
    }

    override fun onPause() {
        banRequest = null
        adminRequest = null
        mediaSession?.changed = null
        super.onPause()
    }

    override fun onDestroy() {
        activeInput = null
        permissionSheet?.dismiss()
        closeMedia()
        fileConfirmation?.dismiss()
        fileConfirmation = null
        devicePanel?.dispose()
        devicePanel = null
        chatSearch?.dispose()
        chatSearch = null
        if (app.listener === this) app.listener = null
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun post(action: () -> Unit) = ui.post {
        if (!isFinishing && !isDestroyed) action()
    }

    override fun onNotice(message: String) {
        if (hasWindowFocus()) toast(message)
    }

    private val connectionLabels = mutableMapOf<String, TextView>()

    override fun onConnection(revision: String, status: PollStatus) {
        connectionLabels[revision]?.displayStatus(status)
        val bot = currentBot ?: return
        val chat = currentChat ?: return
        if (status.state == Connection.ONLINE && bot.optString("credential_revision") == revision &&
            accessByChat[accessKey(bot, chat)]?.kind == ChatKind.UNKNOWN) loadComposerAccess(bot, chat)
    }

    private fun TextView.displayStatus(status: PollStatus) {
        text = status.label
        val dot = when (status.state) {
            Connection.ONLINE -> color("#30B54A", "#54C872")
            Connection.CONNECTING -> BLUE
            Connection.TOKEN, Connection.STORAGE -> color("#CB3343", "#FF7882")
            else -> color("#DD9028", "#FFC55F")
        }
        compoundDrawablePadding = dp(6)
        setCompoundDrawablesRelative(bg(dot, 4).apply { setBounds(0, 0, dp(8), dp(8)) }, null, null, null)
    }

    private fun connectionLabel(bot: JSONObject): TextView {
        val revision = bot.optString("credential_revision")
        return tv("", 13f, MUTED).apply {
            displayStatus(updates.status(revision))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPaddingRelative(dp(16), dp(4), dp(16), dp(8))
            connectionLabels[revision] = this
        }
    }

    private val refresh = Runnable {
        val bot = currentBot ?: return@Runnable
        val chat = currentChat
        when {
            chat != null -> showChat(bot, chat, keepScroll = true)
            devicePanel != null -> devicePanel?.refresh()
            else -> dialogs?.refresh() ?: showChats(bot)
        }
    }

    override fun onChanged(botId: Long, chatId: Long, roleChanged: Boolean) {
        mediaSession?.target?.let {
            if (it.botId == botId && it.scope.chat == chatId && !it.available(store)) closeMedia()
        }
        if (roleChanged) {
            accessByChat.remove(botId to chatId)
            if (permissionTarget == (botId to chatId)) permissionSheet?.dismiss()
        }
        val bot = currentBot?.takeIf { it.optLong("id") == botId } ?: return
        val chat = currentChat
        if (chat != null && chat.optLong("id") != chatId) return
        if (roleChanged && chat != null) {
            if (localSearchView != null) {
                // Drop permissions from any earlier manual refresh without making an automatic request.
                accessRequest++
                activeComposer?.invoke(ChatAccess(ChatKind.UNKNOWN))
            } else loadComposerAccess(bot, chat)
        }
        // Collapse bursts of updates into a single render without delaying later batches.
        if (!refreshPending) {
            refreshPending = true
            ui.postDelayed({ refreshPending = false; refresh.run() }, 100)
        }
    }
    private var refreshPending = false

    // ---------- helpers ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun bg(color: Int, radius: Int = 18): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun tv(text: String, size: Float = 16f, color: Int = INK, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            if (bold) setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
    private fun btn(text: String, filled: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 15f
        background = touch(if (filled) TEAL else SURFACE, 24)
        setTextColor(if (filled && dark) BG else if (filled) Color.WHITE else TEAL)
        minHeight = dp(48); minimumHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
        setOnClickListener { onClick() }
    }
    private fun rememberInput() {
        val field = activeInput as? ComposerField ?: return
        if (field.owner !== draft || chatSearch != null || !field.isEnabled || field.selectionStart < 0) return
        field.position.apply {
            start = field.selectionStart
            end = field.selectionEnd
            focus = field.hasFocus()
        }
    }

    private class ComposerField(context: android.content.Context, val owner: Composer) : EditText(context) {
        val position = owner.position
        var renderDelivery: (() -> Unit)? = null

        // Follow Telegram ChatActivityEnterView.setFieldFocused: respect touch exploration.
        fun restorePosition() {
            if (position.focus && context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
                    ?.isTouchExplorationEnabled != true) requestFocus()
            fun offset(index: Int) = if (index < 0) length() else index.coerceAtMost(length())
            setSelection(offset(position.start), offset(position.end))
        }

        var cursorChanged: (() -> Unit)? = null
        override fun onSelectionChanged(start: Int, end: Int) {
            super.onSelectionChanged(start, end)
            cursorChanged?.invoke()
        }
    }

    private fun input(hint: String, multi: Boolean = false, type: Int = InputType.TYPE_CLASS_TEXT,
                      field: EditText = EditText(this)) = field.apply {
        this.hint = hint; textSize = 16f; background = bg(BG, 14)
        minHeight = dp(48)
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        setTextColor(INK); setHintTextColor(MUTED)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        inputType = if (multi) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE else type
        if (multi) minLines = 3
        if (type and InputType.TYPE_MASK_CLASS in setOf(InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE))
            textDirection = View.TEXT_DIRECTION_LTR
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(4), dp(6), dp(4), dp(6)) }
    }
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = bg(SURFACE, 14)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(12), dp(6), dp(12), dp(6)) }
        elevation = 0f
    }
    private fun screen(title: String, back: (() -> Unit)? = null, actions: List<Pair<String, () -> Unit>> = emptyList(),
                       isChat: Boolean = false, subtitle: String? = null, avatarId: Long? = null,
                       onIdentity: (() -> Unit)? = null, dialogList: ListView? = null): LinearLayout {
        banRequest = null
        adminRequest = null
        permissionSheet?.dismiss()
        closeMedia()
        devicePanel?.dispose()
        devicePanel = null
        chatSearch?.dispose()
        chatSearch = null
        connectionLabels.clear()
        dialogs = null
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(if (isChat) CHAT_BG else BG)
            layoutDirection = View.LAYOUT_DIRECTION_RTL; textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        }
        val barHeight = dp(when {
            resources.configuration.smallestScreenWidthDp >= 600 -> 58
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE -> 48
            else -> 56
        })
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BAR); minimumHeight = barHeight; elevation = dp(1).toFloat()
            setPaddingRelative(dp(4), 0, dp(6), 0)
        }
        if (back != null) bar.addView(iconButton("back", "חזרה", INK, BG, back))
        val identity = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = barHeight
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPaddingRelative(dp(if (back == null) 16 else 0), 0, dp(4), 0)
            avatarId?.let { addView(avatar(title, it, 40).apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6) }) }
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(dp(if (avatarId == null) 0 else 8), 0, 0, 0)
                addView(tv(title, if (avatarId != null) 17f else 20f, INK, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                if (subtitle != null) addView(tv(subtitle, 13f, MUTED).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (onIdentity != null) {
                background = touch()
                contentDescription = "$title · " + if (isChat) "מידע על הצ׳אט" else "החלפת בוט"
                setOnClickListener { onIdentity() }
            }
        }
        bar.addView(identity)
        val add = actions.firstOrNull { it.first.startsWith("＋") }
        val cluster = LinearLayout(this).apply { background = bg(BG, 24) }
        actions.filterNot { it === add }.forEach { (label, fn) ->
            val kind = when (label) {
                "רקע הצ'אט" -> "wallpaper"
                "חיפוש בשיחה" -> "search"
                "ניהול הבוט" -> "settings"
                else -> "more"
            }
            cluster.addView(iconButton(kind, label, INK, action = fn))
        }
        if (cluster.childCount > 0) bar.addView(cluster)
        outer.addView(bar)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isFillViewport = true
            if (!isChat) setBackgroundColor(SURFACE)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(0, dp(if (isChat) 10 else 0), 0, dp(8))
            if (isChat) gravity = Gravity.BOTTOM
        }
        if (dialogList == null) scroll.addView(content) else dialogList.addHeaderView(content, null, true)
        if (isChat) {
            val frame = FrameLayout(this)
            frame.addView(scroll, FrameLayout.LayoutParams(-1, -1))
            val floating = FrameLayout(this).apply { tag = "chat_side_controls" }
            frame.addView(floating, FrameLayout.LayoutParams(-1, -1))
            val owner = draft
            val returnButton = iconButton("return", "חזרה להודעה שממנה קפצתם", TEAL, SURFACE) {
                if (root === content) owner.returnMessageId?.let { id ->
                    owner.returnMessageId = null
                    showReturnButton(content)
                    revealMessage(content, id)
                }
            }.apply {
                tag = RETURN_BUTTON
                elevation = dp(3).toFloat()
                visibility = View.GONE
            }
            floating.addView(returnButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(10); bottomMargin = dp(64)
            })
            val bottom = iconButton("back", "חזרה לתחתית השיחה", INK, SURFACE) {
                owner.returnMessageId = null
                returnButton.visibility = View.GONE
                if (owner.window.hasNewer) restoreWindow(content, ReadingPosition.BOTTOM)
                else scroll.smoothScrollTo(0, content.height)
            }.apply {
                rotation = 90f
                elevation = dp(3).toFloat()
                visibility = View.GONE
            }
            floating.addView(bottom, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(10); bottomMargin = dp(10)
            })
            fun updateBottom() {
                val show = owner.window.hasNewer || content.height - scroll.height - scroll.scrollY > dp(72)
                if (show && bottom.visibility != View.VISIBLE) bottom.appear()
                bottom.visibility = if (show) View.VISIBLE else View.GONE
            }
            val loadEarlier = Runnable {
                if (root === content && scroll.scrollY <= dp(160)) extendMessages(content, older = true)
            }
            val loadLater = Runnable {
                if (root === content && content.height - scroll.height - scroll.scrollY <= dp(160))
                    extendMessages(content, older = false)
            }
            scroll.setOnScrollChangeListener { _, _, y, _, oldY ->
                updateBottom()
                if (owner.window.hasNewer && y > oldY && content.height - scroll.height - y <= dp(160)) {
                    scroll.removeCallbacks(loadLater)
                    scroll.postDelayed(loadLater, 80)
                }
                if (owner.window.hasOlder && y < oldY && y <= dp(160)) {
                    scroll.removeCallbacks(loadEarlier)
                    scroll.postDelayed(loadEarlier, 80)
                }
            }
            content.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateBottom() }
            outer.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        } else if (add != null) {
            if (dialogList == null) content.setPadding(0, 0, 0, dp(92))
            val frame = FrameLayout(this)
            frame.addView(dialogList ?: scroll, FrameLayout.LayoutParams(-1, -1))
            frame.addView(iconButton("add", add.first.removePrefix("＋").trim(), Color.WHITE, BLUE, add.second).apply {
                elevation = dp(5).toFloat()
            }, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(16); bottomMargin = dp(16)
            })
            outer.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        root = content
        val navigation = window.decorView.findViewById<ViewGroup>(android.R.id.content)?.childCount == 1
        setContentView(outer)
        if (navigation && (isChat || add != null && currentBot == null)) outer.appear()
        return content
    }
    private fun chatKindLabel(chat: JSONObject) = when (chat.optString("type")) {
        "private" -> "שיחה פרטית"; "group", "supergroup" -> "קבוצה"; "channel" -> "ערוץ"; else -> "צ'אט"
    }
    // Same dialog geometry for bots and chats. Rebind every mutable field when recycled.
    private inner class DialogRow(status: TextView? = null) : LinearLayout(this@MainActivity) {
        private val badge = avatar("", 0)
        private val name = tv("", 17f, INK, true)
        private val clock = tv("", 12f, MUTED)
        private val summary = tv("", 15f, MUTED)
        private val more = iconButton("more", "", MUTED) {}
        private val row = LinearLayout(this@MainActivity)

        init {
            orientation = VERTICAL
            row.apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(70)
                setPaddingRelative(dp(11), dp(7), dp(4), dp(7))
                background = touch(SURFACE, 0)
                addView(badge)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = VERTICAL
                    setPaddingRelative(dp(10), 0, dp(4), 0)
                    addView(LinearLayout(this@MainActivity).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        name.maxLines = 1
                        name.ellipsize = TextUtils.TruncateAt.END
                        addView(name, LayoutParams(0, -2, 1f))
                        clock.textDirection = View.TEXT_DIRECTION_LTR
                        addView(clock)
                    })
                    summary.maxLines = 1
                    summary.ellipsize = TextUtils.TruncateAt.END
                    addView(summary)
                    status?.let { it.setPadding(dp(4), 0, dp(4), 0); addView(it) }
                }, LayoutParams(0, -2, 1f))
                addView(more)
            }
            addView(row)
            addView(View(this@MainActivity).apply { setBackgroundColor(LINE) },
                LayoutParams(-1, 1).apply { marginStart = dp(77) })
        }

        fun open() = row.performClick()

        fun bind(title: String, sub: String, id: Long, time: String? = null,
                 action: () -> Unit, options: () -> Unit) {
            tag = id
            name.text = title
            summary.text = sub
            clock.text = time.orEmpty()
            clock.visibility = if (time.isNullOrEmpty()) GONE else VISIBLE
            badge.text = initials(title)
            badge.background = avatarGradient(id)
            more.contentDescription = "אפשרויות עבור $title"
            more.tooltipText = more.contentDescription
            more.setOnClickListener { options() }
            row.setOnClickListener { action() }
            row.setOnLongClickListener { options(); true }
        }
    }

    private fun toast(msg: String) = post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    private fun api(bot: JSONObject) = updates.api(bot)
    private fun bgTask(work: () -> String?) {
        thread {
            try { work()?.let { toast(it) } }
            catch (e: Exception) {
                val message = (e as? ApiException)?.displayMessage() ?: "הפעולה לא הושלמה"
                toast("שגיאה: $message")
            }
        }
    }
    private fun dialog(title: String, view: View, ok: String = "אישור", sensitive: Boolean = false, onOk: () -> Unit) {
        val scroll = ScrollView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(view)
        }
        val dialog = AlertDialog.Builder(this).setCustomTitle(menuTitle(title)).setView(scroll)
            .setPositiveButton(ok, null).setNegativeButton("ביטול", null).create()
        if (sensitive) dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.present()
        dialog.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                onOk()
                dialog.dismiss()
            } catch (e: ApiException) {
                toast(e.displayMessage())
            }
        }
    }
    private fun menuTitle(title: String) = tv(title, 19f, INK, true).apply {
        setPaddingRelative(dp(24), dp(17), dp(24), dp(11))
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }
    private fun AlertDialog.present(sheet: Boolean = false): AlertDialog {
        val panel = requireNotNull(window)
        panel.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        panel.setBackgroundDrawable(bg(SURFACE, 24))
        panel.decorView.clipToOutline = true
        val compact = sheet && resources.configuration.smallestScreenWidthDp < 600
        if (compact) panel.setGravity(Gravity.BOTTOM)
        show()
        panel.setLayout(minOf(dp(520), resources.displayMetrics.widthPixels - dp(if (compact) 16 else 36)), -2)
        if (compact) panel.attributes = panel.attributes.apply { y = dp(8) }
        panel.setDimAmount(.35f)
        listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEUTRAL).forEach {
            getButton(it)?.apply { setTextColor(TEAL); minHeight = dp(48); isAllCaps = false }
        }
        if (sheet) listView?.apply {
            divider = null
            setPadding(0, 0, 0, dp(8))
            appear()
        }
        return this
    }

    private fun menuRow(label: String): TextView {
        val danger = label.startsWith("מחק") || label.startsWith("כן, מחק") || label.startsWith("נקה היסטוריה")
        val icon = when {
            danger -> R.drawable.tg_msg_delete
            label == "תגובה" || label == "בחירת ציטוט" -> R.drawable.tg_menu_reply
            label.startsWith("העבר") -> R.drawable.tg_msg_forward
            label.startsWith("העתק") -> R.drawable.tg_msg_copy
            label.startsWith("הצמד") || label == "הסר הצמדה" -> R.drawable.tg_msg_pin
            label == "עריכה" || label.startsWith("תיאור") || label == "שם הבוט" -> R.drawable.tg_msg_edit
            label == "תמונה" -> R.drawable.tg_msg_photos
            label == "קובץ" -> R.drawable.tg_msg_input_attach2
            label == "הוסף בוט" -> R.drawable.tg_outline_add_account
            label == "מידע על הבוט" -> R.drawable.tg_settings_account
            label == "הרשאות הבוט" || label.startsWith("שרת עדכונים") -> R.drawable.tg_settings_privacy
            label.startsWith("שמירת היסטוריה") -> R.drawable.tg_settings_data
            label.startsWith("פקודות") -> R.drawable.tg_settings_chat
            else -> null
        }
        val ink = if (danger) color("#C83142", "#FF808A") else INK
        return tv(label, 16f, ink).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minimumHeight = dp(50)
            setPaddingRelative(dp(20), dp(10), dp(20), dp(10))
            if (icon != null) {
                val settings = icon in setOf(R.drawable.tg_settings_account, R.drawable.tg_settings_data,
                    R.drawable.tg_settings_privacy, R.drawable.tg_settings_chat)
                if (settings) {
                    val tile = when (icon) {
                        R.drawable.tg_settings_account -> "#229AF0"
                        R.drawable.tg_settings_data -> "#32B45C"
                        R.drawable.tg_settings_privacy -> "#8A6DE0"
                        else -> "#F39436"
                    }
                    val image = LayerDrawable(arrayOf(bg(Color.parseColor(tile), 8), glyph(icon, Color.WHITE)))
                    image.setLayerInset(1, dp(3), dp(3), dp(3), dp(3))
                    image.setBounds(0, 0, dp(30), dp(30))
                    setCompoundDrawablesRelative(image, null, null, null)
                    compoundDrawablePadding = dp(12)
                } else leading(icon, if (danger) ink else MUTED)
            }
        }
    }

    private fun menu(title: String, items: List<Pair<String, () -> Unit>>) {
        val rows = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position].first
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup) = menuRow(getItem(position))
        }
        AlertDialog.Builder(this).setCustomTitle(menuTitle(title))
            .setAdapter(rows) { _, i -> items[i].second() }.create().present(sheet = true)
    }
    private fun form(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(4))
        views.forEach { addView(it) }
    }
    private fun fmtDate(sec: Long): String =
        if (sec == 0L) "" else SimpleDateFormat("dd/MM HH:mm", Locale("he")).format(Date(sec * 1000))
    private fun emptyState(icon: Int, title: String, note: String) = card().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        addView(ImageView(this@MainActivity).apply {
            setImageDrawable(glyph(icon, BLUE, 48))
            background = bg(BG, 48)
            setPadding(dp(20), dp(20), dp(20), dp(20))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(88), dp(88)).apply { setMargins(0, dp(24), 0, dp(14)) })
        addView(tv(title, 20f, INK, true).apply { textAlignment = View.TEXT_ALIGNMENT_CENTER })
        addView(tv(note, 15f, MUTED).apply {
            setPadding(dp(10), dp(8), dp(10), dp(16)); textAlignment = View.TEXT_ALIGNMENT_CENTER
        })
    }

    // ---------- bots screen ----------
    private fun showBots() {
        deviceState = null
        listPosition = null
        currentBot = null; currentChat = null; activeComposer = null; localSearchView = null
        draft = Composer("", 0); activeInput = null
        val content = screen("BotDeck", actions = listOf("＋ הוסף בוט" to { addBotDialog() }), subtitle = "הבוטים שלי")
        val bots = store.bots()
        if (bots.isEmpty()) {
            content.addView(emptyState(R.drawable.tg_msg_bot, "עדיין אין בוטים",
                "כדי להתחיל, צרו בוט אצל @BotFather והעתיקו את הטוקן לכאן. הטוקן נשמר מוצפן במכשיר.").apply {
                addView(btn("הוסף בוט עם טוקן") { addBotDialog() }.apply { leading(R.drawable.tg_msg_add, currentTextColor) })
            })
        }
        bots.forEach { bot ->
            val chats = store.chats(bot.optLong("id"))
            val title = bot.optString("name", "בוט")
            val locked = bot.optBoolean("credentials_unavailable")
            val handle = bot.optString("username").takeIf { it.isNotBlank() }?.let { "@$it  ·  " }.orEmpty()
            val sub = if (locked) "הטוקן לא זמין · חבר מחדש" else "$handle${chats.size} צ׳אטים"
            content.addView(DialogRow(if (locked) null else connectionLabel(bot)).apply {
                bind(title, sub, bot.optLong("id"),
                    action = { if (locked) addBotDialog() else showChats(bot) }, options = { botActions(bot) })
            })
        }
        if (bots.isNotEmpty()) content.addView(tv("טיפ: כדי שצ'אט יופיע, שלח הודעה לבוט או הוסף אותו לקבוצה. אפשר גם להוסיף צ'אט ידנית לפי מזהה או שם משתמש.", 13f, MUTED)
            .apply { setPadding(dp(20), dp(12), dp(20), dp(4)) })
    }

    private fun addBotDialog() {
        val tokenIn = input("טוקן מ־BotFather", type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            .apply { textDirection = View.TEXT_DIRECTION_LTR; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO }
        dialog("הוספת בוט", form(tokenIn), "חבר", sensitive = true) {
            val token = tokenIn.text.toString().trim()
            if (!token.matches(Regex("[0-9]+:[A-Za-z0-9_-]+"))) {
                throw ApiException("הטוקן אינו בפורמט של BotFather")
            }
            bgTask {
                val me = app.client(token).callObj("getMe")
                val previous = store.credentialRevision(me.getLong("id"))
                val bot = try { store.saveBot(me, token) } catch (_: Exception) {
                    throw ApiException("המכשיר לא הצליח לשמור את הטוקן בצורה מוצפנת")
                }
                previous?.let { runCatching { app.schedules.forget(it) } }
                updates.startPolling(bot)
                post { if (currentChat == null) showBots() }
                "הבוט @${me.optString("username")} חובר ✅"
            }
        }
    }

    // ---------- chats screen ----------
    private fun showChats(bot: JSONObject) {
        deviceState = null
        if (!store.isCurrent(bot)) { showBots(); return }
        // During recreation currentBot is not attached yet. onCreate already checked the revision.
        if (currentBot != null && currentBot?.optString("credential_revision") != bot.optString("credential_revision")) {
            listPosition = null
        } else captureList()
        activeComposer = null
        currentBot = bot; currentChat = null; localSearchView = null
        draft = Composer("", 0); activeInput = null
        val adapter = DialogAdapter(bot)
        val content = screen(bot.optString("name"), back = { showBots() }, dialogList = adapter.list,
            actions = listOf("＋ הוסף צ'אט" to { addChatDialog(bot) }, "ניהול הבוט" to { botActions(bot) }),
            subtitle = bot.optString("username").takeIf { it.isNotBlank() }?.let { "@$it" } ?: "הצ׳אטים שלי", avatarId = bot.optLong("id"), onIdentity = {
                menu("החלפת בוט", store.bots().map { other ->
                    val label = buildList {
                        add(other.optString("name").ifBlank { "בוט" })
                        other.optString("username").takeIf { it.isNotBlank() }?.let { add("@$it") }
                        if (other.optLong("id") == bot.optLong("id")) add("הבוט הפעיל")
                        if (other.optBoolean("credentials_unavailable")) add("נדרש חיבור מחדש")
                    }.joinToString(" · ")
                    label to {
                        if (other.optBoolean("credentials_unavailable")) addBotDialog() else showChats(other)
                    }
                } + ("הוסף בוט" to { addBotDialog() }))
            })
        content.addView(connectionLabel(bot))
        content.addView(tv("חיפוש במכשיר", 16f, MUTED).apply {
            background = touch(BG, 24)
            minimumHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            leading(R.drawable.tg_outline_header_search, MUTED, 22)
            setPaddingRelative(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { openDeviceSearch(bot) }
        }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(2), dp(12), dp(8)) })
        dialogs = adapter
        if (adapter.count == 0) content.addView(emptyState(R.drawable.tg_settings_chat, "אין צ׳אטים עדיין",
            "שלחו הודעה לבוט @${bot.optString("username")} או הוסיפו אותו לקבוצה. בקבוצות הבוט מקבל עדכונים בהתאם להרשאות ולהגדרות הפרטיות שלו."))
        adapter.list.adapter = adapter
        adapter.restore()
    }

    // Telegram DialogsActivity: preserve the visible dialog and its relative top (docs/telegram).
    private inner class DialogAdapter(private val bot: JSONObject) : BaseAdapter() {
        private val botId = bot.getLong("id")
        // Legacy or malformed records must not create duplicate stable IDs.
        private fun readDialogs() = store.chats(botId).filter { it.optLong("id") != 0L }.distinctBy { it.optLong("id") }
        private var chats = readDialogs()
        private var scrolling = false
        private var pendingRefresh = false
        private val previews = android.util.LruCache<Long, Store.ChatPreview>(64)
        val list = ListView(this@MainActivity).apply {
            divider = null
            setBackgroundColor(SURFACE)
            setPadding(0, 0, 0, dp(92))
            clipToPadding = false
            isSaveEnabled = false
            itemsCanFocus = true
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) = Unit
                override fun onScrollStateChanged(view: AbsListView, scrollState: Int) {
                    scrolling = scrollState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE
                    if (!scrolling && pendingRefresh && dialogs === this@DialogAdapter) refresh()
                }
            })
            // In keyboard mode ListView skips disabled headers when restoring position zero.
            setOnItemClickListener { _, row, index, _ ->
                if (dialogs !== this@DialogAdapter) return@setOnItemClickListener
                if (index == 0) openDeviceSearch(bot)
                else (row as? DialogRow)?.open()
            }
        }

        override fun getCount() = chats.size
        override fun getItem(position: Int) = chats[position]
        override fun getItemId(position: Int) = getItem(position).getLong("id")
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val chat = getItem(position)
            val id = getItemId(position)
            val last = store.chatPreview(botId, id, previews.get(id))
            if (last == null) previews.remove(id) else previews.put(id, last)
            val topic = last?.thread ?: 0L
            val preview = (if (last?.outgoing == true) "אתם: " else "") +
                (if (topic > 0) "‎#$topic · " else "") +
                (last?.text?.ifBlank { null } ?: chatKindLabel(chat))
            val row = convertView as? DialogRow ?: DialogRow()
            row.bind(chatTitle(chat), preview, id, last?.let { msgClock(it.date) },
                action = { if (dialogs === this) showChat(bot, chat, threadId = topic) },
                options = { if (dialogs === this) chatActions(bot, chat) })
            return row
        }

        fun restore() {
            val anchor = listPosition ?: return
            val index = chats.indexOfFirst { it.optLong("id") == anchor.id }
            val target = if (index >= 0) index + list.headerViewsCount else anchor.index.coerceIn(0, count)
            list.setSelectionFromTop(target, anchor.offset)
        }

        fun refresh() {
            if (!store.isCurrent(bot)) { showBots(); return }
            // Calling setSelectionFromTop mid-fling would stop the user's scroll.
            pendingRefresh = scrolling
            if (pendingRefresh) return
            val updated = readDialogs()
            if (updated.isEmpty() != chats.isEmpty()) { showChats(bot); return }
            captureList()
            chats = updated
            notifyDataSetChanged()
            restore()
        }
    }

    private fun backFromChat(bot: JSONObject) {
        if (!store.isCurrent(bot)) showBots()
        else if (deviceState?.belongsTo(bot) == true) openDeviceSearch(bot)
        else showChats(bot)
    }

    private fun openDeviceSearch(bot: JSONObject) {
        banRequest = null
        adminRequest = null
        permissionSheet?.dismiss()
        closeMedia()
        if (!store.isCurrent(bot)) { showBots(); return }
        val previous = deviceState?.takeIf { it.belongsTo(bot) }
        captureList()
        root = null
        connectionLabels.clear()
        dialogs = null
        currentBot = bot
        currentChat = null
        activeComposer = null
        activeInput = null
        localSearchView = null
        draft = Composer("", 0)
        val state = previous ?: DeviceSearchState(bot.getLong("id"), bot.getString("credential_revision"))
        deviceState = state
        val panel = DeviceSearchPanel(bot, state)
        devicePanel = panel
        panel.open(previous == null)
    }

    // Adapted from Telegram Android DialogsActivity search expansion, text changes and
    // selection (GPLv2 or later, Nikolai Kudashov and contributors). See docs/telegram.
    private inner class DeviceSearchPanel(val bot: JSONObject, val state: DeviceSearchState) {
        private val keyboard = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        private var pending: java.util.concurrent.Future<*>? = null
        private var generation = 0
        private var hits = emptyList<LocalHit>()
        private val performSearch = Runnable { search() }
        private val query = input("שם צ׳אט, טקסט או כיתוב").apply {
            setSingleLine(true)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            contentDescription = "חיפוש במכשיר"
            background = bg(BG, 24)
            setPaddingRelative(dp(14), dp(8), dp(14), dp(8))
            setText(state.query)
            setSelection(state.cursor.coerceIn(0, length()))
        }
        private val clear = iconButton("close", "ניקוי החיפוש", MUTED) {
            query.text.clear()
            query.requestFocus()
            keyboard?.showSoftInput(query, 0)
        }
        private val status = tv("", 14f, MUTED).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPaddingRelative(dp(16), dp(8), dp(16), dp(8))
        }
        private val rows = object : BaseAdapter() {
            override fun getCount() = hits.size
            override fun getItem(position: Int) = hits[position].label
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (convertView as? SearchRow ?: SearchRow()).apply { bind(hits[position], state.selected) }
        }
        private val list = ListView(this@MainActivity).apply {
            contentDescription = "תוצאות החיפוש במכשיר"
            divider = android.graphics.drawable.ColorDrawable(LINE)
            dividerHeight = 1
            adapter = rows
            isSaveEnabled = false
            setOnItemClickListener { _, row, index, _ ->
                val hit = hits.getOrNull(index) ?: return@setOnItemClickListener
                if (devicePanel !== this@DeviceSearchPanel || hit.key != row?.tag) return@setOnItemClickListener
                val chat = store.resolveHit(bot, hit.key, state.query)
                if (chat == null) {
                    toast("התוצאה כבר אינה זמינה במכשיר")
                    refresh()
                } else {
                    capture()
                    state.selected = hit.key
                    showChat(bot, chat, threadId = hit.threadId, fromSearch = LocalSearchView(hit.messageId))
                }
            }
        }

        fun open(initial: Boolean) {
            val bar = LinearLayout(this@MainActivity).apply {
                setBackgroundColor(BAR)
                minimumHeight = dp(56)
                gravity = Gravity.CENTER_VERTICAL
                addView(iconButton("back", "סגירת החיפוש", INK) { showChats(bot) })
                addView(query, LinearLayout.LayoutParams(0, -2, 1f))
                addView(clear)
            }
            setContentView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
                setBackgroundColor(SURFACE)
                addView(bar)
                addView(status, LinearLayout.LayoutParams(-1, -2))
                addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
            })
            query.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    if (devicePanel !== this@DeviceSearchPanel) return
                    state.change(s.toString())
                    hits = emptyList()
                    rows.notifyDataSetChanged()
                    refresh(debounce = true)
                }
            })
            query.setOnEditorActionListener { _, action, _ ->
                if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) false else {
                    keyboard?.hideSoftInputFromWindow(query.windowToken, 0)
                    refresh()
                    true
                }
            }
            refresh()
            if (initial) {
                query.requestFocus()
                query.post { if (devicePanel === this) keyboard?.showSoftInput(query, 0) }
            }
        }

        fun capture() {
            state.cursor = query.selectionStart.coerceAtLeast(0)
            val first = list.getChildAt(0) ?: return
            val key = first.tag as? ResultKey ?: return
            if (hits.getOrNull(list.firstVisiblePosition)?.key != key) return
            state.index = list.firstVisiblePosition
            state.anchor = key
            state.offset = first.top - list.paddingTop
        }

        fun refresh(debounce: Boolean = false) {
            generation++
            pending?.cancel(true)
            ui.removeCallbacks(performSearch)
            clear.visibility = if (state.query.isEmpty()) View.INVISIBLE else View.VISIBLE
            if (searchKey(state.query).isEmpty()) {
                status.text = "חיפוש מקומי בצ׳אטים שברשימה ובהודעות השמורות של ${bot.optString("name")}. עד 100 תוצאות."
                return
            }
            if (hits.isEmpty()) status.text = "מחפש במכשיר…"
            ui.postDelayed(performSearch, if (debounce) 180L else 0L)
        }

        private fun search() {
            val request = generation
            val text = state.query
            pending = worker.submit {
                val found = try { store.search(bot, text) } catch (_: Exception) { null }
                if (Thread.currentThread().isInterrupted) return@submit
                post {
                    if (devicePanel !== this || request != generation) return@post
                    if (!store.isCurrent(bot)) { showBots(); return@post }
                    capture()
                    hits = found.orEmpty()
                    val start = state.restore(hits)
                    rows.notifyDataSetChanged()
                    status.text = when {
                        found == null -> "החיפוש אינו זמין כרגע"
                        hits.isEmpty() -> "לא נמצאו תוצאות במכשיר"
                        hits.size == 100 -> "מוצגות 100 התוצאות הראשונות במכשיר"
                        hits.size == 1 -> "תוצאה אחת במכשיר"
                        else -> "${hits.size} תוצאות במכשיר"
                    }
                    if (hits.isNotEmpty()) list.setSelectionFromTop(start, state.offset)
                }
            }
        }

        fun dispose() {
            ui.removeCallbacks(performSearch)
            pending?.cancel(true)
            worker.shutdownNow()
            keyboard?.hideSoftInputFromWindow(query.windowToken, 0)
        }
    }

    private inner class SearchRow : LinearLayout(this@MainActivity) {
        private val badge = avatar("", 0)
        private val name = tv("", 17f, INK, true)
        private val preview = tv("", 15f, MUTED)

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(72)
            setPaddingRelative(dp(11), dp(7), dp(12), dp(7))
            addView(badge)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = VERTICAL
                setPaddingRelative(dp(10), 0, 0, 0)
                name.maxLines = 1
                name.ellipsize = TextUtils.TruncateAt.MIDDLE
                preview.maxLines = 2
                preview.ellipsize = TextUtils.TruncateAt.END
                addView(name)
                addView(preview)
            }, LayoutParams(0, -2, 1f))
        }

        fun bind(hit: LocalHit, selected: ResultKey?) {
            tag = hit.key
            val chosen = hit.key == selected
            isActivated = chosen
            background = touch(if (chosen) color("#DCEFFF", "#27435B") else SURFACE, 0)
            badge.text = initials(chatTitle(hit.chat))
            badge.background = avatarGradient(hit.key.chatId)
            name.text = hit.title
            name.setTextColor(if (chosen) TEAL else INK)
            preview.text = if (hit.messageId == null) "צ׳אט" else hit.preview
            contentDescription = if (chosen) "התוצאה שנפתחה · ${hit.label}" else hit.label
        }
    }

    private fun addChatDialog(bot: JSONObject) {
        val idIn = input("מזהה צ'אט או שם משתמש")
        dialog("הוספת צ'אט ידנית", form(idIn), "הוסף") {
            val v = idIn.text.toString().trim(); if (v.isEmpty()) throw ApiException("חסר מזהה צ׳אט")
            bgTask {
                val chat = api(bot).callObj("getChat", JSONObject().put("chat_id", v))
                updates.rememberChat(bot, chat)
                post { if (currentBot === bot && currentChat == null && store.isCurrent(bot)) showChats(bot) }
                "הצ'אט ${chatTitle(chat)} נוסף ✅"
            }
        }
    }

    // ---------- chat screen ----------
    private var activeComposer: ((ChatAccess) -> Unit)? = null
    private var accessRequest = 0L
    private fun loadComposerAccess(bot: JSONObject, chat: JSONObject, manual: Boolean = false) {
        if (localSearchView != null && !manual) return
        val key = accessKey(bot, chat)
        val composer = activeComposer
        val request = ++accessRequest
        // Invalidate previously granted composer permissions immediately on a role change.
        if (key !in accessByChat) composer?.invoke(ChatAccess(ChatKind.UNKNOWN))
        thread {
            val access = try { accessNow(bot, chat) } catch (_: Exception) { ChatAccess(ChatKind.UNKNOWN) }
            post {
                if (request == accessRequest && activeComposer === composer && currentChat?.optLong("id") == key.second && currentBot?.optLong("id") == key.first) {
                    accessByChat[key] = access
                    composer?.invoke(access)
                }
            }
        }
    }
    private fun msgClock(sec: Long): String = if (sec <= 0) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(sec * 1000))
    private fun readingPosition(content: LinearLayout): ReadingPosition? {
        val scroll = content.parent as? ScrollView ?: return null
        if (scroll.height <= 0) return null
        val remaining = content.height - scroll.height - scroll.scrollY
        // Preserve an explicit search hit even when close to the last message.
        if (!draft.window.hasNewer && (remaining <= 0 || (localSearchView?.messageId == null && remaining <= dp(72)))) {
            return ReadingPosition.BOTTOM
        }
        return ReadingPosition.capture(content)
    }

    private fun restoreChatPosition(bot: JSONObject, chat: JSONObject) {
        // A reply or edit on a search hit must reveal the composer at that hit.
        draft.inChatSearch = null
        showChat(bot, chat, resumeAt = root?.let(::readingPosition))
    }

    private fun startReply(bot: JSONObject, chat: JSONObject, message: JSONObject) {
        draft.reply = message
        draft.edit = null
        restoreChatPosition(bot, chat)
        draft.writing.focus = true
        (activeInput as? ComposerField)?.takeIf { it.isEnabled }?.restorePosition()
    }

    private fun chooseQuote(bot: JSONObject, chat: JSONObject, m: JSONObject) {
        val owner = draft
        val source = input("בחירת ציטוט", multi = true).apply {
            setText(m.quotableText())
            keyListener = null
            setTextIsSelectable(true)
            maxLines = 10
            contentDescription = "טקסט המקור לבחירת ציטוט"
        }
        dialog("בחירת ציטוט", form(tv("לחצו לחיצה ארוכה וסמנו את הקטע לתגובה", 14f, MUTED), source), "ציטוט") {
            if (draft !== owner || !store.isCurrent(bot)) return@dialog
            startReply(bot, chat, m.withQuote(minOf(source.selectionStart, source.selectionEnd),
                maxOf(source.selectionStart, source.selectionEnd)))
        }
    }

    // Adapted from Telegram Android ChatActivity.onPageDownClicked / returnToMessageId.
    // Keep the direct jump to the newest local message as a separate accessible action.
    private fun showReturnButton(content: LinearLayout) {
        val frame = content.parent.parent as FrameLayout
        val button = frame.findViewWithTag<View>(RETURN_BUTTON) ?: return
        val id = draft.returnMessageId
        if (id == null) {
            button.visibility = View.GONE
        } else if (button.visibility != View.VISIBLE) {
            button.visibility = View.VISIBLE
            button.appear()
        }
    }

    private fun restoreWindow(content: LinearLayout, position: ReadingPosition) {
        if (root !== content) return
        val bot = currentBot ?: return
        val chat = currentChat ?: return
        if (!store.isCurrent(bot)) return
        if (position == ReadingPosition.BOTTOM && draft.window.hasNewer) {
            renderMessages(bot, chat, content, false, jumpId = 0L)
        } else if (position.id != null && draft.window.hasNewer) {
            renderMessages(bot, chat, content, false, jumpId = position.id)
        } else position.id?.let { messageView(content, it) }
        androidx.core.view.OneShotPreDrawListener.add(content) {
            if (root === content && draft.inChatSearch?.selectedId == null)
                (content.parent as ScrollView).scrollTo(0, position.resolve(content))
        }
        content.invalidate()
    }

    private fun extendMessages(content: LinearLayout, older: Boolean) {
        if (root !== content || !(if (older) draft.window.hasOlder else draft.window.hasNewer)) return
        val bot = currentBot ?: return
        val chat = currentChat ?: return
        if (!store.isCurrent(bot)) return
        renderMessages(bot, chat, content, false, ReadingPosition.capture(content), prepend = older, append = !older)
    }

    private fun messageView(content: LinearLayout, id: Long): View? {
        if (root !== content || id <= 0) return null
        content.findViewWithTag<View>(id)?.let { return it }
        if (!draft.window.hasOlder && !draft.window.hasNewer) return null
        val bot = currentBot ?: return null
        val chat = currentChat ?: return null
        if (!store.isCurrent(bot)) return null
        renderMessages(bot, chat, content, false, jumpId = id)
        return content.findViewWithTag(id)
    }

    private fun revealMessage(content: LinearLayout, id: Long, fromId: Long = 0) {
        if (root !== content) return
        val target = messageView(content, id)
        if (target == null) {
            toast("הודעת המקור אינה שמורה במכשיר בשיחה ובנושא האלה. לבוט אין גישה להיסטוריה המלאה.")
            return
        }
        val scroll = content.parent as ScrollView
        if (fromId > 0 && fromId != id) {
            draft.returnMessageId = fromId
            showReturnButton(content)
        }
        if (target.height == 0 || content.isLayoutRequested) {
            androidx.core.view.OneShotPreDrawListener.add(scroll) {
                if (root === content && target.parent === content) {
                    scroll.scrollTo(0, (target.top - (scroll.height - target.height).coerceAtLeast(0) / 2).coerceAtLeast(0))
                }
            }
        } else {
            val inset = ((scroll.height - target.height) / 2).coerceAtLeast(dp(8))
            scroll.smoothScrollTo(0, (target.top - inset).coerceAtLeast(0))
        }
        val tint = bg(0x55229AF0, 16)
        target.foreground = tint
        target.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
        target.postDelayed({ if (target.foreground === tint) target.foreground = null }, 1500)
    }

    private fun renderMessages(bot: JSONObject, chat: JSONObject, content: LinearLayout,
                               scrollToEnd: Boolean, resumeAt: ReadingPosition? = null,
                               jumpId: Long? = null, prepend: Boolean = false, append: Boolean = false) {
        val focusId = localSearchView?.messageId
        var match: View? = null
        val scroll = content.parent as ScrollView
        val position = resumeAt ?: if (!scrollToEnd) readingPosition(content) else null
        val priorHeight = content.height
        val rows = MessageRows(content)
        val all = store.messages(bot.optLong("id"), chat.optLong("id"))
            .filter { it.optLong("thread") == draft.threadId }
        val destination = jumpId ?: focusId?.takeIf { scrollToEnd && position == null }
        val msgs = draft.window.visible(all, prepend, append, destination, position?.id)
        if (draft.window.hasOlder) rows.add(btn("הצגת הודעות קודמות", false) {
            extendMessages(content, older = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL }
        })
        if (msgs.isEmpty()) rows.add(tv("עדיין אין הודעות", 14f, Color.WHITE).apply {
            background = bg(SERVICE, 14)
            setPadding(dp(14), dp(5), dp(14), dp(5))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12)
            }
        })
        var previousDay = ""
        val dayFmt = SimpleDateFormat("d MMMM yyyy", Locale.forLanguageTag("he"))
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val days = msgs.map { m ->
            val sec = m.optLong("date")
            if (sec > 0) dayFmt.format(Date(sec * 1000)) else ""
        }
        val width = (resources.displayMetrics.widthPixels * 0.78).toInt().coerceAtMost(dp(480))
        fun bubbleText() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val group = chat.optString("type") in setOf("group", "supergroup")
        val byId = all.filter { it.optLong("id") > 0 }.associateBy { it.optLong("id") }
        msgs.forEachIndexed { index, m ->
            val sec = m.optLong("date")
            val day = days[index]
            if (day.isNotEmpty() && day != previousDay) {
                previousDay = day
                rows.add(rows.takeDate(day) ?: tv(day, 13f, Color.WHITE, true).apply {
                    background = bg(SERVICE, 14)
                    setPadding(dp(10), dp(3), dp(10), dp(4))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, dp(6), 0, dp(8))
                    }
                })
            }
            val out = m.optBoolean("outgoing")
            val service = m.optBoolean("service") || m.optLong("id") <= 0
            fun adjacent(neighbor: Int): Boolean {
                val other = msgs.getOrNull(neighbor) ?: return false
                return !service && !other.optBoolean("service") && other.optLong("id") > 0 &&
                    other.optBoolean("outgoing") == out && other.optLong("from_id") == m.optLong("from_id") &&
                    sec > 0 && kotlin.math.abs(other.optLong("date") - sec) <= 300 && days[neighbor] == day
            }
            val above = adjacent(index - 1)
            val below = adjacent(index + 1)
            val sourceId = if (m.optBoolean("external_reply")) 0L else m.optLong("reply_to")
            val id = m.optLong("id")
            val time = if (sec > 0) timeFmt.format(Date(sec * 1000)) else ""
            val binding = BubbleBinding(m, byId[sourceId], above, below, focusId == id, width, time)
            val existing = rows.takeCell(id, binding)
            if (existing != null) {
                if (id == focusId) match = existing
                rows.add(existing)
                return@forEachIndexed
            }
            val bubble = ReplyCell(this).apply {
                this.binding = binding
                if (m.optLong("id") > 0) tag = m.optLong("id")
                orientation = LinearLayout.VERTICAL
                minimumWidth = dp(56)
                background = if (service) bg(SERVICE, 16) else TelegramBubble(if (out) OUT else IN,
                    resources.displayMetrics.density, out, above, below, if (focusId == m.optLong("id")) TEAL else null)
                setPadding(dp(if (out || service) 9 else 15), dp(6), dp(if (out && !service) 15 else 9), dp(5))
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                    gravity = if (service) Gravity.CENTER_HORIZONTAL else if (out) Gravity.START else Gravity.END
                    setMargins(dp(5), dp(if (above) -2 else 2), dp(5), 0)
                }
            }
            if (group && !out && !service && !above) bubble.addView(tv(m.optString("from"), 14f, TEAL, true).apply {
                maxWidth = width; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, bubbleText())
            if (sourceId > 0 || m.has("quote") || m.optBoolean("external_reply")) {
                val source = byId[sourceId]
                val snippet = m.optString("quote").ifBlank { source?.optString("text").orEmpty() }
                    .ifBlank { "תגובה להודעה" }.take(140)
                val sender = if (source?.optBoolean("outgoing") == true) bot.optString("name", "הבוט")
                    else source?.optString("from").orEmpty().ifBlank { "הודעת המקור" }
                bubble.addView(tv("$sender\n$snippet", 14f,
                    if (dark && out) Color.WHITE else TEAL, true).apply {
                    maxWidth = width
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    minimumHeight = dp(48)
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    background = touch(color("#150E76A8", "#225BC1FF"), 7)
                    setCompoundDrawablesRelative(bg(currentTextColor, 2).apply {
                        setBounds(0, 0, dp(3), dp(34))
                    }, null, null, null)
                    compoundDrawablePadding = dp(7)
                    setPaddingRelative(dp(4), dp(3), dp(8), dp(3))
                    contentDescription = "מעבר להודעת המקור · $sender · $snippet"
                    setOnClickListener { revealMessage(content, sourceId, m.optLong("id")) }
                    setOnLongClickListener { bubble.performLongClick() }
                }, bubbleText())
            }
            val body = tv(m.optString("text"), if (service) 13f else 16f, if (service) Color.WHITE else INK).apply {
                tag = ChatSearchPanel.BODY
                maxWidth = width; textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL; textAlignment = View.TEXT_ALIGNMENT_TEXT_START
            }
            bubble.addView(body, bubbleText())
            m.optJSONObject("media")?.let { media ->
                val photo = media.optBoolean("photo")
                val label = if (photo) "פתיחת תמונה" else "פתיחת מסמך"
                bubble.addView(btn(label, false) {
                    if (photo) openMedia(bot, chat, m, media)
                    else menu("להוריד ולפתוח את המסמך ביישום חיצוני? היישום יקבל גישה לקובץ.",
                        listOf("הורדה ופתיחה" to { openMedia(bot, chat, m, media) }))
                }.apply {
                    leading(if (photo) R.drawable.tg_msg_photos else R.drawable.tg_msg_download)
                    background = touch(color("#12229AF0", "#264DABF0"))
                    contentDescription = "$label · ${m.optString("from")} · ${fmtDate(sec)}"
                })
            }
            if (!service) {
                val clock = tv(time + if (out) "  ✓" else "", 12f,
                    if (out) color("#397437", "#D2E9FF") else MUTED).apply {
                    textDirection = View.TEXT_DIRECTION_LTR
                }
                val compact = bubble.childCount == 1 && body.text.length <= 80 && '\n' !in body.text &&
                    body.paint.measureText(body.text.toString()) + clock.paint.measureText(clock.text.toString()) + dp(24) <= width
                if (compact) {
                    bubble.orientation = LinearLayout.HORIZONTAL
                    bubble.gravity = Gravity.BOTTOM
                    bubble.isBaselineAligned = false
                }
                bubble.addView(clock, bubbleText().apply {
                    gravity = if (compact) Gravity.BOTTOM else Gravity.START
                    if (compact) marginStart = dp(5)
                })
            }
            if (m.optLong("id") > 0) {
                bubble.isFocusable = true
                if (!service) bubble.onReply = {
                    if (root === content) withAccess(bot, chat) { access ->
                        if (access.canSend(SendKind.TEXT)) startReply(bot, chat, m)
                        else toast("אין הרשאה להשיב בצ׳אט")
                    }
                }
                bubble.setOnLongClickListener { messageActions(bot, chat, m); true }
                bubble.setOnKeyListener { _, key, event ->
                    if (key == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_UP)
                        bubble.performLongClick() else false
                }
            }
            if (m.optLong("id") == focusId) {
                match = bubble
                bubble.isActivated = true
                (bubble.background as? GradientDrawable)?.setStroke(dp(2), TEAL)
            }
            rows.add(bubble)
        }
        if (draft.window.hasNewer) rows.add(btn("הצגת הודעות מאוחרות יותר", false) {
            extendMessages(content, older = false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL }
        })
        rows.applyChanges()
        draft.returnMessageId?.let { if (it !in byId) draft.returnMessageId = null }
        showReturnButton(content)
        if (jumpId != null) return // caller will position the new destination after layout
        if (prepend || append) {
            chatSearch?.onPageExtended()
            androidx.core.view.OneShotPreDrawListener.add(scroll) {
                if (root !== content || position == null) return@add
                // A screen full of service events may have no stable Telegram ID.
                val y = if (prepend && position.id == null && position != ReadingPosition.BOTTOM)
                    position.fallbackY + (content.height - priorHeight) else position.resolve(content)
                scroll.scrollTo(0, y.coerceAtLeast(0))
            }
            return
        }
        chatSearch?.refresh()
        scroll.post {
            if (root !== content) return@post
            val target = match
            if (position != null) {
                scroll.scrollTo(0, position.resolve(content))
            } else if (target != null) {
                scroll.scrollTo(0, (target.top - dp(16)).coerceAtLeast(0))
                target.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
            } else {
                if (focusId != null && scrollToEnd) toast("ההודעה כבר אינה שמורה במכשיר")
                scroll.scrollTo(0, content.height)
            }
        }
    }

    private var mediaSession: MediaSession? = null
    private var mediaDialog: android.app.Dialog? = null
    private var downloadStatus: TextView? = null

    private fun closeMedia() {
        mediaSession?.close()
        mediaSession = null
        mediaDialog?.dismiss()
        mediaDialog = null
        downloadStatus = null
    }

    private fun openMedia(bot: JSONObject, chat: JSONObject, message: JSONObject, media: JSONObject) {
        if (draft.revision != bot.optString("credential_revision") || draft.chatId != chat.optLong("id") ||
            draft.threadId != message.optLong("thread")) return
        startMedia(MediaTarget(bot.getLong("id"), draft.scope, message.getLong("id"), media))
    }

    private fun startMedia(target: MediaTarget) {
        val bot = currentBot ?: return
        if (target.scope != draft.scope || target.botId != bot.optLong("id") || isFinishing || isDestroyed) return
        closeMedia()
        val session = MediaSession(target)
        mediaSession = session
        observeMedia(session)
        session.start(app, bot)
    }

    private fun observeMedia(session: MediaSession) {
        session.changed = { if (mediaSession === session && !isFinishing && !isDestroyed) showMedia(session) }
        session.changed?.invoke()
    }

    private fun showMedia(session: MediaSession) {
        val target = session.target
        if (draft.scope != target.scope || currentBot?.optLong("id") != target.botId) return closeMedia()
        val image = session.bitmap
        val file = session.document
        val error = session.failure
        fun cancel() { if (mediaSession === session) closeMedia() }
        if (image == null && file == null && error == null) {
            val status = downloadStatus ?: tv("", 16f, INK).apply {
                setPaddingRelative(dp(24), dp(8), dp(24), dp(12))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                downloadStatus = this
                val title = menuTitle(if (target.photo) "הורדת תמונה" else "הורדת מסמך")
                title.leading(R.drawable.tg_msg_download)
                mediaDialog = AlertDialog.Builder(this@MainActivity).setCustomTitle(title).setView(this)
                    .setNegativeButton("ביטול ההורדה") { _, _ -> cancel() }
                    .setOnCancelListener { cancel() }.create().present(sheet = true)
            }
            fun number(n: Long) = String.format(Locale.US, "%,d", n)
            status.text = when {
                session.received == 0L -> "ממתין לנתוני הקובץ…"
                session.expected > 0 -> "התקבלו ${number(session.received)} מתוך ${number(session.expected)} בתים"
                else -> "התקבלו ${number(session.received)} בתים"
            }
            return
        }
        if (!target.available(store)) {
            closeMedia()
            toast("הקובץ כבר אינו זמין בהיסטוריה המקומית")
            return
        }
        if (downloadStatus == null && mediaDialog?.isShowing == true) return
        mediaDialog?.dismiss()
        downloadStatus = null
        if (image != null) {
            showPhoto(session, image)
            return
        }
        if (file != null && file.exists()) {
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.incoming", file)
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, target.media.getString("mime"))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(intent, "פתיחת מסמך"))
                session.handedToViewer()
                closeMedia()
            } catch (_: Exception) {
                closeMedia()
                toast("לא נמצא יישום מתאים לפתיחת המסמך")
            }
            return
        }
        val explanation = (error ?: "פג תוקף הקובץ הזמני") +
            if (target.photo) "" else "\nניסיון נוסף יאפשר פתיחה ביישום חיצוני שיקבל גישה לקובץ."
        mediaDialog = AlertDialog.Builder(this).setCustomTitle(menuTitle("לא ניתן לפתוח את הקובץ"))
            .setMessage(explanation).setNegativeButton("סגירה") { _, _ -> cancel() }
            .setPositiveButton(if (target.photo) "ניסיון חוזר" else "הורדה ופתיחה") { _, _ ->
                if (session === mediaSession) startMedia(target)
            }.setOnCancelListener { cancel() }.create().present()
    }

    private fun showPhoto(session: MediaSession, bitmap: Bitmap) {
        val viewer = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        viewer.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val percent = tv("", 16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        lateinit var photo: ZoomPhoto
        fun zoomButton(symbol: String, step: Float) = btn(symbol, false) {
            photo.zoomTo(session.zoom.scale + step)
        }.apply {
            // Fixed 48dp controls need room for the glyph even at 200% font scale.
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            isSingleLine = true
            includeFontPadding = false
        }
        val smaller = zoomButton("−", -0.5f)
        val larger = zoomButton("+", 0.5f)
        smaller.contentDescription = "הקטנת התמונה"
        larger.contentDescription = "הגדלת התמונה"
        fun update(scale: Float) {
            val value = Math.round(scale * 100)
            percent.text = "$value%"
            percent.contentDescription = "גודל התמונה $value אחוזים"
            smaller.isEnabled = scale > 1f
            larger.isEnabled = scale < 3f
            smaller.alpha = if (smaller.isEnabled) 1f else .5f
            larger.alpha = if (larger.isEnabled) 1f else .5f
        }
        photo = ZoomPhoto(this, bitmap, session.zoom, ::update) { viewer.cancel() }
        update(session.zoom.scale)
        viewer.setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.BLACK)
            addView(LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(iconButton("close", "סגירת התמונה", Color.WHITE) { viewer.cancel() })
                addView(percent, LinearLayout.LayoutParams(0, -2, 1f))
                addView(smaller, LinearLayout.LayoutParams(dp(48), dp(48)))
                addView(larger, LinearLayout.LayoutParams(dp(48), dp(48)))
            })
            // Clip the translated photo below the fixed, accessible controls.
            addView(FrameLayout(this@MainActivity).apply { addView(photo, FrameLayout.LayoutParams(-1, -1)) },
                LinearLayout.LayoutParams(-1, 0, 1f))
        })
        viewer.setOnCancelListener { if (mediaSession === session) closeMedia() }
        mediaDialog = viewer
        viewer.show()
    }

    private fun chooseTopic(bot: JSONObject, chat: JSONObject, includeSchedules: Boolean = false,
                            select: (Long, String) -> Unit) {
        val botId = bot.getLong("id")
        val chatId = chat.getLong("id")
        val owner = draft
        fun show(scheduled: Set<Long>) {
            val labels = topicLabels(store.messages(botId, chatId)).toMutableMap()
            for (id in scheduled) labels.putIfAbsent(id, "נושא ‎#$id · תזמון במכשיר")
            val title = if (scheduled.isEmpty()) "נושאים מהודעות שנשמרו במכשיר" else "נושאים מהודעות ומתזמונים במכשיר"
            menu(title, labels.map { (id, label) -> label to {
                if (owner === draft && store.isCurrent(bot)) select(id, label)
            } })
        }
        // Forward/copy targets must still come only from local messages.
        if (!includeSchedules || !ScheduleQueue.exists(app)) return show(emptySet())
        bgTask {
            val topics = try {
                app.schedules.forumTopics(botId, owner.revision, chatId)
            } catch (_: Exception) {
                toast("לא ניתן לטעון נושאים מהתזמונים. מוצגים נושאים מההיסטוריה בלבד")
                emptySet()
            }
            post {
                if (currentBot === bot && currentChat === chat && owner === draft &&
                    chatSearch == null && store.isCurrent(bot)) show(topics)
            }
            null
        }
    }

    private fun showChat(bot: JSONObject, chat: JSONObject, keepScroll: Boolean = false,
                         threadId: Long = 0, fromSearch: LocalSearchView? = null,
                         resumeAt: ReadingPosition? = null) {
        val sameChat = currentBot?.optLong("id") == bot.optLong("id") && currentChat?.optLong("id") == chat.optLong("id")
        if (keepScroll && sameChat) { root?.let { renderMessages(bot, chat, it, false) }; return }
        if (sameChat) rememberInput()
        if (!sameChat) {
            captureList()
            draft = Composer(bot.getString("credential_revision"), chat.getLong("id"),
                if (chat.isForum()) threadId else 0)
            localSearchView = null
        }
        if (fromSearch != null) {
            localSearchView = fromSearch
            accessByChat.remove(accessKey(bot, chat))
        }
        currentBot = bot; currentChat = chat
        val content = screen(chatTitle(chat), back = { backFromChat(bot) },
            actions = listOf("חיפוש בשיחה" to {
                if (currentBot === bot && currentChat === chat && chatSearch == null) {
                    root?.let { enterChatSearch(bot, chat, it) }
                }
            }, "רקע הצ'אט" to { if (!savingWallpaper) showWallpaperPicker(wallpaperChat(bot, chat)) },
                "פעולות צ'אט" to { chatActions(bot, chat) }), isChat = true,
            subtitle = chatKindLabel(chat), avatarId = chat.optLong("id"), onIdentity = { chatInfo(bot, chat) })
        refreshChatWallpaper(wallpaperChat(bot, chat))
        renderMessages(bot, chat, content, true, resumeAt)
        // compose bar appended to outer layout
        val outer = content.parent.parent.parent as LinearLayout
        if (chat.isForum()) {
            val labels = topicLabels(store.messages(bot.getLong("id"), chat.getLong("id")))
            val label = labels[draft.threadId] ?: "נושא ‎#${draft.threadId}"
            val topics = btn("בחירת נושא · $label", false) {
                chooseTopic(bot, chat, includeSchedules = true) { id, _ ->
                    if (id != draft.threadId) {
                        fun switch() {
                            draft = Composer(bot.getString("credential_revision"), chat.getLong("id"), id)
                            localSearchView = localSearchView?.copy(messageId = null)
                            showChat(bot, chat)
                        }
                        if (draft.text.isNotEmpty() || draft.edit != null || draft.reply != null)
                            menu("לעבור נושא ולוותר על הטיוטה הנוכחית?", listOf("מעבר נושא" to { switch() }))
                        else switch()
                    }
                }
            }
            topics.leading(R.drawable.tg_menu_topic_add)
            topics.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            topics.layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT
            outer.addView(topics, 1)
        }
        showingContext = draft.reply != null || draft.edit != null
        if (showingContext) outer.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(SURFACE)
            setPaddingRelative(dp(14), 0, dp(4), 0)
            val reply = draft.reply.takeIf { draft.edit == null }
            val snippet = reply?.optJSONObject("selection")?.optString("quote") ?: reply?.optString("text")
            addView(tv(if (draft.edit != null) "עריכת הודעה" else "תגובה: ${snippet?.take(100)}", 14f, TEAL, true).apply {
                minimumHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                if (reply != null) setOnClickListener { revealMessage(content, reply.optLong("id")) }
                leading(if (draft.edit == null) R.drawable.tg_menu_reply else R.drawable.tg_msg_edit)
                setPaddingRelative(0, dp(6), dp(6), dp(6)); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(iconButton("close", "בטל תשובה או עריכה", MUTED) {
                if (draft.edit != null) draft.edit = null else draft.reply = null
                restoreChatPosition(bot, chat)
            })
        })
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(color("#F1F3F5", "#151E27"))
            setPadding(dp(6), dp(5), dp(6), dp(6))
            gravity = Gravity.BOTTOM
        }
        val field = ComposerField(this, draft)
        val textIn = input("כתוב הודעה…", multi = true, field = field).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            minLines = 1; maxLines = 5; minimumHeight = dp(48)
            background = bg(color("#FFFFFF", "#212D3B"), 24)
            setPaddingRelative(dp(16), dp(9), dp(16), dp(10))
            (layoutParams as LinearLayout.LayoutParams).apply { marginStart = dp(5); marginEnd = dp(5) }
            val owner = draft
            val edit = owner.edit
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setText(if (edit == null) owner.text else owner.editText)
        }
        activeInput = textIn
        val mentions = mentionPanel(bot, chat, field, outer)
        val attach = iconButton("attach", "צרף או בחר אפשרות שליחה", INK, SURFACE) {
            if (field === activeInput && app.pendingSend(field.owner) == null && pendingUpload == null) {
                withAccess(bot, chat) {
                    if (field === activeInput && app.pendingSend(field.owner) == null) attachMenu(bot, chat, field, it)
                }
            }
        }
        val send = iconButton(if (draft.edit == null) "send" else "save",
            if (draft.edit == null) "שלח" else "שמור עריכה", Color.WHITE, BLUE) { sendText(bot, chat, textIn) }
        if (draft.edit == null) send.setOnLongClickListener {
            if (field === activeInput) scheduledMessage(bot, chat)
            true
        }
        val notice = tv("", 14f, MUTED).apply { setPaddingRelative(dp(12), dp(12), dp(8), dp(12)) }
        val retry = btn("רענן", false) { loadComposerAccess(bot, chat, manual = true) }
        bar.addView(attach); bar.addView(textIn); bar.addView(send)
        bar.addView(notice, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(retry)
        val status = tv("", 14f, INK, true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPaddingRelative(dp(16), dp(7), dp(16), dp(7))
        }
        val dismiss = iconButton("close", "הסתרת מצב השליחה", MUTED) {
            field.owner.deliveryNotice = null
            field.renderDelivery?.invoke()
        }
        val cancelUpload = iconButton("close", "ביטול שליחת הקובץ", MUTED) {
            val attempt = app.pendingSend(field.owner) as? UploadAttempt
            if (field === activeInput && attempt != null && attempt.cancel()) {
                app.finishUpload(attempt, UploadResult("שליחת הקובץ בוטלה"))
            }
        }
        val bytes = tv("", 13f, MUTED).apply { setPaddingRelative(dp(16), 0, dp(16), dp(6)) }
        val banner = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(status)
                addView(bytes)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(dismiss)
            addView(cancelUpload)
        }
        outer.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(banner)
            addView(bar)
        })
        app.takeExtraNotice(draft)?.let { draft.deliveryNotice = it }
        app.takeUploadResult(draft)?.let(draft::recordUpload)
        field.renderDelivery = {
            val pending = app.pendingSend(field.owner)
            val upload = pending as? UploadAttempt
            val message = pending?.pending ?: field.owner.deliveryNotice
            val count = upload?.bytesRead ?: 0
            bytes.visibility = if (count > 0) View.VISIBLE else View.GONE
            if (count > 0) bytes.text = "נקראו מהקובץ ${String.format(Locale.US, "%,d", count)} בתים"
            cancelUpload.visibility = if (upload?.canCancel == true) View.VISIBLE else View.GONE
            send.isEnabled = pending == null
            attach.isEnabled = pending == null
            send.alpha = if (pending == null) 1f else 0.45f
            attach.alpha = send.alpha
            dismiss.visibility = if (pending == null) View.VISIBLE else View.GONE
            banner.visibility = if (message == null) View.GONE else View.VISIBLE
            if (status.text.toString() != message.orEmpty()) status.text = message.orEmpty()
        }
        field.renderDelivery?.invoke()
        var restored = false
        activeComposer = { access ->
            val canText = access.canSend(SendKind.TEXT)
            val anySend = SendKind.entries.any { it !in setOf(SendKind.REACTION, SendKind.VIDEO_NOTE) && access.canSend(it) }
            textIn.isEnabled = canText
            mentions(access.supportsMentions())
            textIn.visibility = if (canText) View.VISIBLE else View.GONE
            if (canText && !restored && draft.inChatSearch == null) {
                restored = true
                field.restorePosition()
            }
            send.visibility = if (canText) View.VISIBLE else View.GONE
            attach.visibility = if (anySend && draft.edit == null) View.VISIBLE else View.GONE
            notice.text = when {
                access.directMessages -> "הודעות ישירות לערוצים אינן נתמכות"
                access.kind == ChatKind.UNKNOWN && localSearchView != null -> "תצוגה מקומית · רענון לבדיקת הרשאות"
                access.kind == ChatKind.UNKNOWN -> "טרם אומתו הרשאות השליחה"
                anySend -> "שליחת טקסט אינה זמינה"
                else -> "לבוט אין הרשאת שליחה"
            }
            notice.visibility = if (canText) View.GONE else View.VISIBLE
            retry.visibility = if (access.kind == ChatKind.UNKNOWN) View.VISIBLE else View.GONE
        }
        val key = accessKey(bot, chat)
        activeComposer?.invoke(accessByChat[key] ?: ChatAccess(ChatKind.UNKNOWN))
        if (draft.inChatSearch != null) enterChatSearch(bot, chat, content, restoring = true)
        else loadComposerAccess(bot, chat)
        draft.chosenFile?.let { confirmFile(bot, chat, draft, it) }
    }

    private fun enterChatSearch(bot: JSONObject, chat: JSONObject, content: LinearLayout, restoring: Boolean = false) {
        val owner = draft
        if (!restoring) rememberInput()
        val state = owner.inChatSearch ?: ChatSearchState(readingPosition(content)).also { owner.inChatSearch = it }
        val scroll = content.parent as ScrollView
        val frame = scroll.parent as FrameLayout
        val outer = frame.parent as LinearLayout
        val header = outer.getChildAt(0)
        val floating = frame.findViewWithTag<View>("chat_side_controls")
        val hidden = ((0 until outer.childCount).map { outer.getChildAt(it) } + floating)
            .filter { it !== frame && it.visibility == View.VISIBLE }
        hidden.forEach { it.visibility = View.GONE }
        val title = if (chat.isForum()) "חיפוש בנושא הנוכחי" else "חיפוש בשיחה"
        val query = input(title).apply {
            setSingleLine(true)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            contentDescription = title
            background = bg(BG, 24)
            setPaddingRelative(dp(14), dp(8), dp(14), dp(8))
        }
        val clear = iconButton("close", "ניקוי החיפוש", MUTED) {}
        val bar = LinearLayout(this).apply {
            setBackgroundColor(BAR)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = header.minimumHeight
            addView(iconButton("back", "סגירת החיפוש", INK) { chatSearch?.close() })
            addView(query, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clear)
        }
        val count = tv("", 15f, INK, true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPaddingRelative(dp(14), dp(4), dp(6), dp(4))
        }
        val older = iconButton("back", "התאמה ישנה יותר", TEAL) {}.apply { rotation = -90f }
        val newer = iconButton("back", "התאמה חדשה יותר", TEAL) {}.apply { rotation = 90f }
        val controls = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE)
            minimumHeight = dp(48)
            addView(count, LinearLayout.LayoutParams(0, -2, 1f))
            addView(older)
            addView(newer)
        }
        outer.addView(bar, 0)
        outer.addView(controls)
        val keyboard = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        val panel = ChatSearchPanel(store, bot.getLong("id"), owner, state, content, query, count, older, newer,
            clear, { id -> messageView(content, id) }, { restoreWindow(content, it) }) {
            chatSearch = null
            if (!owner.position.focus) keyboard?.hideSoftInputFromWindow(query.windowToken, 0)
            outer.removeView(controls)
            outer.removeView(bar)
            hidden.forEach { it.visibility = View.VISIBLE }
            val field = activeInput as? ComposerField
            if (field?.owner === owner && field.isEnabled) {
                field.restorePosition()
                field.cursorChanged?.invoke()
            }
            if (restoring && root === content) loadComposerAccess(bot, chat)
        }
        chatSearch = panel
        panel.open()
        query.requestFocus()
        if (!restoring) query.post {
            if (chatSearch === panel) keyboard?.showSoftInput(query, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private class MentionColor(color: Int) : android.text.style.ForegroundColorSpan(color), android.text.NoCopySpan

    // Telegram Android's MentionsContainerView pattern: suggestions follow the cursor above the input.
    private fun mentionPanel(bot: JSONObject, chat: JSONObject, field: ComposerField,
                             outer: LinearLayout): (Boolean) -> Unit {
        val owner = draft
        val editing = owner.edit != null
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SURFACE)
            visibility = View.GONE
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val note = tv("רשימה חלקית", 13f, MUTED)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val list = ScrollView(this).apply { addView(rows) }
        section.addView(header)
        outer.addView(section)
        var enabled = false
        var generation = 0
        var local: List<MentionTarget>? = null
        var admins: List<MentionTarget>? = null
        var loading = false
        var loadingAdmins = false
        var dismissed: MentionQuery? = null
        fun active() = enabled && chatSearch == null && activeInput === field && owner === draft && !isDestroyed && !isFinishing
        fun query() = if (active() && field.selectionStart == field.selectionEnd)
            mentionQuery(field.text, field.selectionStart) else null
        fun links() = if (editing) owner.editMentions else owner.mentions
        fun saveLinks(values: List<MentionLink>) {
            if (editing) owner.editMentions = values else owner.mentions = values
        }
        fun paintLinks() {
            val text = field.text
            text.getSpans(0, text.length, MentionColor::class.java).forEach { text.removeSpan(it) }
            for (link in links()) if (link.end <= text.length) {
                text.setSpan(MentionColor(TEAL), link.start, link.end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        fun reset() {
            generation++
            local = null
            admins = null
            loading = false
            loadingAdmins = false
            rows.removeAllViews()
            section.removeView(list)
            section.visibility = View.GONE
        }
        fun choose(target: MentionTarget, expected: MentionQuery) {
            if (query() != expected || !store.isCurrent(bot)) return
            val value = target.insertion
            val text = field.text
            val space = if (expected.end == text.length || !text[expected.end].isWhitespace()) " " else ""
            text.replace(expected.start, expected.end, value + space)
            if (target.username == null && text.toString().startsWith(value, expected.start)) {
                saveLinks(links() + MentionLink(target.id, expected.start, value))
                paintLinks()
            }
            field.setSelection((expected.start + value.length + 1).coerceAtMost(text.length))
            field.requestFocus()
            reset()
        }
        lateinit var refresh: Runnable
        val adminButton = btn("מנהלים", false) {
            if (!active() || loadingAdmins || admins != null || query() == null) return@btn
            val request = generation
            loadingAdmins = true
            field.post(refresh)
            thread {
                val result = try {
                    if (!store.isCurrent(bot) || !accessNow(bot, chat).supportsMentions()) null
                    else administratorMentions(api(bot).callArr("getChatAdministrators",
                        JSONObject().put("chat_id", owner.chatId)))
                } catch (_: Exception) { null }
                post {
                    if (!active() || request != generation || !store.isCurrent(bot)) return@post
                    loadingAdmins = false
                    admins = result
                    if (result == null) toast("לא ניתן לטעון את מנהלי הקבוצה")
                    refresh.run()
                }
            }
        }.apply { contentDescription = "טעינת מנהלי הקבוצה מטלגרם" }
        header.addView(note, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(adminButton)
        header.addView(iconButton("close", "סגירת הצעות לתיוג", MUTED) {
            dismissed = query()
            reset()
        })
        refresh = Runnable {
            val token = query()
            if (token == null || token == dismissed) {
                if (section.visibility == View.VISIBLE) reset()
                return@Runnable
            }
            dismissed = null
            if (list.parent == null) section.addView(list, LinearLayout.LayoutParams(-1, dp(96)))
            section.visibility = View.VISIBLE
            if (local == null && !loading) {
                val request = generation
                loading = true
                thread {
                    val data = try {
                        val id = bot.getLong("id")
                        localMentions(store.messages(id, owner.chatId), id, owner.threadId)
                    } catch (_: Exception) { emptyList() }
                    post {
                        if (!active() || request != generation || !store.isCurrent(bot)) return@post
                        loading = false
                        local = data
                        refresh.run()
                    }
                }
            }
            adminButton.isEnabled = !loadingAdmins && admins == null
            adminButton.text = when {
                loadingAdmins -> "בטעינה…"
                admins != null -> "מנהלים נטענו"
                else -> "מנהלים"
            }
            val matches = (admins.orEmpty() + local.orEmpty()).asSequence().distinctBy { it.id }
                .filter { it.matches(token.key) }.take(20).toList()
            note.text = if (loading) "חיפוש מקומי…" else "רשימה חלקית"
            rows.removeAllViews()
            for (target in matches) {
                val identity = target.username?.let { "@$it" } ?: "מזהה ‎${target.id}"
                rows.addView(tv("${target.name}  ·  $identity", 16f).apply {
                    minimumHeight = dp(48)
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    background = touch(SURFACE, 0)
                    setPaddingRelative(dp(14), dp(4), dp(14), dp(4))
                    contentDescription = "תיוג ${target.name} · $identity"
                    setOnClickListener { choose(target, token) }
                })
            }
            if (matches.isEmpty() && !loading) rows.addView(tv("אין התאמות ברשימה החלקית", 14f, MUTED))
            list.scrollTo(0, 0)
        }
        field.cursorChanged = {
            field.removeCallbacks(refresh)
            if (enabled) field.post(refresh)
        }
        paintLinks()
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (activeInput !== field || owner !== draft) return
                saveLinks(links().mapNotNull { it.changed(start, before, count) })
            }
            override fun afterTextChanged(value: android.text.Editable?) {
                if (activeInput !== field || owner !== draft) return
                field.position.version++
                if (editing) owner.editText = value.toString() else owner.text = value.toString()
                paintLinks()
                dismissed = null
                field.cursorChanged?.invoke()
            }
        })
        return { allowed ->
            enabled = allowed
            if (allowed) field.cursorChanged?.invoke() else reset()
        }
    }

    private fun scheduledMessage(bot: JSONObject, chat: JSONObject) {
        val owner = draft
        val botId = bot.getLong("id")
        val scope = owner.scope
        fun current() = currentBot === bot && currentChat === chat && owner === draft && chatSearch == null &&
            scope.chat == chat.getLong("id") && scope.credential == bot.getString("credential_revision") &&
            store.isCurrent(bot) && !isDestroyed && !isFinishing
        if (!current()) return
        val clock = ScheduleTime()
        val target = buildString {
            appendLine(managementIdentity("בוט", bot.optString("name"), botId))
            append(managementIdentity("צ׳אט", chatTitle(chat), scope.chat))
            if (chat.isForum()) {
                val name = topicLabels(store.messages(botId, scope.chat))[scope.topic] ?: "ללא שם בהיסטוריה המקומית"
                append("\n" + managementIdentity("נושא", name, scope.topic))
            }
        }
        val note = "תזמון מקומי חד־פעמי. המכשיר צריך להיות דולק ומחובר לרשת. השעה אינה מובטחת. באיחור של יותר מחמש דקות ההודעה לא תישלח."
        fun edit(old: ScheduledText?, warnings: MessageRetries?) {
            if (!current()) return
            val field = activeInput
            val original = field?.text?.toString().orEmpty()
            fun ready() = current() && (old != null || (field === activeInput && field?.isEnabled == true &&
                field.text.toString() == original && owner.edit == null && owner.reply == null &&
                owner.mentions.isEmpty() && owner.parseMode == null && !owner.silent &&
                owner.chosenFile == null && app.pendingSend(owner) == null))
            if (!ready()) {
                toast("לתזמון חדש נדרשת אפשרות לשלוח טקסט רגיל, ללא תגובה, קובץ, תיוג לפי שם או שליחה שקטה")
                return
            }
            fun privateField(label: String, value: String, numeric: Boolean) =
                input(label, multi = !numeric, type = if (numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT).apply {
                    isSaveEnabled = false
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                    imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    setText(value)
                }
            val body = privateField("תוכן ההודעה", old?.text ?: original, false)
            val parts = clock.display(old?.due ?: System.currentTimeMillis()).split(" ")
            val day = privateField("תאריך", parts[0].replace("/", ""), true)
            val hour = privateField("שעה", if (old == null) "" else parts[1].replace(":", ""), true)
            val form = form(tv(target), body, tv("תאריך במכשיר · יום, חודש ושנה, למשל 31012030"), day,
                tv("שעה ודקות · למשל 0930"), hour, tv(note, 14f, MUTED))
            dialog(if (old == null) "תזמון הודעה" else "עריכת תזמון", form, "המשך לאישור", true) {
                val text = body.text.toString()
                if (text.isBlank() || text.length > 4096) throw ApiException("יש להזין טקסט באורך של עד 4,096 תווים")
                val due = clock.parse(day.text.toString(), hour.text.toString())
                    ?: throw ApiException("יש לבחור תאריך ושעה תקינים וחד־משמעיים")
                if (due <= System.currentTimeMillis()) throw ApiException("יש לבחור שעה בעתיד")
                if (!ready()) throw ApiException("השיחה או הטיוטה השתנו")
                val retry = warnings?.needsConfirmation(scope, SubmittedMessage(text, null, JSONObject())) != false
                val warning = if (retry) "ייתכן שההודעה כבר נשלחה. תזמון נוסף עלול ליצור כפילות.\n" else ""
                val summary = form(tv(target), tv("מועד השליחה במכשיר · ‎${clock.display(due)}", 16f, INK, true),
                    tv(text), tv(warning + note, 14f, INK))
                var confirmed = false
                dialog("אישור תזמון", summary, if (retry) "תזמון למרות הסיכון לכפילות" else "אישור תזמון", true) confirm@{
                    if (confirmed) return@confirm
                    if (!ready()) throw ApiException("השיחה או הטיוטה השתנו")
                    confirmed = true
                    bgTask {
                        try { app.schedules.schedule(botId, scope, text, due, old?.id) }
                        catch (_: Exception) { throw ApiException("לא ניתן לשמור את התזמון. יש לבדוק את מצב ההודעה המתוזמנת") }
                        post {
                            if (ready() && old == null && original == text) field?.setText("")
                            if (current()) toast("התזמון נשמר במכשיר. לניהול יש לפתוח את פעולות הצ׳אט")
                        }
                        null
                    }
                }
            }
        }
        bgTask {
            val item = app.schedules.lookup(botId, scope)
            val warnings = runCatching { store.retryLedger.snapshot(scope.credential) }.getOrNull()
            post {
                if (!current()) return@post
                if (item == null) { edit(null, warnings); return@post }
                val title = when (item.state) {
                    ScheduleState.WAITING -> "ממתינה לשליחה"
                    ScheduleState.BLOCKED -> "לא נשלחה · לא ניתן לאמת את המועד, החיבור או ההרשאות"
                    ScheduleState.MISSED -> "המועד עבר · לא נשלחה"
                    ScheduleState.INTERRUPTED -> "התזמון אינו פעיל במערכת · לא נשלחה"
                    ScheduleState.REJECTED -> "טלגרם דחתה את השליחה"
                    ScheduleState.SENT -> "טלגרם אישרה את השליחה"
                    ScheduleState.CANCELLED -> "התזמון בוטל"
                    ScheduleState.UNCERTAIN -> "אין עדיין אישור · ייתכן שנשלחה. אין ניסיון חוזר אוטומטי"
                }
                val waiting = item.state == ScheduleState.WAITING
                val info = form(tv(target), tv("‎${clock.display(item.due)} · $title", 16f, INK, true))
                if (item.text.isNotBlank()) info.addView(tv(item.text))
                if (waiting) info.addView(tv(note, 14f, MUTED))
                val recoverable = item.state in setOf(ScheduleState.MISSED, ScheduleState.BLOCKED, ScheduleState.INTERRUPTED, ScheduleState.REJECTED)
                    && item.text.isNotBlank()
                if (item.state == ScheduleState.UNCERTAIN && item.text.isNotBlank())
                    info.addView(tv("הטקסט נשמר לעיון. לפני שליחה נוספת יש לוודא שההודעה לא הגיעה.", 14f, MUTED))
                val panel = AlertDialog.Builder(this).setCustomTitle(menuTitle("הודעה מתוזמנת"))
                    .setView(ScrollView(this).apply { addView(info) }).setNegativeButton("סגור", null).create()
                panel.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                if (waiting) info.addView(btn("עריכת תזמון", false) { panel.dismiss(); edit(item, warnings) })
                if (recoverable) info.addView(btn("שחזר טקסט לטיוטה", false) {
                    val field = activeInput
                    fun canRestore() = current() && field != null && field === activeInput &&
                        field.isEnabled && field.isShown && field.text.isEmpty() && owner.edit == null && owner.reply == null &&
                        owner.mentions.isEmpty() && owner.parseMode == null && !owner.silent &&
                        owner.chosenFile == null && app.pendingSend(owner) == null
                    if (field?.isEnabled != true || !field.isShown) {
                        toast("הכתיבה אינה זמינה כרגע. הטקסט נשמר בתוצאה במכשיר")
                    } else if (!canRestore()) {
                        toast("יש לפתוח טיוטה ריקה באותה שיחה כדי לשחזר את הטקסט")
                    } else bgTask {
                        val fresh = app.schedules.lookup(botId, scope)
                        post {
                            if (canRestore() && fresh != null && fresh.id == item.id && fresh.state == item.state &&
                                fresh.text == item.text) {
                                field?.setText(fresh.text)
                                panel.dismiss()
                                toast("הטקסט שוחזר לטיוטה. לא נשלחה הודעה.")
                            } else if (current()) toast("הטיוטה או התזמון השתנו. יש לפתוח שוב את התוצאה.")
                        }
                        null
                    }
                })
                info.addView(btn(if (waiting) "ביטול תזמון" else "הסרת התוצאה מהרשימה", false) {
                    panel.dismiss()
                    if (current()) bgTask {
                        val done = if (waiting) app.schedules.cancel(botId, scope, item.id)
                            else app.schedules.dismiss(botId, scope, item.id)
                        when {
                            !done -> "המצב השתנה. יש לפתוח שוב את ההודעה המתוזמנת"
                            waiting -> "התזמון בוטל"
                            else -> "התוצאה הוסרה מהמכשיר"
                        }
                    }
                })
                panel.present()
            }
            null
        }
    }

    private fun reviewWarning(bot: JSONObject, chat: JSONObject, owner: Composer, message: SubmittedMessage,
                              action: String, generation: Long) {
        fun current() = !isFinishing && !isDestroyed && owner === draft && currentBot === bot &&
            currentChat === chat && owner.chatId == chat.optLong("id") &&
            owner.revision == bot.optString("credential_revision") && store.isCurrent(bot)
        if (!current()) return
        val target = buildString {
            appendLine(managementIdentity("בוט", bot.optString("name"), bot.getLong("id")))
            appendLine(managementIdentity("שיחה", chatTitle(chat), owner.chatId))
            if (chat.isForum()) appendLine(if (owner.threadId == 0L) "נושא כללי" else "נושא ‎#${owner.threadId}")
            append(action)
        }
        val effect = if (message.isUpload) "האזהרה משותפת לכל ההעלאות מסוג זה ביעד הזה."
            else "תוסר רק האזהרה של הבקשה המדויקת הזאת."
        var used = false
        dialog("הסרת אזהרה מקומית", form(tv(target), tv("$effect לא תישלח הודעה. " +
            "בפעם הבאה ייתכן שלא תופיע אזהרת כפילות. יש להסיר רק לאחר בדיקת התוצאה בטלגרם.")),
            "בדקתי, הסר אזהרה", true) {
            if (used || !current()) return@dialog
            used = true
            app.dismissWarning(bot.getLong("id"), owner.scope, message, generation) { removed ->
                if (current()) toast(if (removed) "האזהרה הוסרה במכשיר. לא נשלחה הודעה."
                    else "האזהרה לא הוסרה. יש לבדוק שוב לאחר סיום פעולות פעילות.")
            }
        }
    }

    private fun sendText(bot: JSONObject, chat: JSONObject, textIn: EditText, extra: JSONObject? = null,
                         confirmed: SubmittedMessage? = null, reviewOnly: Boolean = false) {
        val text = textIn.text.toString()
        if (text.isBlank() && extra == null) return
        val owner = draft
        if (isFinishing || isDestroyed || textIn !== activeInput || textIn !is ComposerField || !textIn.isEnabled || chatSearch != null ||
            owner !== textIn.owner || app.pendingSend(owner) != null) return
        val edit = owner.edit
        val params = if (edit == null) owner.parameters() else JSONObject()
            .put("chat_id", owner.chatId).put("message_id", edit.getLong("id"))
        params.put("text", text)
        val links = if (edit == null) owner.mentions else owner.editMentions
        if (links.isNotEmpty()) {
            if (owner.parseMode != null) {
                menu("תיוג לפי שם דורש עיצוב רגיל. לעבור לעיצוב רגיל לפני השליחה?",
                    listOf("מעבר לעיצוב רגיל" to { owner.parseMode = null }))
                return
            }
            if (links.any { !text.startsWith(it.label, it.start) }) {
                toast("הטקסט השתנה. יש לבחור שוב את התיוג")
                return
            }
            params.put("entities", JSONArray(links.sortedBy { it.start }.map { it.entity() }))
        } else owner.parseMode?.let { params.put("parse_mode", it) }
        extra?.keys()?.forEach { params.put(it, extra.opt(it)) }
        val submitted = SubmittedMessage(text, edit?.optLong("id"), params)
        val action = if (edit == null) "הודעת הטקסט שבטיוטה" else "עריכת הודעה ‎#${edit.getLong("id")}"
        if (reviewOnly) {
            val generation = app.warningGeneration
            val version = owner.position.version
            bgTask {
                val exact = store.retryLedger.snapshot(owner.revision).exact(owner.scope, submitted)
                post {
                    if (owner !== draft || edit !== owner.edit || version != owner.position.version) return@post
                    if (exact) reviewWarning(bot, chat, owner, submitted, action, generation)
                    else toast("לא נמצאה אזהרה שתואמת לטיוטה ולאפשרויות השליחה הנוכחיות")
                }
                null
            }
            return
        }
        if (confirmed != null) {
            if (confirmed.sameRequest(submitted)) deliverMessage(bot, chat, textIn, submitted, params, prompt = null)
            return
        }
        val version = owner.position.version
        deliverMessage(bot, chat, textIn, submitted, params) { exact ->
            if (owner !== draft || edit !== owner.edit || owner.position.version != version) return@deliverMessage
            val question = if (edit == null) "ייתכן שההודעה כבר נשלחה. לשלוח שוב?" else "ייתכן שהעריכה נשמרה. לנסות שוב?"
            var consumed = false
            val generation = app.warningGeneration
            val items = mutableListOf<Pair<String, () -> Unit>>("ניסיון חוזר" to {
                if (!consumed && owner === draft && edit === owner.edit && owner.position.version == version) {
                    consumed = true
                    sendText(bot, chat, textIn, extra, confirmed = submitted)
                }
            })
            if (exact) items.add("הסרת אזהרה ללא שליחה" to {
                if (owner.position.version == version && edit === owner.edit)
                    reviewWarning(bot, chat, owner, submitted, action, generation)
            })
            menu(question, items)
        }
    }

    // Only the explicit retry callbacks may omit the prompt.
    private fun deliverMessage(bot: JSONObject, chat: JSONObject, field: ComposerField,
                               submitted: SubmittedMessage, params: JSONObject, prompt: ((Boolean) -> Unit)?) {
        val owner = field.owner
        val extra = submitted.extra
        val edit = params.has("message_id")
        val method = extra?.method ?: if (edit) "editMessageText" else "sendMessage"
        val attempt = MessageAttempt(owner, submitted)
        if (!app.beginSend(attempt)) return
        field.renderDelivery?.invoke()
        thread {
            val scope = owner.scope
            val ledger = store.retryLedger
            val storageFailure = "לא ניתן לשמור את מצב השליחה במכשיר"
            if (prompt != null) {
                val snapshot = try {
                    ledger.snapshot(scope.credential)
                } catch (_: Exception) {
                    app.finishSend(attempt, MessageResult(false, "הבקשה לא נשלחה. $storageFailure"))
                    return@thread
                }
                if (snapshot.needsConfirmation(scope, submitted)) {
                    app.requestRetry(attempt) {
                        if (!isFinishing && !isDestroyed && field === activeInput && owner === draft &&
                            chatSearch == null && store.isCurrent(bot)) prompt(snapshot.exact(scope, submitted))
                    }
                    return@thread
                }
            }
            var created: Boolean? = null
            val result = messageResult(edit, checkAccess = {
                val access = if (extra == null) requireSend(bot, chat, SendKind.TEXT)
                    else extraAccess(bot, owner, extra, params)
                checkQuote(bot, owner, access, params)
                if (access.kind == ChatKind.CHANNEL && params.optJSONObject("reply_markup")?.has("keyboard") == true)
                    throw ApiException("ערוצים אינם תומכים במקלדת תשובה")
                val client = api(bot)
                // A form belongs to the field that opened it, even during slow permission checks.
                if (extra != null && field !== activeInput) throw ApiException("יעד השליחה השתנה")
                created = try {
                    store.claimSend(bot.getLong("id"), scope, submitted, confirmed = prompt == null)
                } catch (e: ApiException) {
                    throw e
                } catch (_: Exception) {
                    throw ApiException(storageFailure)
                }
                if (!store.isCurrent(bot) || (extra != null && field !== activeInput))
                    throw ApiException("יעד השליחה השתנה")
                client
            }, submit = { client ->
                val res = client.callObj(method, params)
                val messageId = res.optLong("message_id")
                val topic = forumThread(res)
                if (messageId <= 0 || res.optJSONObject("chat")?.optLong("id") != owner.chatId ||
                    (topic != 0L && topic != owner.threadId) || (edit && messageId != params.getLong("message_id")))
                    throw ApiException("תשובה לא תקינה מטלגרם")
                res
            }, save = { updates.saveMessage(bot, it, outgoing = true, sentThread = owner.threadId) })
            val finalResult = try {
                created?.let { ledger.finish(scope, submitted, it, result) }
                result
            } catch (_: Exception) {
                // Never convert a remote success into a failed send. The old fence is conservative.
                val notice = result.notice ?: "טלגרם אישרה את הפעולה."
                result.copy(notice = "$notice לא ניתן לעדכן את אזהרת הכפילות במכשיר.")
            }
            app.finishSend(attempt, finalResult)
        }
    }

    override fun onUploadProgress(scope: SendScope) {
        if (!isFinishing && !isDestroyed && draft.scope == scope) (activeInput as? ComposerField)?.renderDelivery?.invoke()
    }

    override fun onSent(owner: Composer) {
        if (draft.scope != owner.scope || isFinishing || isDestroyed) return
        val bot = currentBot ?: return
        val chat = currentChat ?: return
        val field = activeInput as? ComposerField ?: return
        app.takeExtraNotice(draft)?.let { draft.deliveryNotice = it }
        val upload = app.takeUploadResult(draft)
        if (upload != null) draft.recordUpload(upload)
        if (draft !== owner) {
            // Returning to the same topic while a write is in flight creates a fresh draft.
            if (upload == null) draft.deliveryNotice = owner.deliveryNotice
            field.renderDelivery?.invoke()
            return
        }
        field.renderDelivery?.invoke()
        if (field.position !== owner.position || showingContext != (owner.reply != null || owner.edit != null)) {
            showChat(bot, chat, resumeAt = root?.let(::readingPosition))
        } else if (owner.edit == null && owner.text.isEmpty() && field.length() > 0) {
            field.text.clear()
        }
    }

    private var showingContext = false

    private fun attachMenu(bot: JSONObject, chat: JSONObject, textIn: ComposerField, access: ChatAccess) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        fun add(kind: SendKind, label: String, run: () -> Unit) {
            if (access.canSend(kind)) items.add(label to run)
        }
        UploadType.entries.forEach { type ->
            add(type.kind, type.title) {
                if (textIn === activeInput) pickFile(type)
            }
        }
        val reply = textIn.owner.reply
        var opened = false
        fun extra(type: ExtraType, open: ((JSONObject) -> Unit) -> Unit) {
            add(type.kind, type.title) {
                if (!opened && textIn === activeInput && textIn.owner === draft && draft.reply === reply &&
                    draft.edit == null && app.pendingSend(draft) == null) {
                    opened = true
                    var submitted = false
                    open { fields ->
                        if (!submitted) {
                            submitted = true
                            sendExtra(bot, chat, textIn, reply, type, fields)
                        }
                    }
                }
            }
        }
        extra(ExtraType.STICKER, ::stickerDialog)
        extra(ExtraType.POLL, ::pollDialog)
        extra(ExtraType.DICE, ::diceMenu)
        extra(ExtraType.LOCATION, ::locationDialog)
        extra(ExtraType.CONTACT, ::contactDialog)
        add(SendKind.TEXT, "כפתורים צמודים להודעה") { inlineDialog(bot, chat, textIn) }
        if (access.kind != ChatKind.CHANNEL) add(SendKind.TEXT, "מקלדת תשובה") { replyKeyboardDialog(bot, chat, textIn) }
        add(SendKind.TEXT, "עיצוב טקסט: ${when (draft.parseMode) { "HTML" -> "תגיות"; "MarkdownV2" -> "סימנים"; else -> "רגיל" }}") {
            menu("עיצוב טקסט", listOf(
                "רגיל" to { draft.parseMode = null; toast("עיצוב רגיל") },
                "תגיות" to { draft.parseMode = "HTML"; toast("עיצוב בתגיות פעיל") },
                "סימנים" to { draft.parseMode = "MarkdownV2"; toast("עיצוב בסימנים פעיל") }))
        }
        add(SendKind.TEXT, "שליחה שקטה · ${if (draft.silent) "פעילה" else "כבויה"}") {
            draft.silent = !draft.silent; toast(if (draft.silent) "שליחה שקטה פעילה" else "שליחה שקטה כבויה")
        }
        if (access.kind != ChatKind.CHANNEL) add(SendKind.TEXT, "פעולת צ'אט (מקליד…)") {
            val threadId = draft.threadId
            menu("פעולה", listOf("מקליד…" to "typing", "מעלה תמונה…" to "upload_photo",
                "מעלה מסמך…" to "upload_document", "מקליט הודעה…" to "record_voice",
                "מחפש מיקום…" to "find_location").map { (label, action) ->
                label to { bgTask {
                    if (requireSend(bot, chat, SendKind.TEXT).kind == ChatKind.CHANNEL)
                        throw ApiException("פעולות הקלדה אינן זמינות בערוצים")
                    api(bot).callBool("sendChatAction", JSONObject().put("chat_id", chat.optLong("id")).withThread(threadId).put("action", action)); null
                } }
            })
        }
        if (items.isEmpty()) toast("אין פעולות שליחה זמינות") else menu("שליחה / אפשרויות", items)
    }

    // ---------- local chat wallpapers ----------
    private fun wallpaperDrawable(choice: WallpaperChoice, photo: Bitmap? = null): Drawable = when (choice) {
        WallpaperChoice.Original -> wallpaper()
        is WallpaperChoice.Preset -> paletteWallpaper(choice.index, dark)
        is WallpaperChoice.Photo -> photo?.let { WallpaperBitmapDrawable(it, crop = true) } ?: wallpaper()
    }

    private fun showWallpaperOn(view: View, choice: WallpaperChoice, pendingImage: Bitmap? = null) {
        view.tag = choice
        val cached = pendingImage ?: (choice as? WallpaperChoice.Photo)?.let(wallpapers::cachedPhoto)
        view.background = wallpaperDrawable(choice, cached)
        if (choice is WallpaperChoice.Photo && cached == null) thread {
            val bitmap = wallpapers.loadPhoto(choice)
            post {
                if (!isDestroyed && view.tag == choice && bitmap != null) {
                    view.background = wallpaperDrawable(choice, bitmap)
                }
            }
        }
    }

    private fun refreshChatWallpaper(target: WallpaperChat) {
        if (activeWallpaperChat() != target) return
        (root?.parent as? ScrollView)?.let { showWallpaperOn(it, wallpapers.choiceFor(target)) }
    }

    private fun applyWallpaper(target: WallpaperChat, choice: WallpaperChoice?, photo: Bitmap?, global: Boolean) {
        if (savingWallpaper) return
        savingWallpaper = true
        thread {
            val saved = try {
                if (global) wallpapers.setGlobal(requireNotNull(choice), photo)
                else wallpapers.setChat(target, choice, photo)
                true
            } catch (_: Exception) { false }
            post {
                savingWallpaper = false
                if (!isDestroyed && !isFinishing) {
                    // Update only the background, preserving scroll position and any message draft.
                    activeWallpaperChat()?.let(::refreshChatWallpaper)
                    toast(when {
                        !saved -> "לא ניתן לשמור את הרקע. אפשר לנסות שוב."
                        global && wallpapers.chatChoice(target) != null -> "ברירת המחדל נשמרה. הרקע האישי בצ'אט הזה לא השתנה."
                        else -> "הרקע נשמר"
                    })
                }
            }
        }
    }

    private fun showWallpaperPicker(target: WallpaperChat, chosenPhoto: Bitmap? = null) {
        if (target != activeWallpaperChat() || savingWallpaper) return
        val customPhoto = chosenPhoto?.let { WallpaperChoice.freshPhoto() }
        var selected = customPhoto ?: wallpapers.choiceFor(target)
        val layout = form().apply { setPaddingRelative(dp(16), dp(4), dp(16), dp(12)) }
        val scroll = ScrollView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(layout)
        }
        val preview = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPaddingRelative(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(8) }
            contentDescription = "תצוגה מקדימה של הרקע"
            for ((label, outgoing) in listOf("היי! איך נראה הרקע החדש?" to false, "נראה טוב!" to true)) {
                addView(tv(label, 14f).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    background = TelegramBubble(if (outgoing) OUT else IN, resources.displayMetrics.density, outgoing, false, false, null)
                    setPaddingRelative(dp(16), dp(7), dp(16), dp(7))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { gravity = if (outgoing) Gravity.START else Gravity.END; topMargin = dp(4) }
                })
            }
        }
        val dialog = AlertDialog.Builder(this).setCustomTitle(menuTitle("רקע הצ'אט")).setView(scroll)
            .setNegativeButton("ביטול", null)
            .setPositiveButton("החלת הרקע", null)
            .create()
        val tiles = mutableListOf<Pair<WallpaperChoice, View>>()
        val title = tv("", 13f, MUTED)
        fun label(choice: WallpaperChoice) = when (choice) {
            WallpaperChoice.Original -> "הרקע של BotDeck"
            is WallpaperChoice.Photo -> "תמונה מהגלריה"
            is WallpaperChoice.Preset -> if (BundledWallpaperPalettes.colors(choice.index, dark).size == 1)
                "צבע ${choice.index - GRADIENT_PRESETS + 1}" else "מעבר צבעים ${choice.index + 1}"
        }
        fun drawSelection() {
            title.text = label(selected)
            showWallpaperOn(preview, selected, chosenPhoto.takeIf { selected == customPhoto })
            tiles.forEach { (choice, tile) ->
                tile.isSelected = selected == choice
                tile.setBackgroundColor(if (tile.isSelected) TEAL else LINE)
            }
        }
        layout.addView(tv("הרקע יוצג רק ב־BotDeck במכשיר הזה.", 14f, MUTED))
        layout.addView(preview)
        layout.addView(title)
        layout.addView(btn("בחירת תמונה מהגלריה", filled = false) {
            pendingWallpaper = target
            try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "image/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }, wallpaperPickerRequest)
                dialog.dismiss()
            } catch (_: android.content.ActivityNotFoundException) {
                pendingWallpaper = null
                toast("לא נמצאה גלריה לבחירת תמונה")
            }
        })
        if (wallpapers.chatChoice(target) != null) layout.addView(btn("חזרה לרקע הכללי", filled = false) {
            dialog.dismiss()
            applyWallpaper(target, null, null, global = false)
        })
        fun tilesFor(choices: List<WallpaperChoice>) {
            for (chunk in choices.chunked(3)) layout.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                for (choice in chunk) addView(FrameLayout(this@MainActivity).apply {
                    contentDescription = label(choice)
                    isFocusable = true
                    setPadding(dp(3), dp(3), dp(3), dp(3))
                    minimumHeight = dp(56)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
                    addView(View(this@MainActivity).apply {
                        background = wallpaperDrawable(choice)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    setOnClickListener { selected = choice; drawSelection(); scroll.smoothScrollTo(0, 0) }
                    tiles.add(choice to this)
                })
                repeat(3 - chunk.size) { addView(View(this@MainActivity), LinearLayout.LayoutParams(0, dp(56), 1f)) }
            })
        }
        val presets = (0 until BundledWallpaperPalettes.count).map { WallpaperChoice.Preset(it) }
        layout.addView(menuTitle("רקעים ומעברי צבעים"))
        tilesFor(listOf(WallpaperChoice.Original) + presets.take(GRADIENT_PRESETS))
        layout.addView(menuTitle("צבעים חלקים"))
        tilesFor(presets.drop(GRADIENT_PRESETS))
        drawSelection()
        dialog.present()
        dialog.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            dialog.dismiss()
            val bitmap = chosenPhoto.takeIf { selected == customPhoto }
            menu("איפה להחיל את הרקע?", listOf(
                "רק בצ'אט הזה" to { applyWallpaper(target, selected, bitmap, global = false) },
                "ברירת מחדל לצ'אטים בלי רקע אישי" to { applyWallpaper(target, selected, bitmap, global = true) }
            ))
        }
    }

    private companion object {
        private const val RETURN_BUTTON = "return_to_reply"
        private const val GRADIENT_PRESETS = 9
    }

    private fun pickFile(upload: UploadType) {
        val target = activeWallpaperChat() ?: return
        if (pendingUpload != null || draft.chosenFile != null || app.pendingSend(draft) != null) return
        pendingUpload = Bundle().apply {
            putString("method", upload.method)
            putLong("bot", target.botId)
            putLong("chat", target.chatId)
            putLong("thread", draft.threadId)
            putString("revision", currentBot?.optString("credential_revision"))
            putBoolean("silent", draft.silent)
            putLong("reply", draft.reply?.optLong("id") ?: 0)
            // Never put private text in instance state. Cancel if a selected quote was lost.
            putBoolean("quoted", draft.reply?.has("selection") == true)
        }
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = upload.mime; addCategory(Intent.CATEGORY_OPENABLE)
            }, 42)
        } catch (_: android.content.ActivityNotFoundException) {
            pendingUpload = null
            toast("לא נמצא יישום לבחירת קובץ")
        }
    }

    @Deprecated("deprecated")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == wallpaperPickerRequest) {
            val target = pendingWallpaper
            pendingWallpaper = null
            if (target != null && target == activeWallpaperChat()) {
                val picked = data?.data
                if (resultCode == RESULT_OK && picked != null) {
                    thread {
                        val image = runCatching { wallpapers.readGalleryPhoto(picked) }.getOrNull()
                        post {
                            if (!isFinishing && !isDestroyed && activeWallpaperChat() == target) {
                                if (image == null) toast("לא ניתן לפתוח את התמונה. אפשר לבחור תמונה אחרת.")
                                showWallpaperPicker(target, image)
                            }
                        }
                    }
                } else showWallpaperPicker(target)
            }
            return
        }
        if (requestCode != 42) return
        val pending = pendingUpload
        pendingUpload = null
        if (resultCode != RESULT_OK || pending == null) return
        val uri = data?.data ?: return
        val bot = currentBot ?: return
        val chat = currentChat ?: return
        if (uri.scheme != "content" || uri.authority == "$packageName.incoming" || !store.isCurrent(bot) ||
            app.pendingSend(draft) != null || draft.chosenFile != null || pending.getLong("bot") != bot.optLong("id") ||
            pending.getLong("chat") != chat.optLong("id") || pending.getLong("thread") != draft.threadId ||
            pending.getString("revision") != bot.optString("credential_revision")) {
            toast("הקובץ לא נשלח. יש לבחור אותו שוב בצ'אט המתאים.")
            return
        }
        val owner = draft
        val reply = owner.reply?.takeIf { it.optLong("id") == pending.getLong("reply") }
        val selection = if (pending.getBoolean("quoted")) reply?.optJSONObject("selection") else null
        if (pending.getBoolean("quoted") && selection == null) {
            toast("הקובץ לא נשלח. יש לבחור שוב את הציטוט.")
            return
        }
        if (owner.edit != null || (owner.reply?.optLong("id") ?: 0L) != pending.getLong("reply")) {
            toast("התגובה השתנתה. יש לבחור את הקובץ מחדש.")
            return
        }
        val type = UploadType.entries.firstOrNull { it.method == pending.getString("method") } ?: return
        val params = messageParameters(owner.chatId, pending.getBoolean("silent"), pending.getLong("reply"), selection)
            .withThread(owner.threadId)
        val file = ChosenFile(uri, type, reply, params)
        owner.chosenFile = file
        confirmFile(bot, chat, owner, file)
    }

    private fun confirmFile(bot: JSONObject, chat: JSONObject, owner: Composer, file: ChosenFile) {
        val generation = app.warningGeneration
        thread {
            val warning = runCatching { store.retryLedger.uploadWarning(owner.scope, file.type) }
            post {
                if (owner !== draft || owner.chosenFile !== file) return@post
                if (!store.isCurrent(bot) || app.pendingSend(owner) != null || currentChat?.optLong("id") != owner.chatId) {
                    owner.chosenFile = null
                    toast("ההקשר השתנה. יש לבחור את הקובץ מחדש")
                    return@post
                }
                val prior = warning.getOrElse { error ->
                    owner.chosenFile = null
                    val detail = (error as? ApiException)?.displayMessage() ?: "לא ניתן לבדוק אזהרות כפילות במכשיר"
                    toast("הקובץ לא נשלח. $detail")
                    return@post
                }
                presentFileConfirmation(bot, chat, owner, file, prior, generation)
            }
        }
    }

    private fun presentFileConfirmation(bot: JSONObject, chat: JSONObject, owner: Composer, file: ChosenFile,
                                        prior: Boolean, generation: Long) {
        fun discard() {
            if (owner.chosenFile === file) owner.chosenFile = null
        }
        val target = buildString {
            if (prior) append("ייתכן שהעלאה קודמת מסוג זה לאותו יעד כבר נשלחה. לא נבדק אם זה אותו קובץ. " +
                "בדקו את השיחה לפני שליחה נוספת. אם השליחה הנוספת תאושר בטלגרם, האזהרה תוסר.\n\n")
            append("בוט: ").append(bot.optString("name")).append("\nשיחה: ").append(chatTitle(chat))
            if (chat.isForum()) append("\nנושא: ").append(if (owner.threadId > 0) owner.threadId.toString() else "כללי")
            file.reply?.let { append("\nבתגובה להודעה ").append(it.optLong("id")) }
            if (file.parameters.optBoolean("disable_notification")) append("\nשליחה שקטה")
        }
        val summary = tv(target, 16f, INK).apply { setPaddingRelative(dp(24), dp(6), dp(24), dp(12)) }
        val title = menuTitle("שליחת ${file.type.title}").apply { leading(R.drawable.tg_msg_input_attach2) }
        fileConfirmation?.dismiss()
        fileConfirmation = AlertDialog.Builder(this).setCustomTitle(title).setView(ScrollView(this).apply { addView(summary) })
            .setOnDismissListener { if (fileConfirmation === it) fileConfirmation = null }
            .apply {
                if (prior) setNeutralButton("הסר אזהרה") { _, _ ->
                    if (owner.chosenFile === file) {
                        discard()
                        reviewWarning(bot, chat, owner, SubmittedMessage.forUpload(file.type), file.type.title, generation)
                    }
                }
            }
            .setNegativeButton("ביטול") { _, _ -> discard() }
            .setOnCancelListener { discard() }
            .setPositiveButton(if (prior) "שליחה נוספת" else "שליחה") { _, _ ->
                if (owner.chosenFile !== file || isDestroyed || isFinishing || owner !== draft) return@setPositiveButton
                discard()
                if (owner.reply !== file.reply || owner.edit != null || !store.isCurrent(bot) ||
                    owner.revision != bot.optString("credential_revision") || owner.chatId != chat.optLong("id")) {
                    toast("היעד או התגובה השתנו. יש לבחור את הקובץ מחדש.")
                    return@setPositiveButton
                }
                val attempt = UploadAttempt(owner, file.reply)
                if (!app.beginSend(attempt)) return@setPositiveButton
                onUploadProgress(owner.scope)
                thread {
                    val marker = SubmittedMessage.forUpload(file.type)
                    var created: Boolean? = null
                    val result = attempt.run(submit = {
                        val access = requireSend(bot, chat, file.type.kind)
                        checkQuote(bot, owner, access, file.parameters)
                        store.requireUploadChat(bot.getLong("id"), owner.scope)
                        sendFile(bot, file, attempt) {
                            app.uploadChanged(attempt)
                            created = try {
                                store.claimSend(bot.getLong("id"), owner.scope, marker, confirmed = prior)
                            } catch (e: ApiException) {
                                throw e
                            } catch (_: Exception) {
                                throw ApiException("לא ניתן לשמור את מצב השליחה במכשיר")
                            }
                            store.requireUploadChat(bot.getLong("id"), owner.scope)
                        }
                    }, save = { updates.saveMessage(bot, it, outgoing = true, sentThread = owner.threadId) })
                    val finalResult = try {
                        created?.let { store.retryLedger.finish(owner.scope, marker, it,
                            MessageResult(result.accepted, uncertain = result.uncertain)) }
                        result
                    } catch (_: Exception) {
                        result.copy(label = result.label + " לא ניתן לעדכן את אזהרת הכפילות במכשיר.")
                    }
                    app.finishUpload(attempt, finalResult)
                }
            }.create().present(sheet = true)
    }

    private fun sendFile(bot: JSONObject, file: ChosenFile, attempt: UploadAttempt,
                         reserve: () -> Unit): JSONObject {
        check(!attempt.cancelled)
        val type = file.type
        val uri = file.uri
        var name = "file"
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        contentResolver.query(uri, columns, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0) name = c.getString(i) ?: name
                val size = c.getColumnIndex(OpenableColumns.SIZE)
                if (size >= 0 && !c.isNull(size) && c.getLong(size) > uploadLimit(type.method))
                    throw ApiException("הקובץ גדול מהמותר (${uploadLimit(type.method) / 1048576} מגה־בייט)")
            }
        }
        check(!attempt.cancelled)
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val input = contentResolver.openInputStream(uri)?.buffered() ?: throw ApiException("לא ניתן לקרוא את הקובץ")
        try {
            input.mark(1)
            if (input.read() == -1) throw ApiException("הקובץ ריק")
            input.reset()
            val client = api(bot)
            check(attempt.startWriting(reserve))
            app.uploadChanged(attempt)
            return client.upload(type.method, type.field, name, mime, input, file.parameters) { count, complete ->
                attempt.progress(count, complete)
                app.uploadChanged(attempt)
            }
        } finally {
            // A provider close failure cannot undo a Telegram acknowledgement.
            try { input.close() } catch (_: Exception) { }
        }
    }

    // ---------- message / chat / bot actions ----------
    private fun canDelete(access: ChatAccess, m: JSONObject) = access.canDelete(m.optBoolean("outgoing"),
        m.optLong("date"), System.currentTimeMillis() / 1000, m.optBoolean("dice"), m.optBoolean("undeletable"))

    private fun messageActions(bot: JSONObject, chat: JSONObject, m: JSONObject) {
        val id = m.optLong("id")
        if (id <= 0) return // A local synthetic event has no Telegram message ID.
        withAccess(bot, chat) { access ->
            val cid = chat.optLong("id")
            fun params() = JSONObject().put("chat_id", cid).put("message_id", id)
            val items = mutableListOf<Pair<String, () -> Unit>>()
            if (access.canSend(SendKind.TEXT)) {
                items.add("תגובה" to { startReply(bot, chat, m) })
                if (!access.protectedChat && !m.optBoolean("protected") && m.quotableText().isNotBlank()) {
                    items.add("בחירת ציטוט" to { chooseQuote(bot, chat, m) })
                }
            }
            val canEdit = m.optBoolean("outgoing") && m.optString("raw_text").isNotEmpty() && access.canSend(SendKind.TEXT)
            if (canEdit) items.add("עריכה" to {
                draft.edit = m
                draft.editing = FieldPosition(focus = true)
                draft.editText = m.optString("raw_text")
                draft.editMentions = mentionLinks(draft.editText, m.optJSONArray("mention_links"))
                restoreChatPosition(bot, chat)
            })
            if (access.allows(ChatOp.PIN) && !m.optBoolean("service")) {
                items.add("הצמד" to { bgTask {
                    requireOp(bot, chat, ChatOp.PIN); api(bot).callBool("pinChatMessage", params()); "הוצמד"
                } })
                items.add("הסר הצמדה" to { bgTask {
                    requireOp(bot, chat, ChatOp.PIN); api(bot).callBool("unpinChatMessage", params()); "הוסר"
                } })
            }
            val reactions = listOf("👍", "❤", "🔥", "🤣", "😱", "😢", "👎").filter { access.allowedReactions?.contains(it) != false }
            if (!m.optBoolean("service") && access.canSend(SendKind.REACTION) && reactions.isNotEmpty()) {
                items.add("תגובה בסמל" to {
                    val labels = mapOf("👍" to "אהבתי", "❤" to "לב", "🔥" to "אש", "🤣" to "מצחיק",
                        "😱" to "מופתע", "😢" to "עצוב", "👎" to "לא אהבתי")
                    menu("תגובה בסמל", reactions.map { e -> "$e ${labels.getValue(e)}" to { bgTask {
                        val fresh = requireSend(bot, chat, SendKind.REACTION)
                        if (fresh.allowedReactions?.contains(e) == false) throw ApiException("התגובה אינה זמינה בצ'אט")
                        api(bot).callBool("setMessageReaction", params().put("reaction", JSONArray().put(
                            JSONObject().put("type", "emoji").put("emoji", e)))); null
                    } } })
                })
            }
            if (access.kind != ChatKind.UNKNOWN && !access.directMessages && !access.protectedChat &&
                !m.optBoolean("protected") && !m.optBoolean("service")) {
                items.add("העבר לצ'אט אחר" to { relayMessage(bot, chat, m, copy = false) })
                items.add("העתק לצ'אט אחר" to { relayMessage(bot, chat, m, copy = true) })
            }
            if (canDelete(access, m)) items.add("מחק" to {
                menu("למחוק את ההודעה גם בטלגרם?", listOf("כן, מחק" to { bgTask {
                    if (!canDelete(managementAccess(bot, chat), m)) throw ApiException("אי אפשר למחוק את ההודעה")
                    api(bot).callBool("deleteMessage", params())
                    store.deleteMessage(bot, cid, id)
                    post {
                        if (activeWallpaperChat() == wallpaperChat(bot, chat)) {
                            if (draft.reply?.optLong("id") == id || draft.edit?.optLong("id") == id) {
                                if (draft.reply?.optLong("id") == id) draft.reply = null
                                if (draft.edit?.optLong("id") == id) draft.edit = null
                                showChat(bot, chat)
                            } else showChat(bot, chat, keepScroll = true)
                        }
                    }
                    "נמחק"
                } }))
            })
            if (items.isEmpty()) toast("אין פעולות זמינות להודעה") else menu("פעולות הודעה", items)
        }
    }

    private fun relayMessage(bot: JSONObject, chat: JSONObject, m: JSONObject, copy: Boolean) {
        val kind = m.optString("send_kind").let { name -> SendKind.entries.firstOrNull { it.name == name } } ?: SendKind.TEXT
        // Check the selected destination, not every chat the bot has ever seen.
        val chats = store.chats(bot.getLong("id")).filter { it.optLong("id") != chat.optLong("id") }
        if (chats.isEmpty()) { toast("אין צ'אטים נוספים"); return }
        val action = if (copy) "העתק" else "העבר"
        menu("בחירת יעד לבדיקת הרשאות", chats.map { target ->
            val label = "${chatTitle(target)} · ‎${target.getLong("id")}"
            label to {
                withAccess(bot, target) { access ->
                    if (!access.canSend(kind)) {
                        toast("אין הרשאה מאומתת לשליחה לצ'אט הזה")
                        return@withAccess
                    }
                    fun confirm(threadId: Long, topic: String) {
                        menu("$action אל $label$topic?", listOf(action to { bgTask {
                            requireSend(bot, target, kind)
                            val source = accessNow(bot, chat)
                            if (source.protectedChat || source.directMessages || source.kind == ChatKind.UNKNOWN)
                                throw ApiException("לא ניתן לשתף את התוכן")
                            val params = JSONObject().put("chat_id", target.getLong("id")).withThread(threadId)
                                .put("from_chat_id", chat.getLong("id")).put("message_id", m.getLong("id"))
                            val res = api(bot).callObj(if (copy) "copyMessage" else "forwardMessage", params)
                            if (!copy) updates.saveMessage(bot, res, outgoing = true, sentThread = threadId)
                            if (copy) "הועתק" else "הועבר"
                        } }))
                    }
                    if (target.isForum()) chooseTopic(bot, target) { id, name -> confirm(id, " · $name") }
                    else confirm(0, "")
                }
            }
        })
    }

    private fun chatInfo(bot: JSONObject, chat: JSONObject) {
        bgTask {
            val api = api(bot)
            val full = api.callObj("getChat", JSONObject().put("chat_id", chat.optLong("id")))
            updates.rememberChat(bot, full)
            val sb = StringBuilder()
            sb.append("${chatTitle(full)}\nסוג: ${chatKindLabel(full)}\nמזהה: ${full.optLong("id")}\n")
            if (full.optString("username").isNotEmpty()) sb.append("@${full.optString("username")}\n")
            if (full.optString("description").isNotEmpty()) sb.append("תיאור: ${full.optString("description")}\n")
            if (full.optString("bio").isNotEmpty()) sb.append("ביו: ${full.optString("bio")}\n")
            try { sb.append("חברים: ${api.call("getChatMemberCount", JSONObject().put("chat_id", chat.optLong("id")))}\n") } catch (_: Exception) {}
            try {
                val admins = api.callArr("getChatAdministrators", JSONObject().put("chat_id", chat.optLong("id")))
                sb.append("מנהלים:\n")
                for (i in 0 until admins.length()) {
                    val a = admins.optJSONObject(i) ?: continue
                    sb.append("• ${userName(a.optJSONObject("user"))} (${if (a.optString("status") == "creator") "בעלים" else "מנהל"})\n")
                }
            } catch (_: Exception) {}
            post {
                if (currentBot !== bot || !store.isCurrent(bot) || (currentChat != null && currentChat !== chat)) return@post
                AlertDialog.Builder(this).setTitle("מידע על הצ'אט").setMessage(sb.toString())
                    .setPositiveButton("סגור", null).create().present()
            }
            null
        }
    }

    // Opening the actions menu already performed a user-requested lookup. Never poll the sheet.
    private fun showPermissions(bot: JSONObject, chat: JSONObject, initial: ChatAccess) {
        val owner = draft
        val target = accessKey(bot, chat)
        val channel = chat.optString("type") == "channel"
        val identities = managementIdentity("בוט", bot.optString("name"), target.first) + "\n\n" +
            managementIdentity(if (channel) "ערוץ" else "קבוצה", chatTitle(chat), target.second)
        val status = tv("", 17f, TEAL, true).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPaddingRelative(dp(4), dp(14), dp(4), dp(6))
        }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val body = form(tv(identities, 15f), status, rows)
        val scroll = ScrollView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(body)
        }
        fun render(access: ChatAccess?) {
            scroll.scrollTo(0, 0)
            rows.removeAllViews()
            if (access == null) {
                status.text = "בודק את הרשאות הבוט…"
                return
            }
            status.text = "מצב הבוט · " + access.roleLabel
            if (access.role == BotRole.UNKNOWN || access.kind == ChatKind.UNKNOWN) {
                rows.addView(tv("לא ניתן לאמת את ההרשאות. יש לבדוק את החיבור וללחוץ על רענון.", 15f, MUTED))
                return
            }
            if (chat.isForum()) rows.addView(tv("הרשאות הניהול חלות על כל הקבוצה, בכל הנושאים.", 14f, MUTED))
            if (access.role == BotRole.ADMIN && !access.directMessages) {
                val rights = (promotionRights(access.kind) + ("can_send_welcome_messages" to "ניהול הודעות קבלת פנים"))
                    .filter { access.hasRight(it.first) }
                rows.addView(tv("הרשאות ניהול שהתקבלו", 15f, TEAL, true))
                rows.addView(tv(rights.joinToString(" · ") { it.second }.ifBlank { "לא דווחו הרשאות ניהול נתמכות" }, 15f))
            }
            rows.addView(tv("פעולות לפי הבדיקה האחרונה", 15f, TEAL, true).apply {
                setPaddingRelative(dp(4), dp(16), dp(4), dp(6))
            })
            for (item in access.managementRows()) {
                val line = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    contentDescription = item.label + " · " + item.status
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    setPadding(0, dp(8), 0, dp(8))
                    addView(tv(item.label, 16f, INK, true))
                    addView(tv(item.status, 14f, if (item.available == true) TEAL else MUTED))
                }
                rows.addView(line)
                rows.addView(View(this).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(-1, dp(1)))
            }
            rows.addView(tv("לפני ביצוע פעולה ההרשאות נבדקות שוב. טלגרם קובעת אם הפעולה מותרת.", 14f, MUTED))
        }
        permissionSheet?.dismiss()
        val sheet = AlertDialog.Builder(this).setCustomTitle(menuTitle("הרשאות הבוט").apply {
            leading(R.drawable.tg_settings_privacy, TEAL)
        }).setView(scroll).setPositiveButton("רענון", null).setNegativeButton("סגור", null).create()
        permissionSheet = sheet
        permissionTarget = target
        sheet.setOnDismissListener {
            if (permissionSheet === sheet) {
                permissionSheet = null
                permissionTarget = null
            }
        }
        render(initial)
        sheet.present(sheet = true)
        val refresh = sheet.getButton(AlertDialog.BUTTON_POSITIVE)
        refresh.minimumHeight = dp(48)
        sheet.getButton(AlertDialog.BUTTON_NEGATIVE).minimumHeight = dp(48)
        refresh.setOnClickListener {
            if (permissionSheet !== sheet || !refresh.isEnabled || !sheet.isShowing) return@setOnClickListener
            if (owner !== draft || currentBot !== bot || !store.isCurrent(bot)) {
                sheet.dismiss()
                return@setOnClickListener
            }
            refresh.isEnabled = false
            render(null)
            thread {
                val latest = try { managementAccess(bot, chat) } catch (_: Exception) { ChatAccess(ChatKind.UNKNOWN) }
                post {
                    if (permissionSheet !== sheet || !sheet.isShowing) return@post
                    if (owner !== draft || currentBot !== bot || !store.isCurrent(bot)) {
                        sheet.dismiss()
                        return@post
                    }
                    render(latest)
                    refresh.isEnabled = true
                }
            }
        }
    }

    private fun chatActions(bot: JSONObject, chat: JSONObject) = withAccess(bot, chat) { access ->
        val cid = chat.optLong("id")
        fun params() = JSONObject().put("chat_id", cid)
        val items = mutableListOf<Pair<String, () -> Unit>>("מידע" to { chatInfo(bot, chat) })
        val owner = draft
        if (owner.chatId == cid && currentChat === chat) items.add("הודעה מתוזמנת" to {
            if (owner === draft) scheduledMessage(bot, chat)
        })
        if (owner.chatId == cid && currentChat === chat && !activeInput?.text.isNullOrBlank())
            items.add("בדיקת אזהרה לטיוטה ללא שליחה" to {
                if (owner === draft) activeInput?.let { sendText(bot, chat, it, reviewOnly = true) }
            })
        if (chat.optString("type") in setOf("group", "supergroup", "channel")) {
            items.add("הרשאות הבוט" to {
                if (draft === owner && currentBot === bot && store.isCurrent(bot)) showPermissions(bot, chat, access)
            })
        }
        fun add(op: ChatOp, label: String, run: () -> Unit) {
            if (access.allows(op)) items.add(label to {
                if (draft === owner && currentBot === bot && store.isCurrent(bot)) run()
            })
        }
        fun setting(label: String, method: String, field: String) {
            val inp = input(label, multi = field == "description")
            dialog(label, form(inp)) {
                val value = inp.text.toString()
                bgTask {
                    requireOp(bot, chat, ChatOp.TITLE)
                    api(bot).callBool(method, params().put(field, value)); "נשמר"
                }
            }
        }
        add(ChatOp.TITLE, "שנה כותרת") { setting("כותרת", "setChatTitle", "title") }
        add(ChatOp.TITLE, "שנה תיאור") { setting("תיאור", "setChatDescription", "description") }
        add(ChatOp.INVITE, "צור קישור הזמנה נוסף") { bgTask {
            requireOp(bot, chat, ChatOp.INVITE)
            val link = api(bot).callObj("createChatInviteLink", params()).getString("invite_link")
            post {
                if (currentBot === bot && store.isCurrent(bot) && (currentChat == null || currentChat === chat)) {
                    val dialog = AlertDialog.Builder(this).setTitle("קישור הזמנה")
                        .setMessage(link).setPositiveButton("סגור", null).create()
                    dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    dialog.present()
                    dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
                }
            }; null
        } }
        add(ChatOp.RESTRICT, "השתק משתמש / אפס הגבלות") { restrictDialog(bot, chat, access, mute = true) }
        add(ChatOp.BAN, if (access.allows(ChatOp.UNBAN)) "חסום משתמש / שחרר חסימה" else "חסום משתמש") {
            restrictDialog(bot, chat, access, mute = false)
        }
        add(ChatOp.PROMOTE, "נהל הרשאות מנהל") { promoteDialog(bot, chat) }
        val pending = store.joinRequests(bot.optLong("id"), cid).size
        add(ChatOp.INVITE, "בקשות הצטרפות ($pending)") { showJoinRequests(bot, chat) }
        add(ChatOp.PIN, "הסר את כל ההצמדות") {
            menu("להסיר את כל ההצמדות?", listOf("כן, הסר" to { bgTask {
                requireOp(bot, chat, ChatOp.PIN); api(bot).callBool("unpinAllChatMessages", params()); "הוסרו"
            } }))
        }
        items.add("נקה היסטוריה מקומית" to {
            menu("לנקות את ההיסטוריה במכשיר?", listOf("כן, נקה" to {
                store.saveMessages(bot.optLong("id"), cid, emptyList())
                app.mediaCache.clean(bot.optLong("id"))
                if (currentChat == null) showChats(bot) else {
                    draft.reply = null
                    draft.edit = null
                    showChat(bot, chat)
                }
            }))
        })
        add(ChatOp.LEAVE, "עזוב את הצ'אט") {
            menu("הבוט יעזוב את הצ'אט?", listOf("כן, עזוב" to { bgTask {
                requireOp(bot, chat, ChatOp.LEAVE); api(bot).callBool("leaveChat", params())
                post {
                    accessByChat.remove(accessKey(bot, chat))
                    if (currentBot === bot && (currentChat == null || currentChat === chat)) showChats(bot)
                }; "הבוט עזב"
            } }))
        }
        items.add("הסר מהרשימה (מקומי)" to {
            store.hideChat(bot, cid)
            bgTask {
                app.schedules.forget(bot.getString("credential_revision"), cid)
                wallpapers.setChat(wallpaperChat(bot, chat), null, null)
                null
            }
            showChats(bot)
        })
        menu("פעולות צ'אט: ${chatTitle(chat)}", items)
    }

    private fun confirmBan(bot: JSONObject, chat: JSONObject, id: Long, release: Boolean) {
        if (currentBot !== bot || (currentChat != null && currentChat !== chat)) return
        val request = Any()
        banRequest = request
        val botId = bot.getLong("id")
        val chatId = chat.getLong("id")
        val revision = bot.getString("credential_revision")
        fun checkContext() {
            if (banRequest !== request || !store.isCurrentCredential(botId, revision) ||
                bot.optLong("id") != botId || bot.optString("credential_revision") != revision ||
                chat.optLong("id") != chatId) throw ApiException("ההקשר השתנה. יש לפתוח את הפעולה מחדש")
        }
        fun inspect(): BanReview {
            checkContext()
            return reviewBan(api(bot), botId, chatId, id, release)
        }
        bgTask {
            val shown = inspect()
            post {
                if (banRequest !== request || !store.isCurrent(bot)) return@post
                var confirmed = false
                dialog(shown.action, form(tv(shown.summary(), 16f, INK)),
                    if (release) "שחרר חסימה" else "חסום משתמש", sensitive = true) {
                    if (!confirmed) {
                        confirmed = true
                        bgTask {
                            if (inspect() != shown) throw ApiException("פרטי הפעולה השתנו. יש לבדוק אותם מחדש")
                            val params = JSONObject().put("chat_id", chatId).put("user_id", id)
                            if (release) params.put("only_if_banned", true)
                            checkContext()
                            api(bot).callBool(if (release) "unbanChatMember" else "banChatMember", params)
                            if (release) "החסימה הוסרה" else "המשתמש נחסם"
                        }
                    }
                }
            }
            null
        }
    }

    private fun confirmRestriction(bot: JSONObject, chat: JSONObject, id: Long, release: Boolean) {
        if (currentBot !== bot || (currentChat != null && currentChat !== chat)) return
        val request = Any()
        banRequest = request
        val botId = bot.getLong("id")
        val chatId = chat.getLong("id")
        val revision = bot.getString("credential_revision")
        fun checkContext() {
            if (banRequest !== request || !store.isCurrentCredential(botId, revision) ||
                store.chats(botId).none { it.optLong("id") == chatId })
                throw ApiException("ההקשר השתנה. יש לפתוח את הפעולה מחדש")
        }
        fun inspect(): RestrictionReview {
            checkContext()
            return reviewRestriction(api(bot), botId, chatId, id, release)
        }
        bgTask {
            val shown = inspect()
            // Validate the expiry before showing the dialog, and again immediately before writing.
            shown.payload()
            post {
                if (banRequest !== request || !store.isCurrent(bot)) return@post
                var confirmed = false
                dialog(shown.action, form(tv(shown.summary(), 16f, INK)),
                    if (release) "אפס הגבלות" else "השתק משתמש", sensitive = true) {
                    if (!confirmed) {
                        confirmed = true
                        bgTask {
                            if (inspect() != shown) throw ApiException("פרטי ההגבלות השתנו. יש לבדוק אותם מחדש")
                            val params = shown.payload()
                            checkContext()
                            api(bot).callBool("restrictChatMember", params)
                            if (release) "ההגבלות אופסו" else "המשתמש הושתק"
                        }
                    }
                }
            }
            null
        }
    }

    private fun restrictDialog(bot: JSONObject, chat: JSONObject, access: ChatAccess, mute: Boolean) {
        val screen = root
        val uid = input("מזהה משתמש", type = InputType.TYPE_CLASS_NUMBER)
        dialog(if (mute) "השתקה / שחרור" else "חסימה / שחרור", form(uid), "המשך") {
            val id = uid.text.toString().toLongOrNull()?.takeIf { it > 0 } ?: throw ApiException("נדרש מזהה משתמש חיובי")
            fun run(release: Boolean) {
                if (!mute) {
                    if (root === screen) confirmBan(bot, chat, id, release)
                    return
                }
                if (root === screen) confirmRestriction(bot, chat, id, release)
            }
            val items = mutableListOf<Pair<String, () -> Unit>>((if (mute) "השתק" else "חסום") to { run(false) })
            if (mute) items.add("אפס הגבלות אישיות לברירת המחדל" to { run(true) }) else if (access.allows(ChatOp.UNBAN)) items.add("שחרר חסימה" to { run(true) })
            menu("מה לעשות?", items)
        }
    }

    private fun editAdministrator(bot: JSONObject, chat: JSONObject, userId: Long, kind: ChatKind, demote: Boolean) {
        val botId = bot.getLong("id")
        val chatId = chat.getLong("id")
        val revision = bot.getString("credential_revision")
        val request = Any()
        adminRequest = request
        fun checkContext() {
            if (adminRequest !== request || !store.isCurrentCredential(botId, revision) ||
                store.chats(botId).none { it.optLong("id") == chatId })
                throw ApiException("ההקשר השתנה. יש לפתוח את הפעולה מחדש")
        }
        fun inspect(): AdminReview {
            checkContext()
            return reviewAdmin(api(bot), botId, chatId, userId, kind).also { checkContext() }
        }
        fun present(review: AdminReview, changed: Boolean) {
            if (adminRequest !== request || !store.isCurrent(bot)) return
            val warning = if (changed) "הפרטים השתנו. הפעולה בוטלה והנתונים רועננו. יש לבדוק מחדש.\n\n" else ""
            val summary = warning + review.identities + "\n\nהרשאות קיימות\n" + review.existing
            fun confirm(changes: Map<String, Boolean>) {
                val description = if (demote) "\n\nכל הרשאות הניהול יוסרו." else {
                    val added = review.labels(changes.filterValues { it }.keys)
                    val removed = review.labels(changes.filterValues { !it }.keys)
                    buildString {
                        if (added.isNotEmpty()) append("\n\nהרשאות שיתווספו\n").append(added)
                        if (removed.isNotEmpty()) append("\n\nהרשאות שיוסרו\n").append(removed)
                        append("\n\nיתר ההרשאות ומצב האנונימיות יישמרו.")
                    }
                }
                var confirmed = false
                dialog(if (demote) "הסרה מניהול" else "אישור שינוי הרשאות",
                    form(tv(summary + description, 16f, INK)), if (demote) "הסר מניהול" else "שמור שינויים",
                    sensitive = true) {
                    if (confirmed || adminRequest !== request) return@dialog
                    confirmed = true
                    bgTask {
                        val fresh = inspect()
                        if (fresh != review) {
                            post { present(fresh, changed = true) }
                            return@bgTask null
                        }
                        val data = if (demote) fresh.demotionPayload() else fresh.editPayload(changes)
                        checkContext()
                        api(bot).callBool("promoteChatMember", data)
                        if (demote) "המנהל הוסר מניהול" else "הרשאות המנהל עודכנו"
                    }
                }
            }
            if (demote) {
                confirm(emptyMap())
                return
            }
            if (review.ungrantable.isNotEmpty()) {
                val reason = "לבוט אין הרשאה לשמר את הזכויות הבאות ולכן העריכה חסומה"
                AlertDialog.Builder(this).setCustomTitle(menuTitle("לא ניתן לערוך הרשאות"))
                    .setMessage("$summary\n\n$reason\n" + review.labels(review.ungrantable))
                    .setPositiveButton("סגור", null).create().present()
                return
            }
            val list = form(tv(summary, 15f, INK),
                tv("בחירת הרשאות", 17f, TEAL, true),
                tv("אפשר לשנות רק זכויות שיש לבוט. ניהול הצ׳אט ואנונימיות נשמרים. הסרה מניהול היא פעולה נפרדת.", 14f, MUTED))
            val boxes = review.fields.mapValues { (key, label) ->
                CheckBox(this).apply {
                    text = label
                    textSize = 16f
                    layoutDirection = View.LAYOUT_DIRECTION_RTL
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    minimumHeight = dp(48)
                    isSaveEnabled = false
                    isChecked = review.target.rights.getValue(key)
                    isEnabled = review.changeable(key)
                    setTextColor(if (isEnabled) INK else MUTED)
                    buttonTintList = ColorStateList.valueOf(if (isEnabled) TEAL else MUTED)
                    list.addView(this, LinearLayout.LayoutParams(-1, -2))
                }
            }
            var reviewed = false
            dialog("עריכת הרשאות מנהל", list, "בדיקת שינויים", sensitive = true) {
                if (reviewed || adminRequest !== request) return@dialog
                val changes = boxes.mapValues { it.value.isChecked }.filter { (key, value) ->
                    review.target.rights[key] != value
                }
                review.editPayload(changes)
                reviewed = true
                confirm(changes)
            }
        }
        bgTask {
            val review = inspect()
            post { present(review, changed = false) }
            null
        }
    }

    private fun promoteDialog(bot: JSONObject, chat: JSONObject) {
        val uid = input("מזהה משתמש", type = InputType.TYPE_CLASS_NUMBER)
        val owner = draft
        val request = Any()
        adminRequest = request
        val botId = bot.getLong("id")
        val chatId = chat.getLong("id")
        val revision = bot.getString("credential_revision")
        fun checkContext() {
            if (adminRequest !== request || !store.isCurrentCredential(botId, revision) ||
                store.chats(botId).none { it.optLong("id") == chatId })
                throw ApiException("ההקשר השתנה. יש לפתוח את הפעולה מחדש")
        }
        fun active() = adminRequest === request && draft === owner && currentBot === bot &&
            store.isCurrent(bot) && !isFinishing && !isDestroyed
        dialog("ניהול מנהל", form(uid), "המשך") {
            if (!active()) return@dialog
            val id = uid.text.toString().toLongOrNull()?.takeIf { it > 0 && it != bot.optLong("id") }
                ?: throw ApiException("יש להזין מזהה משתמש אחר ותקין")
            val target = root
            bgTask {
                checkContext()
                val access = requireOp(bot, chat, ChatOp.PROMOTE)
                fun params() = JSONObject().put("chat_id", chat.optLong("id")).put("user_id", id)
                val member = api(bot).callObj("getChatMember", params())
                val status = member.optString("status")
                if (!member.matchesAdminUser(id) || status == "creator" || status == "administrator" && member.opt("can_be_edited") != true)
                    throw ApiException("הבוט אינו יכול לערוך את ההרשאות של המשתמש הזה")
                fun identity(value: JSONObject): List<Any> {
                    val user = value.optJSONObject("user")
                    if (!value.matchesAdminUser(id) || user == null || user.opt("is_bot") !is Boolean ||
                        (user.opt("first_name") as? String).isNullOrBlank())
                        throw ApiException("לא ניתן לאמת את זהות המשתמש")
                    return listOf(userName(user), user.optString("username"), user.getBoolean("is_bot"),
                        value.keys().asSequence().filter { it != "user" }.associateWith { value.opt(it) })
                }
                val shown = identity(member)
                val user = member.getJSONObject("user")
                val identities = listOf(managementIdentity("בוט", bot.optString("name"), botId),
                    managementIdentity(if (access.kind == ChatKind.CHANNEL) "ערוץ" else "קבוצה", chatTitle(chat), chatId),
                    managementIdentity("משתמש", userName(user), id)).joinToString("\n\n")
                val all = promotionRights(access.kind)
                fun promoteNew(selected: Set<String>): String {
                    checkContext()
                    if (selected.isEmpty() || status !in setOf("member", "restricted")) throw ApiException("לא נבחרו הרשאות")
                    val fresh = requireOp(bot, chat, ChatOp.PROMOTE)
                    val activeRights = promotionRights(fresh.kind).map { it.first }.toSet()
                    if (fresh.kind != access.kind || !fresh.hasRight("can_manage_chat") ||
                        !selected.all { it in activeRights && fresh.hasRight(it) })
                        throw ApiException("הרשאות הבוט השתנו")
                    val current = api(bot).callObj("getChatMember", params())
                    if (!current.matchesAdminUser(id) || current.optString("status") == "creator" || current.optString("status") == "administrator")
                        throw ApiException("המשתמש אינו ניתן לעריכה")
                    if (identity(current) != shown || current.optString("status") != status ||
                        status == "restricted" && current.opt("is_member") != true)
                        throw ApiException("מעמד המשתמש השתנה. יש לפתוח את התפריט מחדש.")
                    // New appointments never inherit an unselected right from the member response.
                    val payload = params().put("is_anonymous", false)
                    activeRights.forEach { key -> payload.put(key, key == "can_manage_chat" || key in selected) }
                    payload.put("can_send_welcome_messages", false)
                    checkContext()
                    if (!api(bot).callBool("promoteChatMember", payload)) throw ApiException("טלגרם לא אישרה את השינוי")
                    return "נשמר"
                }
                post {
                    if (root !== target || !active()) return@post
                    val items = mutableListOf<Pair<String, () -> Unit>>()
                    if (access.hasRight("can_manage_chat") &&
                        (status == "member" || status == "restricted" && member.opt("is_member") == true)) {
                        val grantable = all.filter { access.hasRight(it.first) }
                        items.add("קדם עם הרשאות נבחרות" to {
                            val checked = BooleanArray(grantable.size)
                            AlertDialog.Builder(this).setTitle("בחר הרשאות")
                                .setMultiChoiceItems(grantable.map { it.second }.toTypedArray(), checked) { _, i, isChecked -> checked[i] = isChecked }
                                .setNegativeButton("ביטול", null).setPositiveButton("המשך לאישור") { _, _ ->
                                    val selected = grantable.filterIndexed { i, _ -> checked[i] }.map { it.first }.toSet()
                                    if (!active()) return@setPositiveButton
                                    if (selected.isEmpty()) {
                                        toast("לא נבחרו הרשאות")
                                    } else {
                                        val labels = grantable.filter { it.first in selected }.joinToString(" · ") { it.second }
                                        var confirmed = false
                                        dialog("אישור קידום מנהל", form(tv(identities + "\n\nהרשאות שיינתנו: $labels" +
                                            "\nכל הרשאת מנהל כוללת גם ניהול בסיסי של הצ׳אט.")), "קדם מנהל", true) {
                                            if (!confirmed && active()) {
                                                confirmed = true
                                                bgTask { promoteNew(selected) }
                                            }
                                        }
                                    }
                                }.create().present()
                        })
                    }
                    if (status == "administrator") {
                        items.add("עריכת הרשאות מנהל" to {
                            if (active()) editAdministrator(bot, chat, id, access.kind, demote = false)
                        })
                        items.add("הורד מניהול" to {
                            if (active()) editAdministrator(bot, chat, id, access.kind, demote = true)
                        })
                        if (access.kind == ChatKind.SUPERGROUP) items.add("כותרת מנהל מותאמת" to {
                            val title = input("כותרת ללא אימוג׳י, עד 16 תווים")
                            title.setText(member.optString("custom_title"))
                            var confirmed = false
                            dialog("כותרת מנהל", form(tv(identities), tv("כותרת קיימת: " +
                                member.optString("custom_title").ifBlank { "ללא כותרת" }), title), "שמור כותרת", true) {
                                if (!confirmed && active()) {
                                    val value = title.text.toString()
                                    if (value.codePointCount(0, value.length) > 16)
                                        throw ApiException("הכותרת יכולה להכיל עד 16 תווים")
                                    confirmed = true
                                    bgTask {
                                        checkContext()
                                        requireOp(bot, chat, ChatOp.PROMOTE)
                                        val fresh = api(bot).callObj("getChatMember", params())
                                        if (identity(fresh) != shown || fresh.opt("status") != "administrator" ||
                                            fresh.opt("can_be_edited") != true) throw ApiException("פרטי המנהל השתנו")
                                        checkContext()
                                        api(bot).callBool("setChatAdministratorCustomTitle", params().put("custom_title", value)); "נשמר"
                                    }
                                }
                            }
                        })
                    }
                    if (items.isEmpty()) toast("אין פעולות זמינות למשתמש הזה") else menu("ניהול מנהל", items)
                }
                null
            }
        }
    }

    private fun showJoinRequests(bot: JSONObject, chat: JSONObject) = withAccess(bot, chat) { access ->
        if (!access.allows(ChatOp.INVITE)) { toast("לבוט אין הרשאה לטפל בבקשות הצטרפות"); return@withAccess }
        renderJoinRequests(bot, chat)
    }

    private fun renderJoinRequests(bot: JSONObject, chat: JSONObject) {
        val botId = bot.optLong("id"); val chatId = chat.optLong("id")
        val requests = store.joinRequests(botId, chatId)
        if (requests.isEmpty()) {
            AlertDialog.Builder(this).setCustomTitle(menuTitle("בקשות הצטרפות"))
                .setMessage("לא נשמרו בקשות לצ'אט הזה. כאן יופיעו בקשות שהבוט יקבל כשהאפליקציה מושכת עדכונים.")
                .setPositiveButton("סגור", null).create().present().window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
            return
        }
        menu("בקשות הצטרפות", requests.map { req ->
            val display = req.optString("name").filterNot { it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
                .replace('\n', ' ').replace('\r', ' ').take(80).ifBlank { "משתמש" }
            val handle = req.optString("username").takeIf { it.matches(Regex("[A-Za-z0-9_]+")) }?.let { "@$it" }
            fun ltr(value: String) = android.text.BidiFormatter.getInstance(true).unicodeWrap(value, android.text.TextDirectionHeuristics.LTR)
            val identifier = ltr(handle ?: req.optLong("user_id").toString())
            val timestamp = ltr(fmtDate(req.optLong("date")))
            "$display · $identifier\n$timestamp" to {
                fun decide(approve: Boolean) = bgTask {
                    requireOp(bot, chat, ChatOp.INVITE)
                    val uid = req.optLong("user_id"); val date = req.optLong("date")
                    // Do not act on a newer request if this menu shows an older one.
                    val active = store.joinRequests(botId, chatId).firstOrNull { it.optLong("user_id") == uid }
                    if (active == null || active.optLong("date") != date) throw ApiException("הבקשה השתנתה. פתח את הרשימה שוב.")
                    val method = if (approve) "approveChatJoinRequest" else "declineChatJoinRequest"
                    if (!api(bot).callBool(method, JSONObject().put("chat_id", chatId).put("user_id", uid)))
                        throw ApiException("טלגרם לא אישרה את הפעולה")
                    // If the network succeeded, report that outcome even when the local write fails.
                    try { store.removeJoinRequest(bot, chatId, uid, date) } catch (_: Exception) {
                        return@bgTask if (approve) "אושר בטלגרם, אך לא הוסר מהרשימה המקומית" else "נדחה בטלגרם, אך לא הוסר מהרשימה המקומית"
                    }
                    if (approve) "אושר" else "נדחה"
                }
                menu("$display · $identifier", listOf("אשר הצטרפות" to { decide(true) }, "דחה הצטרפות" to { decide(false) },
                    "הסר מהרשימה במכשיר בלבד" to {
                        menu("להסיר בלי לפעול בטלגרם?", listOf("כן, הסר מקומית" to { bgTask {
                            store.removeJoinRequest(bot, chatId, req.optLong("user_id"), req.optLong("date")); "הוסר מקומית"
                        } }))
                    }))
            }
        })
    }

    // ---------- compose extras ----------
    private fun extraAccess(bot: JSONObject, owner: Composer, type: ExtraType, params: JSONObject): ChatAccess {
        val id = bot.getLong("id")
        fun currentChat() = store.chats(id).firstOrNull { it.optLong("id") == owner.chatId }
            ?: throw ApiException("הצ׳אט אינו זמין עוד")
        val chat = currentChat()
        val access = loadAccess(bot, chat, owner.scope)
        val current = currentChat()
        if (!access.canSend(type.kind) || current.optBoolean("bot_blocked"))
            throw ApiException("לבוט אין הרשאת שליחה מתאימה בצ׳אט")
        if (chat.optString("type") != current.optString("type") || chat.isForum() != current.isForum())
            throw ApiException("יעד השליחה השתנה")
        val reply = params.optJSONObject("reply_parameters")
        if (owner.threadId > 0 || reply != null) {
            val messages = store.messages(id, owner.chatId)
            if (owner.threadId > 0 && messages.none { it.optLong("thread") == owner.threadId })
                throw ApiException("הנושא אינו זמין עוד")
            if (reply != null && !reply.has("quote") && messages.none {
                    it.optLong("thread") == owner.threadId && it.optLong("id") == reply.optLong("message_id")
                }) throw ApiException("הודעת המקור אינה זמינה עוד")
        }
        return access
    }

    private fun sendExtra(bot: JSONObject, chat: JSONObject, field: ComposerField, reply: JSONObject?,
                          type: ExtraType, fields: JSONObject) {
        val owner = field.owner
        fun current() = !isFinishing && !isDestroyed && field === activeInput && owner === draft &&
            owner.reply === reply && owner.edit == null && chatSearch == null &&
            owner.chatId == chat.optLong("id") && owner.revision == bot.optString("credential_revision") &&
            store.isCurrent(bot) && app.pendingSend(owner) == null
        if (!current()) {
            toast("ההודעה לא נשלחה. היעד או מצב השליחה השתנו")
            return
        }
        val params = owner.parameters()
        fields.keys().forEach { params.put(it, fields.get(it)) }
        val submitted = SubmittedMessage(fields.toString(), null, params, type)
        deliverMessage(bot, chat, field, submitted, params) { exact ->
            if (!current()) return@deliverMessage
            var consumed = false
            val generation = app.warningGeneration
            val items = mutableListOf<Pair<String, () -> Unit>>("ניסיון חוזר" to {
                if (!consumed) {
                    consumed = true
                    if (current()) deliverMessage(bot, chat, field, submitted, params, prompt = null)
                    else toast("ההודעה לא נשלחה. היעד או מצב השליחה השתנו")
                }
            })
            if (exact) items.add("הסרת אזהרה ללא שליחה" to {
                if (current()) reviewWarning(bot, chat, owner, submitted, type.title, generation)
            })
            menu("ייתכן שההודעה כבר נשלחה. לשלוח שוב?", items)
        }
    }

    private fun pollDialog(submit: (JSONObject) -> Unit) {
        val q = input("שאלת הסקר")
        val opts = input("אפשרויות, אחת בכל שורה", multi = true)
        val anon = CheckBox(this).apply { text = "אנונימי"; isChecked = true }
        val multi = CheckBox(this).apply { text = "בחירה מרובה" }
        val quiz = CheckBox(this).apply { text = "חידון (האפשרות הראשונה נכונה)" }
        dialog("סקר חדש", form(q, opts, anon, multi, quiz), "שלח סקר") {
            val question = q.text.toString().trim()
            val options = opts.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (question.codePointCount(0, question.length) !in 1..300) throw ApiException("יש להזין שאלה באורך עד 300 תווים")
            if (options.size !in 1..12 || options.any { it.codePointCount(0, it.length) > 100 })
                throw ApiException("יש להזין 1 עד 12 אפשרויות, עד 100 תווים לכל אפשרות")
            val params = JSONObject().put("question", question)
                .put("options", JSONArray(options.map { JSONObject().put("text", it) }))
                .put("is_anonymous", anon.isChecked)
                .put("allows_multiple_answers", multi.isChecked)
            if (quiz.isChecked) params.put("type", "quiz").put("correct_option_ids", JSONArray(listOf(0)))
            submit(params)
        }
    }

    private fun diceMenu(submit: (JSONObject) -> Unit) {
        menu("שלח", listOf("קובייה", "קליעה למטרה", "כדורסל", "כדורגל", "באולינג", "מכונת מזל")
            .zip(listOf("🎲", "🎯", "🏀", "⚽", "🎳", "🎰")).map { (label, emoji) ->
            "$emoji $label" to { submit(JSONObject().put("emoji", emoji)) }
        })
    }

    private fun locationDialog(submit: (JSONObject) -> Unit) {
        val numeric = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
        val lat = input("קו רוחב, למשל 31.7767", type = numeric)
        val lon = input("קו אורך, למשל 35.2345", type = numeric)
        dialog("שליחת מיקום", form(lat, lon), "שלח") {
            val latitude = coordinate(lat.text.toString(), 90.0) ?: throw ApiException("קו רוחב חייב להיות בין ‎-90 ל־90")
            val longitude = coordinate(lon.text.toString(), 180.0) ?: throw ApiException("קו אורך חייב להיות בין ‎-180 ל־180")
            submit(JSONObject()
                .put("latitude", latitude).put("longitude", longitude))
        }
    }

    private fun contactDialog(submit: (JSONObject) -> Unit) {
        val phone = input("מספר טלפון", type = InputType.TYPE_CLASS_PHONE)
        val name = input("שם פרטי")
        dialog("שליחת איש קשר", form(phone, name), "שלח") {
            if (phone.text.isBlank() || name.text.isBlank()) throw ApiException("יש להזין שם ומספר טלפון")
            submit(JSONObject()
                .put("phone_number", phone.text.toString().trim()).put("first_name", name.text.toString().trim()))
        }
    }

    private fun stickerDialog(submit: (JSONObject) -> Unit) {
        val fid = input("מזהה קובץ המדבקה")
        dialog("שליחת מדבקה", form(fid), "שלח") {
            val id = fid.text.toString().trim()
            if (!id.matches(Regex("[A-Za-z0-9_-]+"))) throw ApiException("יש להזין מזהה מדבקה תקין")
            submit(JSONObject().put("sticker", id))
        }
    }

    private fun inlineDialog(bot: JSONObject, chat: JSONObject, textIn: EditText) {
        val spec = input("כפתור בכל שורה: טקסט | קישור או טקסט | נתונים:ערך", multi = true)
        dialog("כפתורים צמודים", form(spec), "שלח עם ההודעה") {
            val rows = inlineRows(spec.text.toString())
            if (textIn.text.isBlank()) textIn.setText("בחר:")
            sendText(bot, chat, textIn, JSONObject().put("reply_markup",
                JSONObject().put("inline_keyboard", rows)))
        }
    }

    private fun replyKeyboardDialog(bot: JSONObject, chat: JSONObject, textIn: EditText) {
        val spec = input("כפתור בכל שורה", multi = true)
        dialog("מקלדת תשובה", form(spec), "שלח") {
            val rows = JSONArray()
            spec.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
                .forEach { rows.put(JSONArray().put(JSONObject().put("text", it))) }
            if (rows.length() == 0) throw ApiException("יש להזין לפחות כפתור אחד")
            if (textIn.text.isBlank()) textIn.setText("בחר מהמקלדת:")
            sendText(bot, chat, textIn, JSONObject().put("reply_markup", JSONObject()
                .put("keyboard", rows).put("resize_keyboard", true).put("one_time_keyboard", true)))
        }
    }

    // ---------- bot management ----------
    private fun historyMenu(bot: JSONObject) {
        val current = store.historyDays(bot.getLong("id"))
        menu("שמירת הודעות במכשיר · עד 500 לצ׳אט", listOf(0, 7, 30).map { days ->
            val label = if (days == 0) "ללא הגבלת זמן" else "$days ימים"
            (if (days == current) "$label · נבחר" else label) to {
                fun save() = bgTask {
                    store.setHistoryDays(bot, days)
                    app.mediaCache.clean(bot.getLong("id"))
                    post { if (currentBot === bot && currentChat == null) showChats(bot) }
                    "מדיניות השמירה עודכנה"
                }
                if (days == 0) save()
                else menu("למחוק מהמכשיר הודעות ישנות מ־$days ימים של הבוט הזה, גם בצ׳אטים מוסתרים? הפעולה אינה משנה דבר בטלגרם ולא ניתן לבטל אותה.",
                    listOf("אישור וניקוי מקומי" to { save() }))
            }
        })
    }

    private fun botActions(bot: JSONObject) {
        menu("ניהול @${bot.optString("username")}", listOf(
            "שמירת היסטוריה מקומית" to { historyMenu(bot) },
            "מידע על הבוט" to { bgTask {
                val me = api(bot).callObj("getMe")
                post { AlertDialog.Builder(this).setTitle("הבוט")
                    .setMessage("${me.optString("first_name")}\n@${me.optString("username")}\nמזהה: ${me.optLong("id")}\n" +
                        "יכול להצטרף לקבוצות: ${if (me.optBoolean("can_join_groups")) "כן" else "לא"}\n" +
                        "קורא כל הודעות קבוצה: ${if (me.optBoolean("can_read_all_group_messages")) "כן" else "לא"}\n" +
                        "תמיכה בשאילתות מתוך שיחה: ${if (me.optBoolean("supports_inline_queries")) "כן" else "לא"}")
                    .setPositiveButton("סגור", null).create().present() }; null } },
            "שם הבוט" to { textSetting(bot, "setMyName", "name", "שם חדש") },
            "תיאור הבוט" to { textSetting(bot, "setMyDescription", "description", "תיאור") },
            "תיאור קצר" to { textSetting(bot, "setMyShortDescription", "short_description", "תיאור קצר") },
            "פקודות (תפריט /)" to { commandsDialog(bot) },
            "שרת עדכונים · מידע" to { bgTask {
                val info = api(bot).callObj("getWebhookInfo")
                val host = Uri.parse(info.optString("url")).host ?: "לא פעיל"
                val pending = info.optInt("pending_update_count")
                post {
                    if (store.isCurrent(bot)) AlertDialog.Builder(this).setTitle("שרת עדכונים")
                        .setMessage("שרת: $host\nעדכונים ממתינים: $pending")
                        .setPositiveButton("סגור", null).create().present()
                }; null
            } },
            "שרת עדכונים · הגדרה" to {
                val url = input("כתובת מאובטחת של השרת").apply {
                    textDirection = View.TEXT_DIRECTION_LTR
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                }
                dialog("הגדרת שרת עדכונים תעביר עדכונים לשרת הזה ותפסיק את משיכתם כאן", form(url), "קבע", sensitive = true) {
                    val target = url.text.toString().trim()
                    if (!validWebhook(target)) throw ApiException("יש להזין כתובת מאובטחת תקינה לשרת העדכונים")
                    bgTask {
                        api(bot).callBool("setWebhook", JSONObject().put("url", target))
                        "שרת העדכונים הוגדר"
                    }
                }
            },
            "שרת עדכונים · ניתוק וחזרה למשיכה" to {
                menu("לנתק את שרת העדכונים ולחדש את המשיכה במכשיר?", listOf("כן, מחק" to { bgTask {
                    api(bot).callBool("deleteWebhook", JSONObject().put("drop_pending_updates", false))
                    "שרת העדכונים נותק. משיכת העדכונים תתחדש אוטומטית."
                } }))
            },
            "מחק בוט מהאפליקציה" to {
                menu("למחוק את הבוט, ההודעות והבקשות מהמכשיר?", listOf("כן, מחק מהמכשיר" to { bgTask {
                    val id = bot.getLong("id")
                    if (!store.isCurrent(bot)) throw ApiException("הבוט השתנה")
                    store.removeBot(id)
                    app.schedules.forget(bot.getString("credential_revision"))
                    post {
                        accessByChat.keys.removeAll { it.first == id }
                        if (currentBot == null || currentBot?.optLong("id") == id) showBots()
                    }
                    app.mediaCache.clean(id)
                    wallpapers.clearBot(id)
                    null
                } }))
            }
        ))
    }

    private fun textSetting(bot: JSONObject, method: String, field: String, hint: String) {
        val inp = input(hint, multi = true)
        dialog(hint, form(inp), "שמור") {
            val value = inp.text.toString()
            bgTask { api(bot).callBool(method, JSONObject().put(field, value)); "נשמר ✅" }
        }
    }

    private fun commandsDialog(bot: JSONObject) {
        bgTask {
            val current = api(bot).callArr("getMyCommands")
            val sb = StringBuilder()
            for (i in 0 until current.length()) {
                val c = current.optJSONObject(i) ?: continue
                sb.append("${c.optString("command")} - ${c.optString("description")}\n")
            }
            post {
                if (!store.isCurrent(bot)) return@post
                val inp = input("פקודה בכל שורה: start - התחלה", multi = true)
                inp.setText(sb.toString().trim())
                dialog("פקודות הבוט", form(inp), "שמור") {
                    val cmds = JSONArray()
                    inp.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                        val p = line.split("-", limit = 2).map { it.trim() }
                        cmds.put(JSONObject().put("command", p[0].removePrefix("/"))
                            .put("description", p.getOrNull(1) ?: p[0]))
                    }
                    bgTask {
                        if (cmds.length() == 0) api(bot).callBool("deleteMyCommands")
                        else api(bot).callBool("setMyCommands", JSONObject().put("commands", cmds))
                        "הפקודות נשמרו ✅"
                    }
                }
            }
            null
        }
    }
}
