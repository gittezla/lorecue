package io.github.gittezla.lorecue.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import io.github.gittezla.lorecue.R
import kotlin.math.roundToInt

/**
 * A slider with marks, for the pages of a book and for a chapter of the audio. While dragging it reports the value
 * under the finger ([onPreview]); the jump only happens on release ([onCommit]).
 */
internal class BookSlider(context: Context) : View(context) {
    /** The last value, counted from 0. */
    var max = 0
        set(value) {
            if (field == value) return
            field = value.coerceAtLeast(0)
            invalidate()
        }

    /** The shown value. While dragging, the one under the finger counts. */
    var value = 0
        set(value) {
            if (field == value) return
            field = value
            if (!dragging) invalidate()
        }

    /** Where chapters start. */
    var ticks: IntArray = IntArray(0)
        set(value) {
            field = value
            invalidate()
        }

    /** How far a screen reader moves the slider in one step. */
    var step = 1

    var onPreview: ((Int) -> Unit)? = null
    var onCommit: ((Int) -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    var dragging = false
        private set
    private var dragValue = 0

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.surface_high) }
    private val done = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.accent) }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.control_line) }
    private val inset = context.dp(8).toFloat()

    init {
        isFocusable = true
    }

    /** Other colours than those of the theme, for the pages of the reader. */
    fun colors(line: Int, done: Int, tick: Int) {
        this.line.color = line
        this.done.color = done
        this.tick.color = tick
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, widthMeasureSpec), context.dp(TOUCH - 8))

    private fun x(v: Int): Float = inset + (width - 2 * inset) * (if (max > 0) v.coerceIn(0, max).toFloat() / max else 0f)

    private fun valueAt(x: Float): Int =
        if (max <= 0 || width <= 2 * inset) 0 else (((x - inset) / (width - 2 * inset)).coerceIn(0f, 1f) * max).roundToInt()

    override fun onDraw(canvas: Canvas) {
        val y = height / 2f
        val half = context.dp(2).toFloat()
        val at = x(if (dragging) dragValue else value)
        canvas.drawRoundRect(inset, y - half, width - inset, y + half, half, half, line)
        canvas.drawRoundRect(inset, y - half, at, y + half, half, half, done)
        // Many chapters stand close together, so their marks stay thin
        val thin = context.dp(1) / 2f
        for (v in ticks) if (v in 1 until max) canvas.drawRect(x(v) - thin, y + 2 * half, x(v) + thin, y + 4 * half, tick)
        canvas.drawCircle(at, y, context.dp(if (dragging) 10 else 7).toFloat(), done)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || max <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val v = valueAt(event.x)
                if (!dragging || v != dragValue) {
                    dragging = true
                    dragValue = v
                    onPreview?.invoke(v)
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                dragging = false
                value = dragValue
                invalidate()
                performClick()
                onCommit?.invoke(dragValue)
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                invalidate()
                onCancel?.invoke()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun getAccessibilityClassName(): CharSequence = android.widget.SeekBar::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (!isEnabled || max <= 0) return
        @Suppress("DEPRECATION") // The constructor only exists from Android 11 on
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0f, max.toFloat(), value.toFloat())
        if (value > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        if (value < max) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val direction = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (!isEnabled || max <= 0) return false
        val to = (value + direction * step).coerceIn(0, max)
        if (to == value) return false
        value = to
        onCommit?.invoke(to)
        return true
    }
}
