/*
 * Adapted 2026-12-23 from Telegram for Android, ChatActivity.processTouchEvent.
 * Copyright Nikolai Kudashov, 2013-2018. GNU GPL v2 or later, here GPL v3.
 * See docs/telegram for the pinned source and differences.
 */
package il.botdeck.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.Drawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import kotlin.math.abs

/** Track the entire cell including reply previews, without intercepting taps or vertical scroll. */
internal class ReplyCell(context: Context) : LinearLayout(context) {
    var binding: BubbleBinding? = null
    var onReply: (() -> Unit)? = null
    private val density = resources.displayMetrics.density
    private val startDistance = resources.displayMetrics.xdpi * .4f / 2.54f
    private var tracking = false
    private var dragging = false
    private var armed = false
    private var x = 0f
    private var y = 0f
    private var indicator: Drawable? = null

    private fun finish(commit: Boolean) {
        indicator?.let { (parent as? ViewGroup)?.overlay?.remove(it) }
        indicator = null
        if (dragging) {
            parent?.requestDisallowInterceptTouchEvent(false)
            if (ValueAnimator.areAnimatorsEnabled()) {
                animate().translationX(0f).setDuration(180).setInterpolator(PathInterpolator(.23f, 1f, .32f, 1f)).start()
            } else translationX = 0f
        }
        val reply = commit && dragging && armed
        dragging = false
        tracking = false
        armed = false
        if (reply) onReply?.invoke()
    }

    override fun onDetachedFromWindow() {
        finish(false)
        super.onDetachedFromWindow()
    }

    override fun performLongClick(): Boolean {
        tracking = false
        return super.performLongClick()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (onReply == null) return super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animate().cancel()
                translationX = 0f
                x = event.rawX
                y = event.rawY
                tracking = true
            }
            MotionEvent.ACTION_MOVE -> if (tracking) {
                val dx = (event.rawX - x).coerceIn(0f, 80 * density)
                val dy = abs(event.rawY - y)
                if (!dragging && dy > startDistance && dy >= dx / 3) tracking = false
                if (!dragging && dx >= startDistance && dx / 3 > dy) {
                    val cancel = MotionEvent.obtain(event)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    parent.requestDisallowInterceptTouchEvent(true)
                    dragging = true
                    indicator = context.getDrawable(R.drawable.tg_menu_reply)?.mutate()?.apply {
                        setTint(0xFF1675B5.toInt())
                        val edge = (28 * density).toInt()
                        val cy = top + height / 2
                        val start = left + (8 * density).toInt()
                        setBounds(start, cy - edge / 2, start + edge, cy + edge / 2)
                        (parent as ViewGroup).overlay.add(this)
                    }
                }
                if (dragging) {
                    translationX = dx
                    val ready = dx >= 50 * density
                    if (ready && !armed) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    armed = ready
                    indicator?.alpha = (255 * (dx / (50 * density)).coerceAtMost(1f)).toInt()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                val consumed = dragging
                finish(event.actionMasked == MotionEvent.ACTION_UP)
                if (consumed) return true
            }
        }
        return super.dispatchTouchEvent(event)
    }
}
