/*
 * Focus translation and pan limits adapted from Telegram Android PhotoViewer.java
 * (updateMinMax and onDoubleTap), Copyright Nikolai Kudashov, 2013-2018.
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

internal class ZoomPhoto(context: Context, image: Bitmap, private val state: PhotoZoom,
                         private val update: (Float) -> Unit) : ImageView(context) {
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
            if (!pinch.isInProgress && e2.pointerCount == 1) render(-dx, -dy)
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
        setImageBitmap(image)
        contentDescription = "תמונה. אפשר להגדיל בלחיצה כפולה או בצביטה"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isSaveEnabled = false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    fun zoomTo(value: Float, px: Float = width / 2f, py: Float = height / 2f) {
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
