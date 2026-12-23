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

class MainActivity : Activity() {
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
    private var replyTo: JSONObject? = null
    private var editing: JSONObject? = null
    private var parseMode: String? = null
    private var silent = false
    private val polling = mutableSetOf<Pair<Long, String>>()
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
        return ChatAccess(kind, role, keysTrue(self), full.optJSONObject("permissions")?.let(::keysTrue),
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
        val screenBot = currentBot?.optLong("id")
        val screenChat = currentChat?.optLong("id")
        bgTask {
            val access = try { accessNow(bot, chat) } catch (_: Exception) {
                toast("לא ניתן לאמת את הרשאות הבוט. פעולות הדורשות הרשאה לא יוצגו.")
                ChatAccess(ChatKind.UNKNOWN)
            }
            ui.post {
                if (currentBot?.optLong("id") == screenBot && currentChat?.optLong("id") == screenChat) show(access)
            }
            null
        }
    }
    private var pendingUpload: Bundle? = null
    private val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun color(light: String, night: String) = Color.parseColor(if (dark) night else light)
    private val TEAL get() = color("#1686B8", "#69B9F0")
    private val INK get() = color("#17212B", "#F1F5F8")
    private val MUTED get() = color("#576879", "#AABACB")
    private val BG get() = color("#F1F4F6", "#141E2A")
    private val SURFACE get() = color("#FFFFFF", "#202F40")
    private val LINE get() = color("#E6EDF1", "#34495E")
    private val BAR get() = color("#527DA3", "#212F40")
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
    private fun avatar(title: String, id: Long, size: Int = 52) = tv(title.trim().take(1).uppercase().ifEmpty { "•" },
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
        store = Store(this)
        wallpapers = WallpaperStore(this)
        val migrated = store.migrateLegacyTokens()
        val bots = store.bots()
        bots.forEach { startPolling(it) }
        val restoreBot = savedInstanceState?.getLong("active_bot")?.let { id -> bots.find { it.optLong("id") == id } }
        val restoreChat = savedInstanceState?.getLong("active_chat")?.let { id ->
            restoreBot?.let { store.chats(it.optLong("id")).find { chat -> chat.optLong("id") == id } }
        }
        if (restoreBot != null && restoreChat != null) showChat(restoreBot, restoreChat)
        else if (restoreBot != null) showChats(restoreBot) else showBots()
        if (savedInstanceState?.getBoolean("wallpaper_gallery_open") == true) pendingWallpaper = activeWallpaperChat()
        pendingUpload = savedInstanceState?.getBundle("upload")
        if (!migrated) toast("לא ניתן להצפין טוקנים ישנים. הטוקנים לא נמחקו, נסה לפתוח מחדש את האפליקציה.")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        currentBot?.let { outState.putLong("active_bot", it.optLong("id")) }
        currentChat?.let { outState.putLong("active_chat", it.optLong("id")) }
        outState.putBundle("upload", pendingUpload)
        outState.putBoolean("wallpaper_gallery_open", pendingWallpaper != null)
    }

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
        minHeight = dp(42); minimumHeight = dp(42)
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
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f)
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
    private fun toast(msg: String) = ui.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    private fun api(bot: JSONObject): TelegramApi {
        val token = bot.optString("token")
        if (token.isBlank()) throw ApiException("הטוקן לא זמין. חבר את הבוט מחדש דרך מסך הבוטים.")
        return TelegramApi(token)
    }
    private fun bgTask(work: () -> String?) {
        thread {
            try { work()?.let { toast(it) } }
            catch (e: Exception) {
                val message = (e as? ApiException)?.message ?: "הפעולה לא הושלמה"
                toast("שגיאה: $message")
            }
        }
    }
    private fun dialog(title: String, view: View, ok: String = "אישור", onOk: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setView(view)
            .setPositiveButton(ok) { _, _ -> onOk() }.setNegativeButton("ביטול", null).show()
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
    private fun chatTitle(c: JSONObject): String =
        c.optString("title").ifEmpty {
            listOf(c.optString("first_name"), c.optString("last_name")).filter { it.isNotEmpty() }
                .joinToString(" ").ifEmpty { c.optString("username").ifEmpty { "צ'אט ${c.optLong("id")}" } }
        }
    private fun userName(u: JSONObject?): String {
        if (u == null) return ""
        return listOf(u.optString("first_name"), u.optString("last_name")).filter { it.isNotEmpty() }
            .joinToString(" ").ifEmpty { u.optString("username") }
    }

    // ---------- bots screen ----------
    private fun showBots() {
        currentBot = null; currentChat = null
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
        }
        content.addView(tv("טיפ: כדי שצ'אט יופיע, שלח הודעה לבוט או הוסף אותו לקבוצה. אפשר גם להוסיף צ'אט ידנית לפי מזהה או @username.", 13f, MUTED)
            .apply { setPadding(dp(20), dp(12), dp(20), dp(4)) })
    }

    private fun addBotDialog() {
        val tokenIn = input("טוקן מ־BotFather", type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            .apply { textDirection = View.TEXT_DIRECTION_LTR; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO }
        dialog("הוספת בוט", form(tokenIn), "חבר") {
            val token = tokenIn.text.toString().trim()
            if (!token.matches(Regex("[0-9]+:[A-Za-z0-9_-]+"))) {
                toast("הטוקן אינו בפורמט של BotFather"); return@dialog
            }
            bgTask {
                val me = TelegramApi(token).callObj("getMe")
                val bot = try { store.saveBot(me, token) } catch (_: Exception) {
                    throw ApiException("המכשיר לא הצליח לשמור את הטוקן בצורה מוצפנת")
                }
                startPolling(bot)
                ui.post { showBots() }
                "הבוט @${me.optString("username")} חובר ✅"
            }
        }
    }

    // ---------- polling ----------
    private fun startPolling(bot: JSONObject) {
        val botId = bot.optLong("id")
        val revision = bot.optString("credential_revision")
        if (bot.optString("token").isBlank() || revision.isBlank()) return
        val pollKey = botId to revision
        synchronized(polling) { if (!polling.add(pollKey)) return }
        thread {
            val api = api(bot)
            try { while (store.isCurrentCredential(botId, revision)) {
                try {
                    val params = JSONObject()
                        .put("offset", store.offset(botId) + 1)
                        .put("timeout", 25)
                        .put("allowed_updates", JSONArray(listOf(
                            "message", "edited_message", "channel_post", "edited_channel_post",
                            "callback_query", "inline_query", "my_chat_member", "chat_member",
                            "chat_join_request", "poll_answer", "message_reaction")))
                    val updates = api.callArr("getUpdates", params)
                    for (i in 0 until updates.length()) {
                        val u = updates.optJSONObject(i) ?: continue
                        if (!store.isCurrentCredential(botId, revision)) break
                        handleUpdate(bot, u)
                        store.setOffset(botId, u.optLong("update_id"))
                    }
                } catch (e: Exception) {
                    if ((e.message ?: "").contains("webhook", true))
                        toast("⚠️ לבוט @${bot.optString("username")} יש webhook פעיל, אי אפשר למשוך עדכונים. מחק אותו מניהול הבוט.")
                    Thread.sleep(5000)
                }
            } } finally { synchronized(polling) { polling.remove(pollKey) } }
        }
    }

    private fun rememberChat(bot: JSONObject, chat: JSONObject?) {
        if (chat == null || chat.optLong("id") == 0L) return
        val botId = bot.optLong("id")
        val chats = store.chats(botId)
        val idx = chats.indexOfFirst { it.optLong("id") == chat.optLong("id") }
        val merged = if (idx >= 0) chats[idx] else JSONObject()
        chat.keys().forEach { merged.put(it, chat.opt(it)) }
        merged.put("last_seen", System.currentTimeMillis() / 1000)
        if (idx >= 0) chats[idx] = merged else chats.add(merged)
        store.saveChats(botId, chats.sortedByDescending { it.optLong("last_seen") })
    }

    private fun saveMessage(bot: JSONObject, msg: JSONObject, outgoing: Boolean = false, edited: Boolean = false) {
        val chat = msg.optJSONObject("chat") ?: return
        rememberChat(bot, chat)
        val botId = bot.optLong("id"); val chatId = chat.optLong("id")
        val msgs = store.messages(botId, chatId)
        val rec = JSONObject()
            .put("id", msg.optLong("message_id"))
            .put("from", userName(msg.optJSONObject("from")).ifEmpty { chatTitle(chat) })
            .put("from_id", msg.optJSONObject("from")?.optLong("id") ?: 0)
            .put("date", msg.optLong("date"))
            .put("outgoing", outgoing || msg.optJSONObject("from")?.optLong("id") == botId)
            .put("dice", msg.has("dice"))
            .put("send_kind", when {
                msg.has("photo") -> SendKind.PHOTO; msg.has("document") -> SendKind.DOCUMENT
                msg.has("video") || msg.has("video_note") -> SendKind.VIDEO
                msg.has("audio") -> SendKind.AUDIO; msg.has("voice") -> SendKind.VOICE
                msg.has("poll") -> SendKind.POLL
                listOf("animation", "sticker", "game", "dice").any { msg.has(it) } -> SendKind.OTHER
                else -> SendKind.TEXT
            }.name)
            .put("service", serviceFields.any { msg.has(it) })
            .put("protected", msg.optBoolean("has_protected_content"))
            .put("undeletable", listOf("supergroup_chat_created", "channel_chat_created", "forum_topic_created").any { msg.has(it) })
            .put("text", describeMessage(msg))
            .put("raw_text", msg.optString("text"))
            .put("reply_to", msg.optJSONObject("reply_to_message")?.optLong("message_id") ?: 0)
        val idx = msgs.indexOfFirst { it.optLong("id") == rec.optLong("id") && it.optLong("id") != 0L }
        if (idx >= 0) {
            if (msgs[idx].optBoolean("outgoing")) rec.put("outgoing", true)
            msgs[idx] = rec
        } else msgs.add(rec)
        store.saveMessages(botId, chatId, msgs)
        ui.post {
            if (currentBot?.optLong("id") == botId) {
                if (currentChat?.optLong("id") == chatId) showChat(bot, currentChat!!, keepScroll = true)
                else if (currentChat == null) showChats(bot)
            }
        }
        if (edited) { /* already refreshed */ }
    }

    private val serviceFields = setOf("new_chat_members", "left_chat_member", "new_chat_title", "new_chat_photo",
        "delete_chat_photo", "group_chat_created", "supergroup_chat_created", "channel_chat_created",
        "forum_topic_created", "forum_topic_edited", "forum_topic_closed", "forum_topic_reopened",
        "pinned_message", "message_auto_delete_timer_changed", "migrate_to_chat_id", "migrate_from_chat_id")

    private fun describeMessage(m: JSONObject): String {
        val parts = mutableListOf<String>()
        if (m.has("text")) parts.add(m.optString("text"))
        if (m.has("caption")) parts.add(m.optString("caption"))
        val kinds = mapOf(
            "photo" to "🖼 תמונה", "document" to "📎 קובץ: ${m.optJSONObject("document")?.optString("file_name")}",
            "video" to "🎬 וידאו", "voice" to "🎤 הודעה קולית", "audio" to "🎵 אודיו",
            "sticker" to "🏷 מדבקה ${m.optJSONObject("sticker")?.optString("emoji")}",
            "animation" to "🎞 GIF", "video_note" to "⭕ וידאו עגול",
            "location" to "📍 מיקום", "contact" to "👤 איש קשר: ${m.optJSONObject("contact")?.optString("first_name")}",
            "poll" to "📊 סקר: ${m.optJSONObject("poll")?.optString("question")}",
            "dice" to "🎲 ${m.optJSONObject("dice")?.optString("emoji")} יצא ${m.optJSONObject("dice")?.optInt("value")}",
            "new_chat_members" to "➕ הצטרפו לצ'אט", "left_chat_member" to "➖ עזב את הצ'אט",
            "new_chat_title" to "✏️ כותרת חדשה: ${m.optString("new_chat_title")}",
            "pinned_message" to "📌 הודעה הוצמדה", "game" to "🎮 משחק", "venue" to "🏠 מקום",
            "invoice" to "🧾 חשבונית", "successful_payment" to "💳 תשלום בוצע")
        kinds.forEach { (k, label) -> if (m.has(k)) parts.add(label) }
        return parts.filter { it.isNotBlank() }.joinToString("\n").ifEmpty { "(הודעה)" }
    }

    private fun handleUpdate(bot: JSONObject, u: JSONObject) {
        when {
            u.has("message") -> saveMessage(bot, u.optJSONObject("message")!!)
            u.has("edited_message") -> saveMessage(bot, u.optJSONObject("edited_message")!!, edited = true)
            u.has("channel_post") -> saveMessage(bot, u.optJSONObject("channel_post")!!)
            u.has("edited_channel_post") -> saveMessage(bot, u.optJSONObject("edited_channel_post")!!, edited = true)
            u.has("my_chat_member") -> {
                val cm = u.optJSONObject("my_chat_member")!!
                val updatedChat = cm.optJSONObject("chat") ?: return
                if (updatedChat.optString("type") == "private") {
                    val status = cm.optJSONObject("new_chat_member")?.optString("status")
                    updatedChat.put("bot_blocked", status in setOf("left", "kicked"))
                }
                rememberChat(bot, updatedChat)
                ui.post {
                    val key = accessKey(bot, updatedChat)
                    accessByChat.remove(key)
                    if (currentChat?.optLong("id") == key.second && currentBot?.optLong("id") == key.first)
                        loadComposerAccess(bot, updatedChat)
                }
                toast("ℹ️ סטטוס הבוט בצ'אט ${chatTitle(cm.optJSONObject("chat") ?: JSONObject())}: " +
                    (cm.optJSONObject("new_chat_member")?.optString("status") ?: ""))
                ui.post { if (currentBot?.optLong("id") == bot.optLong("id") && currentChat == null) showChats(bot) }
            }
            u.has("callback_query") -> {
                val cq = u.optJSONObject("callback_query")!!
                val msg = cq.optJSONObject("message")
                if (msg != null) {
                    val fake = JSONObject(msg.toString())
                        .put("text", "🔘 ${userName(cq.optJSONObject("from"))} לחץ: ${cq.optString("data")}")
                        .put("message_id", 0)
                    saveMessage(bot, fake)
                }
                // אישור אוטומטי כדי שהכפתור לא יסתובב
                try { api(bot).callBool("answerCallbackQuery", JSONObject().put("callback_query_id", cq.optString("id"))) }
                catch (_: Exception) {}
            }
            u.has("chat_join_request") -> {
                val r = u.optJSONObject("chat_join_request")!!
                val chat = r.optJSONObject("chat") ?: return
                val requester = r.optJSONObject("from") ?: return
                if (chat.optLong("id") == 0L || requester.optLong("id") <= 0) return
                rememberChat(bot, chat)
                val req = JSONObject().put("user_id", requester.optLong("id"))
                    .put("name", userName(requester)).put("username", requester.optString("username"))
                    .put("date", r.optLong("date"))
                store.addJoinRequest(bot.optLong("id"), chat.optLong("id"), req)
                toast("בקשת הצטרפות חדשה לצ'אט ${chatTitle(chat)}")
                ui.post { if (currentChat == null && currentBot?.optLong("id") == bot.optLong("id")) showChats(bot) }
            }
            u.has("inline_query") -> {
                val q = u.optJSONObject("inline_query")!!
                try {
                    val results = JSONArray().put(JSONObject()
                        .put("type", "article").put("id", "1")
                        .put("title", "שליחת הטקסט")
                        .put("input_message_content", JSONObject().put("message_text", q.optString("query").ifEmpty { "שלום!" })))
                    api(bot).callBool("answerInlineQuery", JSONObject()
                        .put("inline_query_id", q.optString("id")).put("results", results).put("cache_time", 0))
                } catch (_: Exception) {}
            }
            u.has("poll_answer") -> {
                val p = u.optJSONObject("poll_answer")!!
                toast("📊 ${userName(p.optJSONObject("user"))} הצביע בסקר")
            }
        }
    }

    // ---------- chats screen ----------
    private fun showChats(bot: JSONObject) {
        currentBot = bot; currentChat = null; replyTo = null; editing = null
        val content = screen(bot.optString("name"), back = { showBots() },
            actions = listOf("＋ הוסף צ'אט" to { addChatDialog(bot) }, "ניהול הבוט" to { botActions(bot) }),
            subtitle = "@${bot.optString("username")}", avatarId = bot.optLong("id"))
        val chats = store.chats(bot.optLong("id"))
        if (chats.isEmpty()) content.addView(card().apply {
            addView(tv("אין צ'אטים עדיין", 18f, INK, true))
            addView(tv("שלח הודעה לבוט @${bot.optString("username")} או הוסף אותו לקבוצה כדי שהצ'אט יופיע כאן. טלגרם שולחת לבוט בקבוצות עדכונים לפי הרשאות הניהול שלו והגדרות הפרטיות.", 14f, MUTED))
        })
        chats.forEach { chat ->
            val msgs = store.messages(bot.optLong("id"), chat.optLong("id"))
            val last = msgs.lastOrNull()
            val preview = last?.optString("text")?.replace('\n', ' ')?.ifBlank { null } ?: chatKindLabel(chat)
            content.addView(listRow(chatTitle(chat), preview, chat.optLong("id"),
                last?.let { msgClock(it.optLong("date")) }, action = { showChat(bot, chat) }, more = { chatActions(bot, chat) }))
        }
    }

    private fun addChatDialog(bot: JSONObject) {
        val idIn = input("מזהה צ'אט או @username")
        dialog("הוספת צ'אט ידנית", form(idIn), "הוסף") {
            val v = idIn.text.toString().trim(); if (v.isEmpty()) return@dialog
            bgTask {
                val chat = api(bot).callObj("getChat", JSONObject().put("chat_id", v))
                rememberChat(bot, chat)
                ui.post { showChats(bot) }
                "הצ'אט ${chatTitle(chat)} נוסף ✅"
            }
        }
    }

    // ---------- chat screen ----------
    private var activeComposer: ((ChatAccess) -> Unit)? = null
    private var accessRequest = 0L
    private fun loadComposerAccess(bot: JSONObject, chat: JSONObject) {
        val key = accessKey(bot, chat)
        val composer = activeComposer
        val request = ++accessRequest
        // Invalidate previously granted composer permissions immediately on a role change.
        if (key !in accessByChat) composer?.invoke(ChatAccess(ChatKind.UNKNOWN))
        thread {
            val access = try { accessNow(bot, chat) } catch (_: Exception) { ChatAccess(ChatKind.UNKNOWN) }
            ui.post {
                if (request == accessRequest && activeComposer === composer && currentChat?.optLong("id") == key.second && currentBot?.optLong("id") == key.first) {
                    accessByChat[key] = access
                    composer?.invoke(access)
                }
            }
        }
    }
    private fun msgClock(sec: Long): String = if (sec <= 0) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(sec * 1000))
    private fun renderMessages(bot: JSONObject, chat: JSONObject, content: LinearLayout, scrollToEnd: Boolean) {
        val scroll = content.parent as ScrollView
        val previousY = scroll.scrollY
        val nearEnd = content.height - scroll.height - previousY <= dp(72)
        content.removeAllViews()
        val msgs = store.messages(bot.optLong("id"), chat.optLong("id"))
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
            if (!service) bubble.addView(tv(msgClock(sec) + if (out) "  ✓" else "", 11f, MUTED).apply {
                textDirection = View.TEXT_DIRECTION_LTR
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.START
                }
            })
            if (m.optLong("id") > 0) bubble.setOnLongClickListener { messageActions(bot, chat, m); true }
            content.addView(bubble)
        }
        scroll.post { if (scrollToEnd || nearEnd) scroll.scrollTo(0, content.height) else scroll.scrollTo(0, previousY) }
    }
    private fun showChat(bot: JSONObject, chat: JSONObject, keepScroll: Boolean = false) {
        val sameChat = currentBot?.optLong("id") == bot.optLong("id") && currentChat?.optLong("id") == chat.optLong("id")
        if (keepScroll && sameChat) { root?.let { renderMessages(bot, chat, it, false) }; return }
        if (!sameChat) { replyTo = null; editing = null }
        currentBot = bot; currentChat = chat
        val content = screen(chatTitle(chat), back = { showChats(bot) },
            actions = listOf("רקע הצ'אט" to { if (!savingWallpaper) showWallpaperPicker(wallpaperChat(bot, chat)) },
                "פעולות צ'אט" to { chatActions(bot, chat) }), isChat = true,
            subtitle = chatKindLabel(chat), avatarId = chat.optLong("id"), onIdentity = { chatInfo(bot, chat) })
        refreshChatWallpaper(wallpaperChat(bot, chat))
        renderMessages(bot, chat, content, true)
        // compose bar appended to outer layout
        val outer = content.parent.parent as LinearLayout
        if (replyTo != null || editing != null) outer.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(SURFACE)
            addView(tv(if (editing != null) "עריכת הודעה" else "תגובה: ${replyTo?.optString("text")?.take(60)}", 13f, TEAL, true).apply {
                setPaddingRelative(dp(16), 0, dp(6), 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(iconButton("close", "בטל תשובה או עריכה", MUTED) { replyTo = null; editing = null; showChat(bot, chat) })
        })
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE); setPadding(dp(4), dp(4), dp(4), dp(5))
        }
        val textIn = input("כתוב הודעה…", multi = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            minLines = 1; maxLines = 5
            if (editing != null) setText(editing!!.optString("raw_text"))
        }
        val attach = iconButton("attach", "צרף או בחר אפשרות שליחה", MUTED) {
            withAccess(bot, chat) { attachMenu(bot, chat, textIn, it) }
        }
        val send = iconButton("send", "שלח", TEAL) { sendText(bot, chat, textIn) }
        val notice = tv("", 14f, MUTED).apply { setPaddingRelative(dp(12), dp(12), dp(8), dp(12)) }
        val retry = btn("רענן", false) { loadComposerAccess(bot, chat) }
        bar.addView(attach); bar.addView(textIn); bar.addView(send)
        bar.addView(notice, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(retry)
        outer.addView(bar)
        activeComposer = { access ->
            val canText = access.canSend(SendKind.TEXT)
            val anySend = SendKind.entries.any { it != SendKind.REACTION && access.canSend(it) }
            textIn.isEnabled = canText
            textIn.visibility = if (canText) View.VISIBLE else View.GONE
            send.visibility = if (canText) View.VISIBLE else View.GONE
            attach.visibility = if (anySend && editing == null) View.VISIBLE else View.GONE
            notice.text = when {
                access.directMessages -> "הודעות ישירות לערוצים אינן נתמכות"
                access.kind == ChatKind.UNKNOWN -> "טרם אומתו הרשאות השליחה"
                anySend -> "שליחת טקסט אינה זמינה"
                else -> "לבוט אין הרשאת שליחה"
            }
            notice.visibility = if (canText) View.GONE else View.VISIBLE
            retry.visibility = if (access.kind == ChatKind.UNKNOWN) View.VISIBLE else View.GONE
        }
        val key = accessKey(bot, chat)
        activeComposer?.invoke(accessByChat[key] ?: ChatAccess(ChatKind.UNKNOWN))
        if (!keepScroll || key !in accessByChat) loadComposerAccess(bot, chat)
    }

    private fun sendText(bot: JSONObject, chat: JSONObject, textIn: EditText, extra: JSONObject? = null) {
        val text = textIn.text.toString()
        if (text.isBlank() && extra == null) return
        val edit = editing
        val reply = replyTo
        val mode = parseMode
        val quiet = silent
        bgTask {
            val api = api(bot)
            if (edit != null) {
                requireSend(bot, chat, SendKind.TEXT)
                val p = JSONObject().put("chat_id", chat.optLong("id"))
                    .put("message_id", edit.optLong("id")).put("text", text)
                mode?.let { p.put("parse_mode", it) }
                val res = api.callObj("editMessageText", p)
                saveMessage(bot, res, outgoing = true)
            } else {
                val access = requireSend(bot, chat, SendKind.TEXT)
                if (access.kind == ChatKind.CHANNEL && extra?.optJSONObject("reply_markup")?.has("keyboard") == true)
                    throw ApiException("ערוצים אינם תומכים במקלדת תשובה")
                val p = JSONObject().put("chat_id", chat.optLong("id")).put("text", text)
                mode?.let { p.put("parse_mode", it) }
                if (quiet) p.put("disable_notification", true)
                reply?.let { p.put("reply_parameters", JSONObject().put("message_id", it.optLong("id"))) }
                extra?.keys()?.forEach { p.put(it, extra.opt(it)) }
                val res = api.callObj("sendMessage", p)
                saveMessage(bot, res, outgoing = true)
            }
            ui.post {
                if (currentBot?.optLong("id") == bot.optLong("id") && currentChat?.optLong("id") == chat.optLong("id")) {
                    if (editing === edit) editing = null
                    if (replyTo === reply) replyTo = null
                    if (textIn.text.toString() == text) textIn.text.clear()
                    if (edit != null || reply != null) showChat(bot, chat)
                    else root?.let { renderMessages(bot, chat, it, true) }
                }
            }
            null
        }
    }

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
        add(SendKind.TEXT, "עיצוב טקסט: ${parseMode ?: "רגיל"}") {
            menu("עיצוב טקסט", listOf(
                "רגיל" to { parseMode = null; toast("עיצוב רגיל") },
                "HTML" to { parseMode = "HTML"; toast("HTML פעיל") },
                "MarkdownV2" to { parseMode = "MarkdownV2"; toast("MarkdownV2 פעיל") }))
        }
        add(SendKind.TEXT, "שליחה שקטה: ${if (silent) "פעיל" else "כבוי"}") {
            silent = !silent; toast(if (silent) "שליחה שקטה פעילה" else "שליחה שקטה כבויה")
        }
        if (access.kind != ChatKind.CHANNEL) add(SendKind.TEXT, "פעולת צ'אט (מקליד…)") {
            menu("פעולה", listOf("typing", "upload_photo", "upload_document", "record_voice", "find_location").map { action ->
                action to { bgTask {
                    if (requireSend(bot, chat, SendKind.TEXT).kind == ChatKind.CHANNEL)
                        throw ApiException("פעולות הקלדה אינן זמינות בערוצים")
                    api(bot).callBool("sendChatAction", JSONObject().put("chat_id", chat.optLong("id")).put("action", action)); null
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
            ui.post {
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
            ui.post {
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
                    layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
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
            putString("revision", currentBot?.optString("credential_revision"))
            putBoolean("silent", silent)
            putLong("reply", replyTo?.optLong("id") ?: 0)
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
                        ui.post {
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
            pending.getLong("chat") != chat.optLong("id") ||
            pending.getString("revision") != bot.optString("credential_revision")) {
            toast("הקובץ לא נשלח. יש לבחור אותו שוב בצ'אט המתאים.")
            return
        }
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
            val extra = JSONObject().put("chat_id", chat.optLong("id"))
            if (pending.getBoolean("silent")) extra.put("disable_notification", true)
            val replyId = pending.getLong("reply")
            if (replyId > 0) extra.put("reply_parameters", JSONObject().put("message_id", replyId))
            val res = contentResolver.openInputStream(uri)?.use {
                api(bot).upload(method, field, name, mime, it, extra)
            } ?: throw ApiException("לא ניתן לקרוא את הקובץ")
            saveMessage(bot, res, outgoing = true)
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
            if (access.canSend(SendKind.TEXT)) items.add("תגובה" to { replyTo = m; editing = null; showChat(bot, chat) })
            val canEdit = m.optBoolean("outgoing") && m.optString("raw_text").isNotEmpty() && access.canSend(SendKind.TEXT)
            if (canEdit) items.add("עריכה" to { editing = m; replyTo = null; showChat(bot, chat) })
            if (access.allows(ChatOp.PIN) && !m.optBoolean("service")) {
                items.add("הצמד" to { bgTask {
                    requireOp(bot, chat, ChatOp.PIN); api(bot).callBool("pinChatMessage", params()); "הוצמד"
                } })
                items.add("הסר הצמדה" to { bgTask {
                    requireOp(bot, chat, ChatOp.PIN); api(bot).callBool("unpinChatMessage", params()); "הוסר"
                } })
            }
            val reactions = listOf("👍", "❤", "🔥", "😂", "😮", "😢", "👎").filter { access.allowedReactions?.contains(it) != false }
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
            if (canDelete(access, m)) items.add("מחק" to { bgTask {
                if (!canDelete(accessNow(bot, chat), m)) throw ApiException("אי אפשר למחוק את ההודעה")
                if (!api(bot).callBool("deleteMessage", params())) throw ApiException("ההודעה לא נמחקה")
                store.saveMessages(bot.optLong("id"), cid, store.messages(bot.optLong("id"), cid).filter { it.optLong("id") != id })
                ui.post { if (currentChat?.optLong("id") == cid) showChat(bot, chat, keepScroll = true) }; "נמחק"
            } })
            if (items.isEmpty()) toast("אין פעולות זמינות להודעה") else menu("פעולות הודעה", items)
        }
    }

    private fun relayMessage(bot: JSONObject, chat: JSONObject, m: JSONObject, copy: Boolean) {
        val kind = m.optString("send_kind").let { name -> SendKind.entries.firstOrNull { it.name == name } } ?: SendKind.TEXT
        val target = root
        bgTask {
            val chats = store.chats(bot.optLong("id")).filter { it.optLong("id") != chat.optLong("id") }
                .filter { try { accessNow(bot, it).canSend(kind) } catch (_: Exception) { false } }
            ui.post {
                if (target !== root) return@post
                if (chats.isEmpty()) { toast("אין צ'אטים זמינים לשליחה"); return@post }
                menu(if (copy) "העתק אל" else "העבר אל", chats.map { c -> chatTitle(c) to { bgTask {
                    requireSend(bot, c, kind)
                    if (accessNow(bot, chat).protectedChat) throw ApiException("לא ניתן לשתף תוכן מוגן")
                    val res = api(bot).callObj(if (copy) "copyMessage" else "forwardMessage", JSONObject()
                        .put("chat_id", c.optLong("id")).put("from_chat_id", chat.optLong("id")).put("message_id", m.optLong("id")))
                    if (!copy) saveMessage(bot, res, outgoing = true)
                    if (copy) "הועתק" else "הועבר"
                } } })
            }
            null
        }
    }

    private fun chatInfo(bot: JSONObject, chat: JSONObject) {
        bgTask {
            val api = api(bot)
            val full = api.callObj("getChat", JSONObject().put("chat_id", chat.optLong("id")))
            rememberChat(bot, full)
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
            ui.post {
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
            dialog(label, form(inp)) { bgTask {
                requireOp(bot, chat, ChatOp.TITLE)
                api(bot).callBool(method, params().put(field, inp.text.toString())); "נשמר"
            } }
        }
        add(ChatOp.TITLE, "שנה כותרת") { setting("כותרת", "setChatTitle", "title") }
        add(ChatOp.TITLE, "שנה תיאור") { setting("תיאור", "setChatDescription", "description") }
        add(ChatOp.INVITE, "צור קישור הזמנה נוסף") { bgTask {
            requireOp(bot, chat, ChatOp.INVITE)
            val link = api(bot).callObj("createChatInviteLink", params()).getString("invite_link")
            ui.post { AlertDialog.Builder(this).setTitle("קישור הזמנה").setMessage(link).setPositiveButton("סגור", null).show() }; null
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
                store.saveMessages(bot.optLong("id"), cid, emptyList()); showChat(bot, chat)
            }))
        })
        add(ChatOp.LEAVE, "עזוב את הצ'אט") {
            menu("הבוט יעזוב את הצ'אט?", listOf("כן, עזוב" to { bgTask {
                requireOp(bot, chat, ChatOp.LEAVE); api(bot).callBool("leaveChat", params())
                ui.post { accessByChat.remove(accessKey(bot, chat)); showChats(bot) }; "הבוט עזב"
            } }))
        }
        items.add("הסר מהרשימה (מקומי)" to {
            store.saveChats(bot.optLong("id"), store.chats(bot.optLong("id")).filter { it.optLong("id") != cid })
            bgTask { wallpapers.setChat(wallpaperChat(bot, chat), null, null); null }
            showChats(bot)
        })
        menu("פעולות צ'אט: ${chatTitle(chat)}", items)
    }

    private fun restrictDialog(bot: JSONObject, chat: JSONObject, access: ChatAccess, mute: Boolean) {
        val uid = input("מזהה משתמש (user_id)", type = InputType.TYPE_CLASS_NUMBER)
        dialog(if (mute) "השתקה / שחרור" else "חסימה / שחרור", form(uid), "המשך") {
            val id = uid.text.toString().toLongOrNull()?.takeIf { it > 0 } ?: return@dialog
            fun run(release: Boolean) = bgTask {
                val op = if (mute) ChatOp.RESTRICT else if (release) ChatOp.UNBAN else ChatOp.BAN
                requireOp(bot, chat, op)
                val params = JSONObject().put("chat_id", chat.optLong("id")).put("user_id", id)
                if (mute) {
                    val permissions = JSONObject()
                    val sendFields = SendKind.entries.map { it.permission } +
                        listOf("can_send_video_notes", "can_add_web_page_previews")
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
            val id = uid.text.toString().toLongOrNull()?.takeIf { it > 0 } ?: return@dialog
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
                    val payload = params().put("is_anonymous", selected.isNotEmpty() && current.optBoolean("is_anonymous"))
                    activeRights.forEach { key -> payload.put(key, key in selected) }
                    payload.put("can_send_welcome_messages", false)
                    if (!api(bot).callBool("promoteChatMember", payload)) throw ApiException("טלגרם לא אישרה את השינוי")
                    return "נשמר"
                }
                ui.post {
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
                            dialog("כותרת מנהל", form(title)) { bgTask {
                                requireOp(bot, chat, ChatOp.PROMOTE)
                                val fresh = api(bot).callObj("getChatMember", params())
                                if (!fresh.optBoolean("can_be_edited")) throw ApiException("המנהל אינו ניתן לעריכה")
                                api(bot).callBool("setChatAdministratorCustomTitle", params().put("custom_title", title.text.toString())); "נשמר"
                            } }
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
                    try { store.removeJoinRequest(botId, chatId, uid, date) } catch (_: Exception) {
                        return@bgTask if (approve) "אושר בטלגרם, אך לא הוסר מהרשימה המקומית" else "נדחה בטלגרם, אך לא הוסר מהרשימה המקומית"
                    }
                    if (approve) "אושר" else "נדחה"
                }
                menu("$display · $identifier", listOf("אשר הצטרפות" to { decide(true) }, "דחה הצטרפות" to { decide(false) },
                    "הסר מהרשימה במכשיר בלבד" to {
                        menu("להסיר בלי לפעול בטלגרם?", listOf("כן, הסר מקומית" to { bgTask {
                            store.removeJoinRequest(botId, chatId, req.optLong("user_id"), req.optLong("date")); "הוסר מקומית"
                        } }))
                    }))
            }
        })
    }

    // ---------- compose extras ----------
    private fun pollDialog(bot: JSONObject, chat: JSONObject) {
        val q = input("שאלת הסקר")
        val opts = input("אפשרויות, אחת בכל שורה", multi = true)
        val anon = CheckBox(this).apply { text = "אנונימי"; isChecked = true }
        val multi = CheckBox(this).apply { text = "בחירה מרובה" }
        val quiz = CheckBox(this).apply { text = "חידון (האפשרות הראשונה נכונה)" }
        dialog("סקר חדש", form(q, opts, anon, multi, quiz), "שלח סקר") {
            val options = opts.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (options.size < 2) { toast("צריך לפחות שתי אפשרויות"); return@dialog }
            bgTask {
                val p = JSONObject().put("chat_id", chat.optLong("id"))
                    .put("question", q.text.toString())
                    .put("options", JSONArray(options.map { JSONObject().put("text", it) }))
                    .put("is_anonymous", anon.isChecked)
                    .put("allows_multiple_answers", multi.isChecked)
                if (quiz.isChecked) p.put("type", "quiz").put("correct_option_ids", JSONArray(listOf(0)))
                requireSend(bot, chat, SendKind.POLL)
                val res = api(bot).callObj("sendPoll", p)
                saveMessage(bot, res, outgoing = true)
                ui.post { showChat(bot, chat) }; null
            }
        }
    }

    private fun diceMenu(bot: JSONObject, chat: JSONObject) {
        menu("שלח", listOf("🎲", "🎯", "🏀", "⚽", "🎳", "🎰").map { e ->
            e to { bgTask {
                requireSend(bot, chat, SendKind.OTHER)
                val res = api(bot).callObj("sendDice", JSONObject()
                    .put("chat_id", chat.optLong("id")).put("emoji", e))
                saveMessage(bot, res, outgoing = true); ui.post { showChat(bot, chat) }; null } }
        })
    }

    private fun locationDialog(bot: JSONObject, chat: JSONObject) {
        val lat = input("קו רוחב, למשל 31.7767", type = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED)
        val lon = input("קו אורך, למשל 35.2345", type = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED)
        dialog("שליחת מיקום", form(lat, lon), "שלח") {
            bgTask {
                requireSend(bot, chat, SendKind.TEXT)
                val res = api(bot).callObj("sendLocation", JSONObject()
                    .put("chat_id", chat.optLong("id"))
                    .put("latitude", lat.text.toString().toDoubleOrNull() ?: 0.0)
                    .put("longitude", lon.text.toString().toDoubleOrNull() ?: 0.0))
                saveMessage(bot, res, outgoing = true); ui.post { showChat(bot, chat) }; null
            }
        }
    }

    private fun contactDialog(bot: JSONObject, chat: JSONObject) {
        val phone = input("מספר טלפון", type = InputType.TYPE_CLASS_PHONE)
        val name = input("שם פרטי")
        dialog("שליחת איש קשר", form(phone, name), "שלח") {
            bgTask {
                requireSend(bot, chat, SendKind.TEXT)
                val res = api(bot).callObj("sendContact", JSONObject()
                    .put("chat_id", chat.optLong("id"))
                    .put("phone_number", phone.text.toString()).put("first_name", name.text.toString()))
                saveMessage(bot, res, outgoing = true); ui.post { showChat(bot, chat) }; null
            }
        }
    }

    private fun stickerDialog(bot: JSONObject, chat: JSONObject) {
        val fid = input("file_id של מדבקה")
        dialog("שליחת מדבקה", form(fid), "שלח") {
            bgTask {
                requireSend(bot, chat, SendKind.OTHER)
                val res = api(bot).callObj("sendSticker", JSONObject()
                    .put("chat_id", chat.optLong("id")).put("sticker", fid.text.toString().trim()))
                saveMessage(bot, res, outgoing = true); ui.post { showChat(bot, chat) }; null
            }
        }
    }

    private fun inlineDialog(bot: JSONObject, chat: JSONObject, textIn: EditText) {
        val spec = input("כפתור בכל שורה: טקסט | קישור או טקסט | callback:נתונים", multi = true)
        dialog("כפתורי Inline", form(spec), "שלח עם ההודעה") {
            val rows = JSONArray()
            spec.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                val parts = line.split("|").map { it.trim() }
                val b = JSONObject().put("text", parts[0])
                val target = parts.getOrNull(1) ?: ""
                if (target.startsWith("callback:")) b.put("callback_data", target.removePrefix("callback:"))
                else if (target.isNotEmpty()) b.put("url", target)
                else b.put("callback_data", parts[0])
                rows.put(JSONArray().put(b))
            }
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
            if (textIn.text.isBlank()) textIn.setText("בחר מהמקלדת:")
            sendText(bot, chat, textIn, JSONObject().put("reply_markup", JSONObject()
                .put("keyboard", rows).put("resize_keyboard", true).put("one_time_keyboard", true)))
        }
    }

    // ---------- bot management ----------
    private fun botActions(bot: JSONObject) {
        menu("ניהול @${bot.optString("username")}", listOf(
            "ℹ️ מידע על הבוט" to { bgTask {
                val me = api(bot).callObj("getMe")
                ui.post { AlertDialog.Builder(this).setTitle("הבוט")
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
                ui.post { AlertDialog.Builder(this).setTitle("Webhook")
                    .setMessage(info.toString(2)).setPositiveButton("סגור", null).show() }; null } },
            "🪝 Webhook: קביעה" to {
                val url = input("https://…")
                dialog("קביעת Webhook (יעצור משיכת עדכונים כאן)", form(url), "קבע") { bgTask {
                    api(bot).callBool("setWebhook", JSONObject().put("url", url.text.toString().trim()))
                    "ה־Webhook נקבע" } }
            },
            "🪝 Webhook: מחיקה (חזרה ל־polling)" to { bgTask {
                api(bot).callBool("deleteWebhook", JSONObject().put("drop_pending_updates", false))
                "נמחק, ה־polling חוזר לעבוד ✅" } },
            "📥 משוך עדכונים ממתינים עכשיו" to { toast("האפליקציה מושכת עדכונים ברקע כל הזמן") },
            "🗑 מחק בוט מהאפליקציה" to {
                store.removeBot(bot.optLong("id"))
                bgTask { wallpapers.clearBot(bot.optLong("id")); null }
                showBots() }
        ))
    }

    private fun textSetting(bot: JSONObject, method: String, field: String, hint: String) {
        val inp = input(hint, multi = true)
        dialog(hint, form(inp), "שמור") { bgTask {
            api(bot).callBool(method, JSONObject().put(field, inp.text.toString())); "נשמר ✅" } }
    }

    private fun commandsDialog(bot: JSONObject) {
        bgTask {
            val current = try { api(bot).callArr("getMyCommands") } catch (_: Exception) { JSONArray() }
            val sb = StringBuilder()
            for (i in 0 until current.length()) {
                val c = current.optJSONObject(i) ?: continue
                sb.append("${c.optString("command")} - ${c.optString("description")}\n")
            }
            ui.post {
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
