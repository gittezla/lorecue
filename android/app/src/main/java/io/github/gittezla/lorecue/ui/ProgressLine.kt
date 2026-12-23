package io.github.gittezla.lorecue.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import io.github.gittezla.lorecue.R

/** A thin line that shows how much of a book is done. */
internal class ProgressLine(context: Context) : View(context) {
    /** From 0 to 1. */
    var fraction = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.surface_high) }
    private val done = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.accent) }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(getDefaultSize(0, widthMeasureSpec), context.dp(3))

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, track)
        if (fraction > 0) canvas.drawRoundRect(0f, 0f, (width * fraction).coerceAtLeast(height.toFloat()), height.toFloat(), r, r, done)
    }
}
