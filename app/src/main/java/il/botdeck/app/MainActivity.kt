package il.botdeck.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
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
    private var currentBot: JSONObject? = null
    private var currentChat: JSONObject? = null
    // Non-null for a chat opened from local search, including a chat-title-only match.
    private data class LocalSearchView(val messageId: Long?)
    private var localSearchView: LocalSearchView? = null
    private var draft = Composer("", 0)
    private var activeInput: EditText? = null
    private val accessByChat = mutableMapOf<Pair<Long, Long>, ChatAccess>() // UI thread only
    private fun accessKey(bot: JSONObject, chat: JSONObject) = bot.optLong("id") to chat.optLong("id")
    private fun keysTrue(json: JSONObject) = json.keys().asSequence().filter { json.optBoolean(it) }.toSet()
    private fun loadAccess(bot: JSONObject, chat: JSONObject): ChatAccess {
        val client = api(bot)
        val cid = chat.optLong("id")
        val full = client.callObj("getChat", JSONObject().put("chat_id", cid))
        val kind = when (full.optString("type")) {
            "private" -> ChatKind.PRIVATE; "group" -> ChatKind.GROUP; "supergroup" -> ChatKind.SUPERGROUP
            "channel" -> ChatKind.CHANNEL; else -> ChatKind.UNKNOWN
        }
        val self = if (kind in setOf(ChatKind.PRIVATE, ChatKind.UNKNOWN)) JSONObject() else
            client.callObj("getChatMember", JSONObject().put("chat_id", cid).put("user_id", bot.optLong("id")))
        val role = when (self.optString("status")) {
            "creator" -> BotRole.OWNER; "administrator" -> BotRole.ADMIN; "member" -> BotRole.MEMBER
            "restricted" -> BotRole.RESTRICTED; "left", "kicked" -> BotRole.LEFT; else -> BotRole.UNKNOWN
        }
        val reactions = full.optJSONArray("available_reactions")?.let { values ->
            (0 until values.length()).mapNotNull { values.optJSONObject(it)?.optString("emoji") }.filter { it.isNotEmpty() }.toSet()
        }
        return ChatAccess(kind, role, keysTrue(self), full.optJSONObject("permissions")?.let { permissions ->
                if (!permissions.has("can_react_to_messages") && permissions.optBoolean("can_send_messages"))
                    keysTrue(permissions) + "can_react_to_messages" else keysTrue(permissions)
            },
            self.optBoolean("is_member"), chat.optBoolean("bot_blocked"), full.optBoolean("has_protected_content"),
            reactions, full.optBoolean("is_direct_messages"))
    }
    private fun accessNow(bot: JSONObject, chat: JSONObject): ChatAccess = loadAccess(bot,
        store.chats(bot.optLong("id")).firstOrNull { it.optLong("id") == chat.optLong("id") } ?: chat)
    private fun requireOp(bot: JSONObject, chat: JSONObject, op: ChatOp): ChatAccess = accessNow(bot, chat).also {
        if (!it.allows(op)) throw ApiException("לבוט אין הרשאה לפעולה הזאת בצ'אט")
    }
    private fun requireSend(bot: JSONObject, chat: JSONObject, kind: SendKind): ChatAccess = accessNow(bot, chat).also {
        if (!it.canSend(kind)) throw ApiException("לבוט אין הרשאת שליחה מתאימה בצ'אט")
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
    private var pendingUpload: Bundle? = null
    private val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun color(light: String, night: String) = Color.parseColor(if (dark) night else light)
    private val TEAL get() = color("#08678F", "#85CCFF")
    private val INK get() = color("#17212B", "#F1F5F8")
    private val MUTED get() = color("#576879", "#AABACB")
    private val BG get() = color("#F1F4F6", "#141E2A")
    private val SURFACE get() = color("#FFFFFF", "#202F40")
    private val LINE get() = color("#E6EDF1", "#34495E")
    private val BAR get() = color("#3C6182", "#212F40")
    private val CHAT_BG get() = color("#D9E7D1", "#132233")
    private val OUT get() = color("#E1FFC7", "#284E70")
    private val WALL_ACCENT get() = color("#C9DAC0", "#1A3146")
    private val AVATARS = listOf("#5B9BD5", "#9E79B5", "#4C9B83", "#AF795C", "#658AB2")
    private fun wallpaper() = object : android.graphics.drawable.Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = WALL_ACCENT; style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat() }
        override fun draw(canvas: Canvas) {
            val save = canvas.save()
            canvas.clipRect(bounds)
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.drawColor(CHAT_BG)
            val step = dp(48).coerceAtLeast(1)
            for (y in 0..bounds.height() step step) for (x in 0..bounds.width() step step) {
                val cx = (x + if (y / step % 2 == 0) dp(9) else dp(29)).toFloat()
                val cy = (y + dp(12)).toFloat()
                canvas.drawCircle(cx, cy, dp(2).toFloat(), paint)
                canvas.save(); canvas.rotate(45f, cx + dp(16), cy + dp(17))
                canvas.drawRect(cx + dp(13), cy + dp(14), cx + dp(19), cy + dp(20), paint)
                canvas.restore()
            }
            canvas.restoreToCount(save)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
        @Suppress("DEPRECATION") override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
    }
    private fun touch(fill: Int = Color.TRANSPARENT, radius: Int = 24) = RippleDrawable(
        ColorStateList.valueOf(0x260C73AB), bg(fill, radius), bg(Color.WHITE, radius))
    private fun avatar(title: String, id: Long, size: Int = 52) = tv(title.trim().let { if (it.isEmpty()) "•" else it.substring(0, it.offsetByCodePoints(0, 1)).uppercase() },
        if (size < 40) 16f else 23f, Color.WHITE, true).apply {
        gravity = Gravity.CENTER
        background = bg(Color.parseColor(AVATARS[Math.floorMod(id, AVATARS.size.toLong()).toInt()]), size)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun iconButton(kind: String, label: String, ink: Int, fill: Int = Color.TRANSPARENT, action: () -> Unit): View =
        object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ink; strokeWidth = 1.8f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
                style = Paint.Style.STROKE
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                canvas.save(); canvas.translate(width / 2f - dp(12), height / 2f - dp(12)); canvas.scale(dp(24) / 24f, dp(24) / 24f)
                when (kind) {
                    "back" -> { canvas.drawLine(5f, 12f, 19f, 12f, paint); canvas.drawLine(13f, 6f, 19f, 12f, paint); canvas.drawLine(13f, 18f, 19f, 12f, paint) }
                    "add" -> { canvas.drawLine(12f, 5f, 12f, 19f, paint); canvas.drawLine(5f, 12f, 19f, 12f, paint) }
                    "close" -> { canvas.drawLine(6f, 6f, 18f, 18f, paint); canvas.drawLine(18f, 6f, 6f, 18f, paint) }
                    "attach" -> {
                        val path = android.graphics.Path().apply {
                            moveTo(9f, 15f); lineTo(16f, 8f); cubicTo(18f, 6f, 21f, 9f, 19f, 11f)
                            lineTo(10f, 20f); cubicTo(6f, 24f, 1f, 19f, 5f, 15f)
                            lineTo(14f, 6f); cubicTo(18f, 2f, 24f, 8f, 20f, 12f); lineTo(12f, 20f)
                        }; canvas.drawPath(path, paint)
                    }
                    "wallpaper" -> {
                        canvas.drawRoundRect(3f, 4f, 21f, 20f, 3f, 3f, paint)
                        canvas.drawCircle(15.5f, 8.5f, 1.5f, paint)
                        canvas.drawLine(4f, 17f, 9f, 12f, paint)
                        canvas.drawLine(9f, 12f, 13f, 16f, paint)
                        canvas.drawLine(13f, 16f, 16f, 13f, paint)
                        canvas.drawLine(16f, 13f, 20f, 17f, paint)
                    }
                    "send" -> {
                        paint.style = Paint.Style.FILL
                        val path = android.graphics.Path().apply { moveTo(3f, 12f); lineTo(21f, 4f); lineTo(18f, 21f); lineTo(12f, 16f); lineTo(17f, 9f); lineTo(9f, 14f); close() }
                        canvas.drawPath(path, paint); paint.style = Paint.Style.STROKE
                    }
                    else -> { paint.style = Paint.Style.FILL; for (cy in listOf(5f, 12f, 19f)) canvas.drawCircle(12f, cy, 1.65f, paint); paint.style = Paint.Style.STROKE }
                }
                canvas.restore()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = touch(fill)
            contentDescription = label; isFocusable = true; setOnClickListener { action() }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BAR
        window.navigationBarColor = SURFACE
        window.decorView.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        store = app.store
        wallpapers = app.wallpapers
        app.listener = this
        val migrated = store.migrateLegacyTokens()
        val bots = store.bots()
        bots.forEach { updates.startPolling(it) }
        val restoreBot = savedInstanceState?.getLong("active_bot")?.let { id ->
            bots.find { it.optLong("id") == id && !it.optBoolean("credentials_unavailable") }
        }
        val restoreChat = savedInstanceState?.getLong("active_chat")?.let { id ->
            restoreBot?.let { store.chats(it.optLong("id")).find { chat -> chat.optLong("id") == id } }
        }
        if (restoreBot != null && restoreChat != null) {
            val previous = lastNonConfigurationInstance as? Composer
            if (previous?.revision == restoreBot.optString("credential_revision") && previous.chatId == restoreChat.optLong("id")) {
                draft = previous
                currentBot = restoreBot
                currentChat = restoreChat
            }
            val search = savedInstanceState?.getBundle("active_local_search")?.let { state ->
                LocalSearchView(state.getLong("message").takeIf { state.containsKey("message") })
            }
            showChat(restoreBot, restoreChat, threadId = savedInstanceState?.getLong("active_thread") ?: 0,
                fromSearch = search)
        }
        else if (restoreBot != null) showChats(restoreBot) else showBots()
        if (savedInstanceState?.getBoolean("wallpaper_gallery_open") == true) pendingWallpaper = activeWallpaperChat()
        pendingUpload = savedInstanceState?.getBundle("upload")
        if (!migrated) toast("לא ניתן להצפין טוקנים ישנים. הטוקנים לא נמחקו, נסה לפתוח מחדש את האפליקציה.")
    }

    override fun onRetainNonConfigurationInstance(): Any? = draft.takeIf { currentChat != null }

    @Suppress("DEPRECATION")
    @Deprecated("Legacy back navigation for Android 8 and later")
    override fun onBackPressed() {
        val bot = currentBot
        when {
            bot == null -> super.onBackPressed()
            currentChat != null -> showChats(bot)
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
                search.messageId?.let { putLong("message", it) }
            })
        }
        outState.putBundle("upload", pendingUpload)
        outState.putBoolean("wallpaper_gallery_open", pendingWallpaper != null)
    }

    override fun onDestroy() {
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
        connectionLabels[revision]?.text = status.label
        val bot = currentBot ?: return
        val chat = currentChat ?: return
        if (status.state == Connection.ONLINE && bot.optString("credential_revision") == revision &&
            accessByChat[accessKey(bot, chat)]?.kind == ChatKind.UNKNOWN) loadComposerAccess(bot, chat)
    }

    private fun connectionLabel(bot: JSONObject): TextView {
        val revision = bot.optString("credential_revision")
        return tv(updates.status(revision).label, 14f, MUTED).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPaddingRelative(dp(16), dp(4), dp(16), dp(8))
            connectionLabels[revision] = this
        }
    }

    private val refresh = Runnable {
        val bot = currentBot ?: return@Runnable
        val chat = currentChat
        if (chat == null) showChats(bot) else showChat(bot, chat, keepScroll = true)
    }

    override fun onChanged(botId: Long, chatId: Long, roleChanged: Boolean) {
        if (roleChanged) accessByChat.remove(botId to chatId)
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
        background = touch(if (filled) TEAL else SURFACE, 18)
        setTextColor(if (filled && dark) BG else if (filled) Color.WHITE else TEAL)
        minHeight = dp(48); minimumHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
        setOnClickListener { onClick() }
    }
    private fun input(hint: String, multi: Boolean = false, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
        this.hint = hint; textSize = 16f; background = bg(BG, 17)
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
                       onIdentity: (() -> Unit)? = null): LinearLayout {
        connectionLabels.clear()
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(if (isChat) CHAT_BG else BG)
            layoutDirection = View.LAYOUT_DIRECTION_RTL; textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BAR); minimumHeight = dp(56)
        }
        if (back != null) bar.addView(iconButton("back", "חזרה", Color.WHITE, action = back))
        val identity = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPaddingRelative(dp(if (back == null) 16 else 0), 0, dp(4), 0)
            avatarId?.let { addView(avatar(title, it, 36)) }
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(dp(if (avatarId == null) 0 else 8), 0, 0, 0)
                addView(tv(title, 19f, Color.WHITE, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                if (subtitle != null) addView(tv(subtitle, 12f, Color.parseColor("#E4EDF6")).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (onIdentity != null) {
                background = touch()
                setOnClickListener { onIdentity() }
            }
        }
        bar.addView(identity)
        actions.forEach { (label, fn) ->
            val kind = when {
                label.startsWith("＋") -> "add"
                label == "רקע הצ'אט" -> "wallpaper"
                else -> "more"
            }
            bar.addView(iconButton(kind, label.removePrefix("＋").trim(), Color.WHITE, action = fn))
        }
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
        scroll.addView(content); outer.addView(scroll)
        root = content
        setContentView(outer)
        return content
    }
    private fun chatKindLabel(chat: JSONObject) = when (chat.optString("type")) {
        "private" -> "שיחה פרטית"; "group", "supergroup" -> "קבוצה"; "channel" -> "ערוץ"; else -> "צ'אט"
    }
    private fun listRow(title: String, sub: String, id: Long, time: String? = null,
                        action: () -> Unit, more: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val row = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(74)
            setPaddingRelative(dp(14), dp(8), dp(8), dp(8)); background = touch(SURFACE, 0)
            addView(avatar(title, id))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(10), 0, dp(4), 0)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    addView(tv(title, 17f, INK, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    if (!time.isNullOrEmpty()) addView(tv(time, 12f, MUTED).apply { textDirection = View.TEXT_DIRECTION_LTR })
                })
                addView(tv(sub, 14f, MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(iconButton("more", "אפשרויות עבור $title", MUTED, action = more))
            setOnClickListener { action() }; setOnLongClickListener { more(); true }
        }
        addView(row)
        addView(View(this@MainActivity).apply { setBackgroundColor(LINE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { marginStart = dp(78) })
    }
    private fun toast(msg: String) = post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    private fun api(bot: JSONObject) = updates.api(bot)
    private fun bgTask(work: () -> String?) {
        thread {
            try { work()?.let { toast(it) } }
            catch (e: Exception) {
                val message = (e as? ApiException)?.message ?: "הפעולה לא הושלמה"
                toast("שגיאה: $message")
            }
        }
    }
    private fun dialog(title: String, view: View, ok: String = "אישור", sensitive: Boolean = false, onOk: () -> Unit) {
        val scroll = ScrollView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(view)
        }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(scroll)
            .setPositiveButton(ok, null).setNegativeButton("ביטול", null).create()
        if (sensitive) dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                onOk()
                dialog.dismiss()
            } catch (e: ApiException) {
                toast(e.message ?: "יש לבדוק את הפרטים")
            }
        }
    }
    private fun menuTitle(title: String) = tv(title, 19f, INK, true).apply {
        setPaddingRelative(dp(24), dp(17), dp(24), dp(11))
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }
    private fun menu(title: String, items: List<Pair<String, () -> Unit>>) {
        AlertDialog.Builder(this).setCustomTitle(menuTitle(title))
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }.show()
            .window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
    }
    private fun form(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(4))
        views.forEach { addView(it) }
    }
    private fun fmtDate(sec: Long): String =
        if (sec == 0L) "" else SimpleDateFormat("dd/MM HH:mm", Locale("he")).format(Date(sec * 1000))
    // ---------- bots screen ----------
    private fun showBots() {
        currentBot = null; currentChat = null; activeComposer = null; localSearchView = null
        draft = Composer("", 0); activeInput = null
        val content = screen("BotDeck", actions = listOf("＋ הוסף בוט" to { addBotDialog() }), subtitle = "הבוטים שלי")
        val bots = store.bots()
        if (bots.isEmpty()) {
            content.addView(card().apply {
                addView(tv("עדיין אין בוטים", 19f, INK, true))
                addView(tv("צור בוט ב־@BotFather, העתק את הטוקן, והוסף אותו כאן. הטוקן נשמר רק במכשיר.", 15f, MUTED))
                addView(btn("➕ הוסף בוט עם טוקן") { addBotDialog() })
            })
        }
        bots.forEach { bot ->
            val chats = store.chats(bot.optLong("id"))
            val title = bot.optString("name", "בוט")
            val locked = bot.optBoolean("credentials_unavailable")
            val sub = if (locked) "הטוקן לא זמין · חבר מחדש" else "@${bot.optString("username")}  ·  ${chats.size} צ'אטים"
            content.addView(listRow(title, sub, bot.optLong("id"),
                action = { if (locked) addBotDialog() else showChats(bot) }, more = { botActions(bot) }))
            if (!locked) content.addView(connectionLabel(bot))
        }
        content.addView(tv("טיפ: כדי שצ'אט יופיע, שלח הודעה לבוט או הוסף אותו לקבוצה. אפשר גם להוסיף צ'אט ידנית לפי מזהה או @username.", 13f, MUTED)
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
                val bot = try { store.saveBot(me, token) } catch (_: Exception) {
                    throw ApiException("המכשיר לא הצליח לשמור את הטוקן בצורה מוצפנת")
                }
                updates.startPolling(bot)
                post { if (currentBot == null || currentBot?.optLong("id") == bot.optLong("id")) showBots() }
                "הבוט @${me.optString("username")} חובר ✅"
            }
        }
    }

    // ---------- chats screen ----------
    private fun showChats(bot: JSONObject) {
        activeComposer = null
        currentBot = bot; currentChat = null; localSearchView = null
        draft = Composer("", 0); activeInput = null
        val content = screen(bot.optString("name"), back = { showBots() },
            actions = listOf("＋ הוסף צ'אט" to { addChatDialog(bot) }, "ניהול הבוט" to { botActions(bot) }),
            subtitle = "@${bot.optString("username")}", avatarId = bot.optLong("id"))
        content.addView(connectionLabel(bot))
        content.addView(btn("חיפוש במכשיר", false) { searchDialog(bot) })
        val chats = store.chats(bot.optLong("id"))
        if (chats.isEmpty()) content.addView(card().apply {
            addView(tv("אין צ'אטים עדיין", 18f, INK, true))
            addView(tv("שלח הודעה לבוט @${bot.optString("username")} או הוסף אותו לקבוצה כדי שהצ'אט יופיע כאן. טלגרם שולחת לבוט בקבוצות עדכונים לפי הרשאות הניהול שלו והגדרות הפרטיות.", 14f, MUTED))
        })
        chats.forEach { chat ->
            val msgs = store.messages(bot.optLong("id"), chat.optLong("id"))
            val last = msgs.lastOrNull()
            val topic = last?.optLong("thread") ?: 0L
            val preview = (if (topic > 0) "‎#$topic · " else "") + (last?.optString("text")?.replace('\n', ' ')?.ifBlank { null } ?: chatKindLabel(chat))
            content.addView(listRow(chatTitle(chat), preview, chat.optLong("id"),
                last?.let { msgClock(it.optLong("date")) }, action = { showChat(bot, chat, threadId = topic) }, more = { chatActions(bot, chat) }))
        }
    }

    private fun searchDialog(bot: JSONObject) {
        val input = input("שם צ׳אט, טקסט או כיתוב").apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val note = tv("החיפוש נעשה במכשיר בלבד, בצ׳אטים שברשימה ובהודעות השמורות של הבוט הזה. עד 100 תוצאות.", 14f, MUTED)
        dialog("חיפוש מקומי", form(note, input), "חיפוש") {
            val query = input.text.toString()
            if (searchKey(query).isEmpty()) throw ApiException("יש להזין טקסט לחיפוש")
            bgTask {
                val hits = store.search(bot, query)
                post {
                    if (currentBot !== bot || currentChat != null || !store.isCurrent(bot)) return@post
                    if (hits.isEmpty()) toast("לא נמצאו תוצאות במכשיר")
                    else menu("תוצאות במכשיר", hits.map { hit -> hit.label to {
                        showChat(bot, hit.chat, threadId = hit.threadId, fromSearch = LocalSearchView(hit.messageId))
                    } })
                }
                null
            }
        }
    }

    private fun addChatDialog(bot: JSONObject) {
        val idIn = input("מזהה צ'אט או @username")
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
    private fun renderMessages(bot: JSONObject, chat: JSONObject, content: LinearLayout, scrollToEnd: Boolean) {
        val focusId = localSearchView?.messageId
        var match: View? = null
        val scroll = content.parent as ScrollView
        val previousY = scroll.scrollY
        val nearEnd = content.height - scroll.height - previousY <= dp(72)
        content.removeAllViews()
        val msgs = store.messages(bot.optLong("id"), chat.optLong("id"))
            .filter { it.optLong("thread") == draft.threadId }
        if (msgs.isEmpty()) content.addView(tv("עדיין אין הודעות", 14f, INK).apply {
            background = bg(if (dark) OUT else WALL_ACCENT, 14)
            setPadding(dp(14), dp(5), dp(14), dp(5))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12)
            }
        })
        var previousDay = ""
        val dayFmt = SimpleDateFormat("d MMMM yyyy", Locale.forLanguageTag("he"))
        val width = (resources.displayMetrics.widthPixels * 0.78).toInt().coerceAtMost(dp(480))
        fun bubbleText() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val group = chat.optString("type") in setOf("group", "supergroup")
        val byId = msgs.filter { it.optLong("id") > 0 }.associateBy { it.optLong("id") }
        msgs.forEach { m ->
            val sec = m.optLong("date")
            val day = if (sec > 0) dayFmt.format(Date(sec * 1000)) else ""
            if (day.isNotEmpty() && day != previousDay) {
                previousDay = day
                content.addView(tv(day, 12f, INK, true).apply {
                    background = bg(if (dark) OUT else WALL_ACCENT, 14)
                    setPadding(dp(10), dp(3), dp(10), dp(4))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, dp(6), 0, dp(8))
                    }
                })
            }
            val out = m.optBoolean("outgoing")
            val service = m.optBoolean("service") || m.optLong("id") <= 0
            val bubbleColor = if (service) (if (dark) OUT else WALL_ACCENT) else if (out) OUT else SURFACE
            val corner = dp(15).toFloat(); val small = dp(4).toFloat()
            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = bg(bubbleColor, 15).apply {
                    if (!service) cornerRadii = floatArrayOf(corner, corner, corner, corner,
                        if (out) small else corner, if (out) small else corner,
                        if (out) corner else small, if (out) corner else small)
                }
                setPadding(dp(10), dp(5), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = if (service) Gravity.CENTER_HORIZONTAL else if (out) Gravity.START else Gravity.END
                    setMargins(dp(10), dp(2), dp(10), dp(2))
                }
            }
            if (group && !out && !service) bubble.addView(tv(m.optString("from"), 13f, TEAL, true).apply { maxWidth = width; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, bubbleText())
            if (m.optLong("reply_to") != 0L) bubble.addView(tv(byId[m.optLong("reply_to")]?.optString("text")?.take(100)
                ?: "תגובה להודעה", 13f, TEAL).apply {
                maxWidth = width; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                background = bg(color("#190E76A8", "#1A9BD7F7"), 6)
                setPadding(dp(7), dp(2), dp(7), dp(3))
            }, bubbleText())
            bubble.addView(tv(m.optString("text"), if (service) 13f else 16f).apply {
                maxWidth = width; textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            }, bubbleText())
            m.optJSONObject("media")?.let { media ->
                val photo = media.optBoolean("photo")
                val label = if (photo) "פתיחת תמונה" else "פתיחת מסמך"
                bubble.addView(btn(label, false) {
                    if (photo) openMedia(bot, chat, m, media)
                    else menu("להוריד ולפתוח את המסמך ביישום חיצוני? היישום יקבל גישה לקובץ.",
                        listOf("הורדה ופתיחה" to { openMedia(bot, chat, m, media) }))
                }.apply { contentDescription = "$label · ${m.optString("from")} · ${fmtDate(sec)}" })
            }
            if (!service) bubble.addView(tv(msgClock(sec) + if (out) "  ✓" else "", 11f, MUTED).apply {
                textDirection = View.TEXT_DIRECTION_LTR
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.START
                }
            })
            if (m.optLong("id") > 0) {
                bubble.isFocusable = true
                bubble.setOnLongClickListener { messageActions(bot, chat, m); true }
                bubble.setOnKeyListener { _, key, event ->
                    if (key == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_UP)
                        bubble.performLongClick() else false
                }
            }
            if (m.optLong("id") == focusId) {
                match = bubble
                bubble.isActivated = true
                (bubble.background as GradientDrawable).setStroke(dp(2), TEAL)
            }
            content.addView(bubble)
        }
        scroll.post {
            val target = match
            if (target != null && scrollToEnd) {
                scroll.scrollTo(0, (target.top - dp(16)).coerceAtLeast(0))
                target.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
            } else {
                if (focusId != null && target == null && scrollToEnd) toast("ההודעה כבר אינה שמורה במכשיר")
                scroll.scrollTo(0, if (scrollToEnd || (focusId == null && nearEnd)) content.height else previousY)
            }
        }
    }
    private fun openMedia(bot: JSONObject, chat: JSONObject, message: JSONObject, media: JSONObject) {
        val owner = draft
        val photo = media.optBoolean("photo")
        val botId = bot.getLong("id")
        val chatId = chat.getLong("id")
        fun available() = store.isCurrent(bot) && store.messages(botId, chatId).any {
            it.optLong("id") == message.optLong("id") &&
                it.optJSONObject("media")?.optString("file_id") == media.optString("file_id")
        }
        bgTask {
            if (!available()) throw ApiException("הקובץ כבר אינו זמין בהיסטוריה המקומית")
            val file = app.mediaCache.fetch(botId, api(bot), media)
            val bitmap = if (photo) try {
                val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(file.path, options)
                if (options.outWidth <= 0 || options.outHeight <= 0) throw ApiException("תמונה לא תקינה")
                options.inJustDecodeBounds = false
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 1600)
                    options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
                android.graphics.BitmapFactory.decodeFile(file.path, options) ?: throw ApiException("לא ניתן לפתוח את התמונה")
            } finally { file.delete() } else null
            if (!available()) { file.delete(); return@bgTask null }
            val handler = Handler(Looper.getMainLooper())
            if (!photo) handler.postDelayed({ file.delete() }, MEDIA_TTL)
            post {
                if (owner !== draft || !store.isCurrent(bot)) { file.delete(); return@post }
                if (bitmap != null) {
                    val view = ImageView(this).apply {
                        adjustViewBounds = true
                        contentDescription = message.optString("text")
                        setImageBitmap(bitmap)
                    }
                    val dialog = AlertDialog.Builder(this).setView(view).setPositiveButton("סגירה", null).create()
                    dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    dialog.show()
                } else try {
                    val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.incoming", file)
                    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, media.getString("mime"))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(Intent.createChooser(intent, "פתיחת מסמך"))
                } catch (_: Exception) {
                    file.delete()
                    toast("לא נמצא יישום מתאים לפתיחת המסמך")
                }
            }
            null
        }
    }

    private fun chooseTopic(bot: JSONObject, chat: JSONObject, select: (Long, String) -> Unit) {
        val labels = topicLabels(store.messages(bot.getLong("id"), chat.getLong("id")))
        menu("נושאים מהודעות שנשמרו במכשיר", labels.map { (id, label) -> label to { select(id, label) } })
    }

    private fun showChat(bot: JSONObject, chat: JSONObject, keepScroll: Boolean = false,
                         threadId: Long = 0, fromSearch: LocalSearchView? = null) {
        val sameChat = currentBot?.optLong("id") == bot.optLong("id") && currentChat?.optLong("id") == chat.optLong("id")
        if (keepScroll && sameChat) { root?.let { renderMessages(bot, chat, it, false) }; return }
        if (!sameChat) {
            draft = Composer(bot.getString("credential_revision"), chat.getLong("id"),
                if (chat.isForum()) threadId else 0)
            localSearchView = null
        }
        if (fromSearch != null) {
            localSearchView = fromSearch
            accessByChat.remove(accessKey(bot, chat))
        }
        currentBot = bot; currentChat = chat
        val content = screen(chatTitle(chat), back = { showChats(bot) },
            actions = listOf("רקע הצ'אט" to { if (!savingWallpaper) showWallpaperPicker(wallpaperChat(bot, chat)) },
                "פעולות צ'אט" to { chatActions(bot, chat) }), isChat = true,
            subtitle = chatKindLabel(chat), avatarId = chat.optLong("id"), onIdentity = { chatInfo(bot, chat) })
        refreshChatWallpaper(wallpaperChat(bot, chat))
        renderMessages(bot, chat, content, true)
        // compose bar appended to outer layout
        val outer = content.parent.parent as LinearLayout
        if (chat.isForum()) {
            val labels = topicLabels(store.messages(bot.getLong("id"), chat.getLong("id")))
            val label = labels[draft.threadId] ?: "נושא ‎#${draft.threadId}"
            val topics = btn("בחירת נושא · $label", false) {
                chooseTopic(bot, chat) { id, _ ->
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
            topics.layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT
            outer.addView(topics, 1)
        }
        showingContext = draft.reply != null || draft.edit != null
        if (showingContext) outer.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(SURFACE)
            addView(tv(if (draft.edit != null) "עריכת הודעה" else "תגובה: ${draft.reply?.optString("text")?.take(60)}", 13f, TEAL, true).apply {
                setPaddingRelative(dp(16), 0, dp(6), 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(iconButton("close", "בטל תשובה או עריכה", MUTED) { draft.reply = null; draft.edit = null; showChat(bot, chat) })
        })
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE); setPadding(dp(4), dp(4), dp(4), dp(5))
        }
        val textIn = input("כתוב הודעה…", multi = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            minLines = 1; maxLines = 5
            val owner = draft
            val edit = owner.edit
            setText(if (edit == null) owner.text else owner.editText)
            setSelection(length())
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(value: android.text.Editable?) {
                    if (edit == null) owner.text = value.toString() else owner.editText = value.toString()
                }
            })
        }
        activeInput = textIn
        val attach = iconButton("attach", "צרף או בחר אפשרות שליחה", MUTED) {
            withAccess(bot, chat) { attachMenu(bot, chat, textIn, it) }
        }
        val send = iconButton("send", if (draft.edit == null) "שלח" else "שמור עריכה", TEAL) { sendText(bot, chat, textIn) }
        val notice = tv("", 14f, MUTED).apply { setPaddingRelative(dp(12), dp(12), dp(8), dp(12)) }
        val retry = btn("רענן", false) { loadComposerAccess(bot, chat, manual = true) }
        bar.addView(attach); bar.addView(textIn); bar.addView(send)
        bar.addView(notice, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(retry)
        outer.addView(bar)
        activeComposer = { access ->
            val canText = access.canSend(SendKind.TEXT)
            val anySend = SendKind.entries.any { it !in setOf(SendKind.REACTION, SendKind.VIDEO_NOTE) && access.canSend(it) }
            textIn.isEnabled = canText
            textIn.visibility = if (canText) View.VISIBLE else View.GONE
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
        loadComposerAccess(bot, chat)
    }

    private fun sendText(bot: JSONObject, chat: JSONObject, textIn: EditText, extra: JSONObject? = null) {
        val text = textIn.text.toString()
        if (text.isBlank() && extra == null) return
        val owner = draft
        if (owner.sending || textIn !== activeInput) return
        val edit = owner.edit
        val reply = owner.reply
        val params = if (edit == null) owner.parameters() else JSONObject()
            .put("chat_id", owner.chatId).put("message_id", edit.getLong("id"))
        params.put("text", text)
        owner.parseMode?.let { params.put("parse_mode", it) }
        extra?.keys()?.forEach { params.put(it, extra.opt(it)) }
        owner.sending = true
        bgTask {
            var sent = false
            try {
                val access = requireSend(bot, chat, SendKind.TEXT)
                if (access.kind == ChatKind.CHANNEL && extra?.optJSONObject("reply_markup")?.has("keyboard") == true)
                    throw ApiException("ערוצים אינם תומכים במקלדת תשובה")
                val method = if (edit == null) "sendMessage" else "editMessageText"
                val res = api(bot).callObj(method, params)
                sent = true
                updates.saveMessage(bot, res, outgoing = true, sentThread = owner.threadId)
            } finally {
                // Use the application dispatcher so a rotation cannot leave a draft permanently busy.
                app.finishSend(owner, sent, text, edit, reply)
            }
            null
        }
    }

    override fun onSent(owner: Composer) {
        if (draft !== owner || isFinishing || isDestroyed) return
        val bot = currentBot ?: return
        val chat = currentChat ?: return
        if (owner.edit == null && owner.reply == null) {
            if (showingContext) showChat(bot, chat)
            else if (owner.text.isEmpty()) activeInput?.text?.clear()
        }
    }

    private var showingContext = false

    private fun attachMenu(bot: JSONObject, chat: JSONObject, textIn: EditText, access: ChatAccess) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        fun add(kind: SendKind, label: String, run: () -> Unit) {
            if (access.canSend(kind)) items.add(label to run)
        }
        add(SendKind.PHOTO, "תמונה") { pickFile("sendPhoto", "image/*") }
        add(SendKind.DOCUMENT, "קובץ") { pickFile("sendDocument", "*/*") }
        add(SendKind.VIDEO, "וידאו") { pickFile("sendVideo", "video/*") }
        add(SendKind.AUDIO, "אודיו") { pickFile("sendAudio", "audio/*") }
        add(SendKind.VOICE, "הודעה קולית") { pickFile("sendVoice", "audio/*") }
        add(SendKind.OTHER, "GIF") { pickFile("sendAnimation", "image/gif") }
        add(SendKind.OTHER, "מדבקה לפי file_id") { stickerDialog(bot, chat) }
        add(SendKind.POLL, "סקר") { pollDialog(bot, chat) }
        add(SendKind.OTHER, "קובייה / משחק") { diceMenu(bot, chat) }
        add(SendKind.TEXT, "מיקום") { locationDialog(bot, chat) }
        add(SendKind.TEXT, "איש קשר") { contactDialog(bot, chat) }
        add(SendKind.TEXT, "כפתורי Inline להודעה") { inlineDialog(bot, chat, textIn) }
        if (access.kind != ChatKind.CHANNEL) add(SendKind.TEXT, "מקלדת תשובה") { replyKeyboardDialog(bot, chat, textIn) }
        add(SendKind.TEXT, "עיצוב טקסט: ${draft.parseMode ?: "רגיל"}") {
            menu("עיצוב טקסט", listOf(
                "רגיל" to { draft.parseMode = null; toast("עיצוב רגיל") },
                "HTML" to { draft.parseMode = "HTML"; toast("HTML פעיל") },
                "MarkdownV2" to { draft.parseMode = "MarkdownV2"; toast("MarkdownV2 פעיל") }))
        }
        add(SendKind.TEXT, "שליחה שקטה: ${if (draft.silent) "פעיל" else "כבוי"}") {
            draft.silent = !draft.silent; toast(if (draft.silent) "שליחה שקטה פעילה" else "שליחה שקטה כבויה")
        }
        if (access.kind != ChatKind.CHANNEL) add(SendKind.TEXT, "פעולת צ'אט (מקליד…)") {
            val threadId = draft.threadId
            menu("פעולה", listOf("typing", "upload_photo", "upload_document", "record_voice", "find_location").map { action ->
                action to { bgTask {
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
                    background = bg(if (outgoing) OUT else SURFACE, 13)
                    setPaddingRelative(dp(10), dp(5), dp(10), dp(5))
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
        dialog.show()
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
        private const val GRADIENT_PRESETS = 9
    }

    private fun pickFile(method: String, mime: String) {
        val target = activeWallpaperChat() ?: return
        pendingUpload = Bundle().apply {
            putString("method", method)
            putLong("bot", target.botId)
            putLong("chat", target.chatId)
            putLong("thread", draft.threadId)
            putString("revision", currentBot?.optString("credential_revision"))
            putBoolean("silent", draft.silent)
            putLong("reply", draft.reply?.optLong("id") ?: 0)
        }
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = mime; addCategory(Intent.CATEGORY_OPENABLE)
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
        if (uri.scheme != "content" || pending.getLong("bot") != bot.optLong("id") ||
            pending.getLong("chat") != chat.optLong("id") || pending.getLong("thread") != draft.threadId ||
            pending.getString("revision") != bot.optString("credential_revision")) {
            toast("הקובץ לא נשלח. יש לבחור אותו שוב בצ'אט המתאים.")
            return
        }
        val owner = draft
        val reply = owner.reply?.takeIf { it.optLong("id") == pending.getLong("reply") }
        val method = pending.getString("method") ?: return
        val field = when (method) {
            "sendPhoto" -> "photo"; "sendVideo" -> "video"; "sendAudio" -> "audio"
            "sendVoice" -> "voice"; "sendAnimation" -> "animation"; else -> "document"
        }
        bgTask {
            requireSend(bot, chat, when (method) {
                "sendPhoto" -> SendKind.PHOTO; "sendVideo" -> SendKind.VIDEO; "sendAudio" -> SendKind.AUDIO
                "sendVoice" -> SendKind.VOICE; "sendAnimation" -> SendKind.OTHER; else -> SendKind.DOCUMENT
            })
            var name = "file"
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            contentResolver.query(uri, columns, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (i >= 0) name = c.getString(i) ?: name
                    val size = c.getColumnIndex(OpenableColumns.SIZE)
                    if (size >= 0 && !c.isNull(size) && c.getLong(size) > uploadLimit(method))
                        throw ApiException("הקובץ גדול מהמותר (${uploadLimit(method) / 1048576} MB)")
                }
            }
            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
            val extra = messageParameters(chat.getLong("id"), pending.getBoolean("silent"), pending.getLong("reply")).withThread(owner.threadId)
            val res = contentResolver.openInputStream(uri)?.use {
                api(bot).upload(method, field, name, mime, it, extra)
            } ?: throw ApiException("לא ניתן לקרוא את הקובץ")
            updates.saveMessage(bot, res, outgoing = true, sentThread = owner.threadId)
            app.finishAttachment(owner, reply)
            "נשלח ✅"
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
            if (access.canSend(SendKind.TEXT)) items.add("תגובה" to { draft.reply = m; draft.edit = null; showChat(bot, chat) })
            val canEdit = m.optBoolean("outgoing") && m.optString("raw_text").isNotEmpty() && access.canSend(SendKind.TEXT)
            if (canEdit) items.add("עריכה" to { draft.edit = m; draft.editText = m.optString("raw_text"); draft.reply = null; showChat(bot, chat) })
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
                items.add("ריאקציה" to {
                    menu("ריאקציה", reactions.map { e -> e to { bgTask {
                        val fresh = requireSend(bot, chat, SendKind.REACTION)
                        if (fresh.allowedReactions?.contains(e) == false) throw ApiException("הריאקציה אינה זמינה בצ'אט")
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
                    if (!canDelete(accessNow(bot, chat), m)) throw ApiException("אי אפשר למחוק את ההודעה")
                    api(bot).callBool("deleteMessage", params())
                    store.deleteMessage(bot, cid, id)
                    post {
                        if (activeWallpaperChat() == wallpaperChat(bot, chat)) {
                            if (draft.reply?.optLong("id") == id || draft.edit?.optLong("id") == id) {
                                draft.reply = null
                                draft.edit = null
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
            sb.append("${chatTitle(full)}\nסוג: ${full.optString("type")}\nמזהה: ${full.optLong("id")}\n")
            if (full.optString("username").isNotEmpty()) sb.append("@${full.optString("username")}\n")
            if (full.optString("description").isNotEmpty()) sb.append("תיאור: ${full.optString("description")}\n")
            if (full.optString("bio").isNotEmpty()) sb.append("ביו: ${full.optString("bio")}\n")
            try { sb.append("חברים: ${api.call("getChatMemberCount", JSONObject().put("chat_id", chat.optLong("id")))}\n") } catch (_: Exception) {}
            try {
                val admins = api.callArr("getChatAdministrators", JSONObject().put("chat_id", chat.optLong("id")))
                sb.append("מנהלים:\n")
                for (i in 0 until admins.length()) {
                    val a = admins.optJSONObject(i) ?: continue
                    sb.append("• ${userName(a.optJSONObject("user"))} (${a.optString("status")})\n")
                }
            } catch (_: Exception) {}
            post {
                if (currentBot !== bot || !store.isCurrent(bot) || (currentChat != null && currentChat !== chat)) return@post
                AlertDialog.Builder(this).setTitle("מידע על הצ'אט").setMessage(sb.toString())
                    .setPositiveButton("סגור", null).show()
            }
            null
        }
    }

    private fun chatActions(bot: JSONObject, chat: JSONObject) = withAccess(bot, chat) { access ->
        val cid = chat.optLong("id")
        fun params() = JSONObject().put("chat_id", cid)
        val items = mutableListOf<Pair<String, () -> Unit>>("מידע" to { chatInfo(bot, chat) })
        fun add(op: ChatOp, label: String, run: () -> Unit) {
            if (access.allows(op)) items.add(label to run)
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
                    dialog.show()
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
            bgTask { wallpapers.setChat(wallpaperChat(bot, chat), null, null); null }
            showChats(bot)
        })
        menu("פעולות צ'אט: ${chatTitle(chat)}", items)
    }

    private fun restrictDialog(bot: JSONObject, chat: JSONObject, access: ChatAccess, mute: Boolean) {
        val uid = input("מזהה משתמש (user_id)", type = InputType.TYPE_CLASS_NUMBER)
        dialog(if (mute) "השתקה / שחרור" else "חסימה / שחרור", form(uid), "המשך") {
            val id = uid.text.toString().toLongOrNull()?.takeIf { it > 0 } ?: throw ApiException("נדרש מזהה משתמש חיובי")
            fun run(release: Boolean) = bgTask {
                val op = if (mute) ChatOp.RESTRICT else if (release) ChatOp.UNBAN else ChatOp.BAN
                requireOp(bot, chat, op)
                val params = JSONObject().put("chat_id", chat.optLong("id")).put("user_id", id)
                if (mute) {
                    val permissions = JSONObject()
                    val sendFields = SendKind.entries.map { it.permission } +
                        listOf("can_add_web_page_previews")
                    val other = listOf("can_edit_tag", "can_change_info", "can_invite_users", "can_pin_messages", "can_manage_topics")
                    val client = api(bot)
                    // Preserve non-messaging rights while muting. Sending all true on release resets the override.
                    val existing = if (release) null else client.callObj("getChatMember", params)
                    val full = if (release) null else client.callObj("getChat", JSONObject().put("chat_id", chat.optLong("id")))
                    val baseline = if (existing?.optString("status") == "restricted") existing else full?.optJSONObject("permissions")
                    sendFields.forEach { permissions.put(it, release) }
                    other.forEach { permissions.put(it, release || baseline?.optBoolean(it) == true) }
                    client.callBool("restrictChatMember", params.put("permissions", permissions).put("use_independent_chat_permissions", true))
                } else api(bot).callBool(if (release) "unbanChatMember" else "banChatMember",
                    if (release) params.put("only_if_banned", true) else params)
                if (release) "שוחרר" else "בוצע"
            }
            val items = mutableListOf<Pair<String, () -> Unit>>((if (mute) "השתק" else "חסום") to { run(false) })
            if (mute) items.add("אפס הגבלות אישיות לברירת המחדל" to {
                menu("לאפס את כל ההגבלות האישיות של המשתמש?", listOf("כן, אפס" to { run(true) }))
            }) else if (access.allows(ChatOp.UNBAN)) items.add("שחרר חסימה" to { run(true) })
            menu("מה לעשות?", items)
        }
    }

    private fun promotionRights(kind: ChatKind) = listOf(
        "can_manage_chat" to "ניהול הצ'אט", "can_delete_messages" to "מחיקת הודעות",
        "can_manage_video_chats" to "ניהול שיחות וידאו", "can_restrict_members" to "חסימה והגבלה",
        "can_promote_members" to "קידום מנהלים", "can_change_info" to "שינוי מידע", "can_invite_users" to "הזמנת משתמשים",
        "can_post_stories" to "פרסום סטוריז", "can_edit_stories" to "עריכת סטוריז", "can_delete_stories" to "מחיקת סטוריז"
    ) + if (kind == ChatKind.CHANNEL) listOf("can_post_messages" to "פרסום בערוץ", "can_edit_messages" to "עריכה והצמדה",
        "can_manage_direct_messages" to "ניהול הודעות ישירות") else listOf("can_pin_messages" to "הצמדת הודעות",
        "can_manage_topics" to "ניהול נושאים", "can_manage_tags" to "ניהול תגיות")

    private fun promoteDialog(bot: JSONObject, chat: JSONObject) {
        val uid = input("מזהה משתמש", type = InputType.TYPE_CLASS_NUMBER)
        dialog("ניהול מנהל", form(uid), "המשך") {
            val id = uid.text.toString().toLongOrNull()?.takeIf { it > 0 } ?: throw ApiException("נדרש מזהה משתמש חיובי")
            val target = root
            bgTask {
                val access = requireOp(bot, chat, ChatOp.PROMOTE)
                fun params() = JSONObject().put("chat_id", chat.optLong("id")).put("user_id", id)
                val member = api(bot).callObj("getChatMember", params())
                val status = member.optString("status")
                if (status == "creator" || status == "administrator" && !member.optBoolean("can_be_edited"))
                    throw ApiException("הבוט אינו יכול לערוך את ההרשאות של המשתמש הזה")
                val all = promotionRights(access.kind)
                fun save(selected: Set<String>): String {
                    val fresh = requireOp(bot, chat, ChatOp.PROMOTE)
                    val activeRights = promotionRights(fresh.kind).map { it.first }.toSet()
                    if (!selected.all { it in activeRights && fresh.hasRight(it) }) throw ApiException("הרשאות הבוט השתנו")
                    val current = api(bot).callObj("getChatMember", params())
                    if (current.optString("status") == "creator" || current.optString("status") == "administrator" && !current.optBoolean("can_be_edited"))
                        throw ApiException("המשתמש אינו ניתן לעריכה")
                    if (current.optString("status") != status ||
                        status == "restricted" && !current.optBoolean("is_member"))
                        throw ApiException("מעמד המשתמש השתנה. יש לפתוח את התפריט מחדש.")
                    val payload = params().put("is_anonymous", selected.isNotEmpty() && current.optBoolean("is_anonymous"))
                    activeRights.forEach { key -> payload.put(key, key in selected) }
                    payload.put("can_send_welcome_messages", false)
                    if (!api(bot).callBool("promoteChatMember", payload)) throw ApiException("טלגרם לא אישרה את השינוי")
                    return "נשמר"
                }
                post {
                    if (root !== target) return@post
                    val items = mutableListOf<Pair<String, () -> Unit>>()
                    // Do not silently replace an existing administrator's selected rights.
                    if (status == "member" || status == "restricted" && member.optBoolean("is_member")) {
                        val grantable = all.filter { access.hasRight(it.first) }
                        items.add("קדם עם הרשאות נבחרות" to {
                            val checked = BooleanArray(grantable.size)
                            AlertDialog.Builder(this).setTitle("בחר הרשאות")
                                .setMultiChoiceItems(grantable.map { it.second }.toTypedArray(), checked) { _, i, isChecked -> checked[i] = isChecked }
                                .setNegativeButton("ביטול", null).setPositiveButton("קדם") { _, _ ->
                                    val selected = grantable.filterIndexed { i, _ -> checked[i] }.map { it.first }.toSet()
                                    if (selected.isNotEmpty()) bgTask { save(selected) } else toast("לא נבחרו הרשאות")
                                }.show()
                        })
                    }
                    if (status == "administrator") {
                        items.add("הורד מניהול" to { menu("להסיר את הרשאות המנהל?", listOf("כן, הסר" to { bgTask { save(emptySet()) } })) })
                        if (access.kind == ChatKind.SUPERGROUP) items.add("כותרת מנהל מותאמת" to {
                            val title = input("כותרת")
                            dialog("כותרת מנהל", form(title)) {
                                val value = title.text.toString()
                                bgTask {
                                    requireOp(bot, chat, ChatOp.PROMOTE)
                                    val fresh = api(bot).callObj("getChatMember", params())
                                    if (!fresh.optBoolean("can_be_edited")) throw ApiException("המנהל אינו ניתן לעריכה")
                                    api(bot).callBool("setChatAdministratorCustomTitle", params().put("custom_title", value)); "נשמר"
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
                .setPositiveButton("סגור", null).show().window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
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
    private fun sendExtra(bot: JSONObject, chat: JSONObject, kind: SendKind, method: String, fields: JSONObject) {
        val owner = draft
        if (owner.chatId != chat.optLong("id") || owner.revision != bot.optString("credential_revision")) return
        val reply = owner.reply
        val params = owner.parameters()
        fields.keys().forEach { params.put(it, fields.get(it)) }
        bgTask {
            requireSend(bot, chat, kind)
            val res = api(bot).callObj(method, params)
            updates.saveMessage(bot, res, outgoing = true, sentThread = owner.threadId)
            app.finishAttachment(owner, reply)
            null
        }
    }

    private fun pollDialog(bot: JSONObject, chat: JSONObject) {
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
            sendExtra(bot, chat, SendKind.POLL, "sendPoll", params)
        }
    }

    private fun diceMenu(bot: JSONObject, chat: JSONObject) {
        menu("שלח", listOf("🎲", "🎯", "🏀", "⚽", "🎳", "🎰").map { emoji ->
            emoji to { sendExtra(bot, chat, SendKind.OTHER, "sendDice", JSONObject().put("emoji", emoji)) }
        })
    }

    private fun locationDialog(bot: JSONObject, chat: JSONObject) {
        val numeric = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
        val lat = input("קו רוחב, למשל 31.7767", type = numeric)
        val lon = input("קו אורך, למשל 35.2345", type = numeric)
        dialog("שליחת מיקום", form(lat, lon), "שלח") {
            val latitude = coordinate(lat.text.toString(), 90.0) ?: throw ApiException("קו רוחב חייב להיות בין ‎-90 ל־90")
            val longitude = coordinate(lon.text.toString(), 180.0) ?: throw ApiException("קו אורך חייב להיות בין ‎-180 ל־180")
            sendExtra(bot, chat, SendKind.TEXT, "sendLocation", JSONObject()
                .put("latitude", latitude).put("longitude", longitude))
        }
    }

    private fun contactDialog(bot: JSONObject, chat: JSONObject) {
        val phone = input("מספר טלפון", type = InputType.TYPE_CLASS_PHONE)
        val name = input("שם פרטי")
        dialog("שליחת איש קשר", form(phone, name), "שלח") {
            if (phone.text.isBlank() || name.text.isBlank()) throw ApiException("יש להזין שם ומספר טלפון")
            sendExtra(bot, chat, SendKind.TEXT, "sendContact", JSONObject()
                .put("phone_number", phone.text.toString().trim()).put("first_name", name.text.toString().trim()))
        }
    }

    private fun stickerDialog(bot: JSONObject, chat: JSONObject) {
        val fid = input("file_id של מדבקה")
        dialog("שליחת מדבקה", form(fid), "שלח") {
            val id = fid.text.toString().trim()
            if (!id.matches(Regex("[A-Za-z0-9_-]+"))) throw ApiException("יש להזין מזהה מדבקה תקין")
            sendExtra(bot, chat, SendKind.OTHER, "sendSticker", JSONObject().put("sticker", id))
        }
    }

    private fun inlineDialog(bot: JSONObject, chat: JSONObject, textIn: EditText) {
        val spec = input("כפתור בכל שורה: טקסט | קישור או טקסט | callback:נתונים", multi = true)
        dialog("כפתורי Inline", form(spec), "שלח עם ההודעה") {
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
            "ℹ️ מידע על הבוט" to { bgTask {
                val me = api(bot).callObj("getMe")
                post { AlertDialog.Builder(this).setTitle("הבוט")
                    .setMessage("${me.optString("first_name")}\n@${me.optString("username")}\nמזהה: ${me.optLong("id")}\n" +
                        "יכול להצטרף לקבוצות: ${me.optBoolean("can_join_groups")}\n" +
                        "קורא כל הודעות קבוצה: ${me.optBoolean("can_read_all_group_messages")}\n" +
                        "Inline: ${me.optBoolean("supports_inline_queries")}")
                    .setPositiveButton("סגור", null).show() }; null } },
            "✏️ שם הבוט" to { textSetting(bot, "setMyName", "name", "שם חדש") },
            "📝 תיאור הבוט" to { textSetting(bot, "setMyDescription", "description", "תיאור") },
            "📝 תיאור קצר" to { textSetting(bot, "setMyShortDescription", "short_description", "תיאור קצר") },
            "⌨️ פקודות (תפריט /)" to { commandsDialog(bot) },
            "🪝 Webhook: מידע" to { bgTask {
                val info = api(bot).callObj("getWebhookInfo")
                val host = Uri.parse(info.optString("url")).host ?: "לא פעיל"
                val pending = info.optInt("pending_update_count")
                post {
                    if (store.isCurrent(bot)) AlertDialog.Builder(this).setTitle("Webhook")
                        .setMessage("שרת: $host\nעדכונים ממתינים: $pending")
                        .setPositiveButton("סגור", null).show()
                }; null
            } },
            "🪝 Webhook: קביעה" to {
                val url = input("https://…").apply {
                    textDirection = View.TEXT_DIRECTION_LTR
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                }
                dialog("קביעת Webhook תעביר עדכונים לשרת הזה ותפסיק את משיכתם כאן", form(url), "קבע", sensitive = true) {
                    val target = url.text.toString().trim()
                    if (!validWebhook(target)) throw ApiException("יש להזין כתובת HTTPS תקינה ל־Webhook")
                    bgTask {
                        api(bot).callBool("setWebhook", JSONObject().put("url", target))
                        "ה־Webhook נקבע"
                    }
                }
            },
            "🪝 Webhook: מחיקה (חזרה ל־polling)" to {
                menu("למחוק את ה־Webhook ולחדש משיכת עדכונים?", listOf("כן, מחק" to { bgTask {
                    api(bot).callBool("deleteWebhook", JSONObject().put("drop_pending_updates", false))
                    "ה־Webhook נמחק. משיכת העדכונים תתחדש אוטומטית."
                } }))
            },
            "🗑 מחק בוט מהאפליקציה" to {
                menu("למחוק את הבוט, ההודעות והבקשות מהמכשיר?", listOf("כן, מחק מהמכשיר" to { bgTask {
                    val id = bot.getLong("id")
                    store.removeBot(id)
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
