/*
 * Vertical dismissal, focus translation and pan limits adapted from Telegram Android PhotoViewer.java
 * (onTouchEvent, updateMinMax and onDoubleTap), Copyright Nikolai Kudashov, 2013-2018.
 * GPL v2 or later. Kotlin adaptation for BotDeck, see docs/telegram/README.md.
 */
package il.botdeck.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs

internal class PhotoZoom {
    var scale = 1f
        private set
    var x = 0f
        private set
    var y = 0f
        private set

    fun zoom(next: Float, focusX: Float, focusY: Float) {
        val target = next.coerceIn(1f, 3f)
        x = focusX - (focusX - x) * (target / scale)
        y = focusY - (focusY - y) * (target / scale)
        scale = target
    }

    fun move(dx: Float, dy: Float, width: Float, height: Float, fittedW: Float, fittedH: Float) {
        val maxX = ((fittedW * scale - width) / 2).coerceAtLeast(0f)
        val maxY = ((fittedH * scale - height) / 2).coerceAtLeast(0f)
        x = (x + dx).coerceIn(-maxX, maxX)
        y = (y + dy).coerceIn(-maxY, maxY)
    }
}

// PhotoViewer: commit only on release, measured from the point the vertical drag took over.
internal class PhotoDismiss(private val density: Float) {
    private var tracking = false
    private var dragging = false
    private var startX = 0f
    private var startY = 0f
    private var dragY = 0f

    fun start(x: Float, y: Float) {
        startX = x
        startY = y
        tracking = true
        dragging = false
    }

    fun cancel() {
        tracking = false
        dragging = false
    }

    fun move(x: Float, y: Float): Float {
        if (!tracking) return 0f
        val dx = abs(x - startX)
        val dy = abs(y - startY)
        if (dx > dy + 12 * density) cancel()
        else if (!dragging && dy >= 30 * density && dy / 2 > dx) {
            dragging = true
            dragY = y
        }
        return if (dragging) y - dragY else 0f
    }

    fun release(x: Float, y: Float, height: Int): Boolean {
        val distance = y - dragY
        val close = dragging && height > 0 && abs(distance) > height / 6f &&
            distance * (dragY - startY) > 0 && abs(y - startY) / 2 > abs(x - startX)
        cancel()
        return close
    }
}

internal class ZoomPhoto(context: Context, image: Bitmap, private val state: PhotoZoom,
                         private val update: (Float) -> Unit, private val dismiss: () -> Unit) : ImageView(context) {
    private val swipe = PhotoDismiss(resources.displayMetrics.density)
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomTo(state.scale * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    }).apply { isQuickScaleEnabled = false }
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (state.scale == 1f) 3f else 1f, e.x, e.y)
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (state.scale > 1f && !pinch.isInProgress && e2.pointerCount == 1) render(-dx, -dy)
            return true
        }
    }).apply { setIsLongpressEnabled(false) }

    init {
        scaleType = ScaleType.MATRIX
        setImageBitmap(image)
        contentDescription = "תמונה"
        isFocusable = true
        setOnClickListener { zoomTo(if (state.scale == 1f) 3f else 1f) }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isSaveEnabled = false
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isDismissable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, "סגירת התמונה"))
        val action = if (state.scale == 1f) "הגדלת התמונה" else "חזרה לגודל המקורי"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, action))
    }

    override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
        if (action != AccessibilityNodeInfo.ACTION_DISMISS) return super.performAccessibilityAction(action, arguments)
        dismiss()
        return true
    }

    private fun resetDrag(animated: Boolean = false) {
        swipe.cancel()
        animate().cancel()
        if (animated && translationY != 0f && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            animate().translationY(0f).setDuration(180).setInterpolator(
                android.view.animation.PathInterpolator(.23f, 1f, .32f, 1f)).start()
        } else translationY = 0f
    }

    override fun onDetachedFromWindow() {
        resetDrag()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (accessibility?.isTouchExplorationEnabled == true) {
            resetDrag()
            return true
        }
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            resetDrag()
            if (state.scale == 1f) swipe.start(event.rawX, event.rawY)
        }
        // Once multiple pointers are involved, never rearm until a fresh down.
        if (event.pointerCount != 1 || state.scale != 1f) resetDrag()
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        when (action) {
            MotionEvent.ACTION_MOVE -> translationY = swipe.move(event.rawX, event.rawY)
            MotionEvent.ACTION_UP -> {
                if (swipe.release(event.rawX, event.rawY, height)) dismiss() else resetDrag(animated = true)
            }
            MotionEvent.ACTION_CANCEL -> resetDrag(animated = true)
        }
        return true
    }

    fun zoomTo(value: Float, px: Float = width / 2f, py: Float = height / 2f) {
        resetDrag()
        state.zoom(value, px - width / 2, py - height / 2)
        render()
        update(state.scale)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        render()
    }

    private fun render(dx: Float = 0f, dy: Float = 0f) {
        if (width == 0 || height == 0) return
        val w = drawable.intrinsicWidth.toFloat()
        val h = drawable.intrinsicHeight.toFloat()
        val fit = minOf(width / w, height / h)
        state.move(dx, dy, width.toFloat(), height.toFloat(), w * fit, h * fit)
        val scale = fit * state.scale
        imageMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate((width - w * scale) / 2 + state.x, (height - h * scale) / 2 + state.y)
        }
    }
}
