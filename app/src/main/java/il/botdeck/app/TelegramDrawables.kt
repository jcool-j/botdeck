/*
 * Telegram for Android, Copyright Nikolai Kudashov, 2013-2018.
 * GNU GPL v2 or later. BotDeck adaptations under GPL v3, 2026-12-23.
 * Kotlin ports of MessageDrawable.generatePath, BackDrawable (rest pose),
 * AvatarDrawable and ThemeColors. See docs/telegram for sources and changes.
 */
package il.botdeck.app

import android.graphics.*
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import kotlin.math.abs

private val gradients = arrayOf(
    intArrayOf(0xff845e, 0xd45246), intArrayOf(0xfebb5b, 0xf68136),
    intArrayOf(0xb694f9, 0x6c61df), intArrayOf(0x9ad164, 0x46ba43),
    intArrayOf(0x5bcbe3, 0x359ad4), intArrayOf(0x5caffa, 0x408acf),
    intArrayOf(0xff8aac, 0xd95574)
)

internal fun avatarGradient(id: Long) = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
    gradients[abs((id % gradients.size).toInt())].map { it or Color.BLACK }.toIntArray()
).apply { shape = GradientDrawable.OVAL }

internal fun initials(name: String): String {
    val words = name.trim().split(Regex("\\s+"))
    if (words.first().isEmpty()) return "•"
    fun initial(word: String) = word.substring(0, word.offsetByCodePoints(0, 1))
    return (initial(words.first()) + if (words.size > 1) initial(words.last()) else "").uppercase()
}

internal abstract class TelegramShape(ink: Int, private val density: Float) : Drawable() {
    protected val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink }
    protected fun dp(n: Number) = n.toFloat() * density
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Suppress("DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

internal class TelegramBack(ink: Int, density: Float) : TelegramShape(ink, density) {
    override fun getIntrinsicWidth() = dp(24).toInt()
    override fun getIntrinsicHeight() = intrinsicWidth
    override fun draw(canvas: Canvas) {
        val saved = canvas.save()
        canvas.translate(bounds.exactCenterX() + dp(.66), bounds.exactCenterY())
        canvas.scale(-1f, 1f) // Hebrew navigation
        paint.strokeWidth = dp(2)
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(dp(-6.75), 0f, dp(7), 0f, paint)
        canvas.drawLine(dp(-7.25), dp(.25), 0f, dp(-6.5), paint)
        canvas.drawLine(dp(-7.25), dp(-.25), 0f, dp(6.5), paint)
        canvas.restoreToCount(saved)
    }
}

internal class TelegramBubble(
    fill: Int, density: Float, private val outgoing: Boolean, private val topNear: Boolean,
    private val bottomNear: Boolean, private val highlight: Int?
) : TelegramShape(fill, density) {
    private val path = Path()
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = highlight ?: 0x19000000
        style = Paint.Style.STROKE
        strokeWidth = dp(if (highlight == null) 0.6 else 2.0)
    }

    override fun onBoundsChange(bounds: Rect) {
        path.rewind()
        val l = bounds.left + dp(2)
        val t = bounds.top + dp(2)
        val r = bounds.right - dp(8)
        val b = bounds.bottom - dp(2)
        val rad = minOf(dp(16), (b - t) / 2, (r - l) / 2)
        if (rad <= 0f) return
        val small = minOf(dp(6), rad)
        val top = if (topNear) small else rad
        path.moveTo(if (bottomNear) r - small else bounds.right - dp(2.6), b)
        path.lineTo(l + rad, b)
        path.arcTo(l, b - rad * 2, l + rad * 2, b, 90f, 90f, false)
        path.lineTo(l, t + rad)
        path.arcTo(l, t, l + rad * 2, t + rad * 2, 180f, 90f, false)
        path.lineTo(r - top, t)
        path.arcTo(r - top * 2, t, r, t + top * 2, 270f, 90f, false)
        if (bottomNear) {
            path.lineTo(r, b - small)
            path.arcTo(r - small * 2, b - small * 2, r, b, 0f, 90f, false)
        } else {
            path.lineTo(r, b - small - dp(3))
            path.arcTo(r, b - small * 2 - dp(9), r + dp(1) + small * 2, b - dp(1), 180f, -83f, false)
        }
        path.close()
    }

    override fun draw(canvas: Canvas) {
        val saved = canvas.save()
        if (!outgoing) canvas.scale(-1f, 1f, bounds.exactCenterX(), bounds.exactCenterY())
        canvas.drawPath(path, paint)
        canvas.drawPath(path, edge)
        canvas.restoreToCount(saved)
    }
}
