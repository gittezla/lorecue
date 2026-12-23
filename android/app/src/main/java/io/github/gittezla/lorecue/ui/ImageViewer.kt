package io.github.gittezla.lorecue.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import io.github.gittezla.lorecue.R

/**
 * An image from the book on the whole screen, for example a map. Two fingers zoom, one finger moves, a double tap
 * switches between whole and enlarged, a tap closes.
 */
// Only created in code, never from a layout file
@SuppressLint("ViewConstructor")
internal class ZoomImageView(context: Context, private val bitmap: Bitmap, private val onTap: () -> Unit) : View(context) {
    private val matrix = Matrix()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /** Zoom beyond "fits the screen", and the centre of the visible part within the image. */
    private var zoom = 1f
    private var centerX = bitmap.width / 2f
    private var centerY = bitmap.height / 2f

    private fun fit(): Float = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)

    private fun place() {
        val scale = fit() * zoom
        // The visible part does not leave the image; an image smaller than the screen is centred
        val halfX = width / 2f / scale
        val halfY = height / 2f / scale
        centerX = if (halfX * 2 >= bitmap.width) bitmap.width / 2f else centerX.coerceIn(halfX, bitmap.width - halfX)
        centerY = if (halfY * 2 >= bitmap.height) bitmap.height / 2f else centerY.coerceIn(halfY, bitmap.height - halfY)
        matrix.reset()
        matrix.postTranslate(-centerX, -centerY)
        matrix.postScale(scale, scale)
        matrix.postTranslate(width / 2f, height / 2f)
        invalidate()
    }

    /** Zooms so that the point under the finger stays where it is. */
    private fun zoomTo(target: Float, x: Float, y: Float) {
        val before = fit() * zoom
        val imageX = centerX + (x - width / 2f) / before
        val imageY = centerY + (y - height / 2f) / before
        zoom = target.coerceIn(1f, MAX_ZOOM)
        val after = fit() * zoom
        centerX = imageX - (x - width / 2f) / after
        centerY = imageY - (y - height / 2f) / after
        place()
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomTo(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            val scale = fit() * zoom
            centerX += distanceX / scale
            centerY += distanceY / scale
            place()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (zoom > 1.2f) 1f else 2.5f, e.x, e.y)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap()
            return true
        }
    })

    init {
        setBackgroundColor(Color.BLACK)
        contentDescription = context.getString(R.string.image_label)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        place()
    }

    override fun onDraw(canvas: Canvas) = canvas.drawBitmap(bitmap, matrix, paint)

    // Gestures only; Back closes the image too
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        if (!pinch.isInProgress) gestures.onTouchEvent(event)
        return true
    }

    companion object {
        const val MAX_ZOOM = 8f

        /** Shows the image on top of the app. */
        fun show(context: Context, bitmap: Bitmap) {
            val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar)
            dialog.setContentView(ZoomImageView(context, bitmap) { dialog.dismiss() })
            dialog.show()
        }
    }
}
