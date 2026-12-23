package io.github.gittezla.lorecue.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.ViewOutlineProvider
import androidx.core.graphics.withTranslation
import io.github.gittezla.lorecue.Lorecue
import io.github.gittezla.lorecue.R
import io.github.gittezla.lorecue.core.Book
import kotlin.math.min

/**
 * The cover of a book in its own proportions, sitting at the bottom of the space it gets. Without a cover it shows
 * title and author on a plain area, so a library without images is still readable.
 */
internal class CoverView(context: Context, private val centred: Boolean = false) : View(context) {
    private var shown: String? = null
    private var bitmap: Bitmap? = null
    private var title = ""
    private var author = ""
    private val picture = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val area = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.surface_high) }
    private val box = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                place()
                outline.setRoundRect(box.left.toInt(), box.top.toInt(), box.right.toInt(), box.bottom.toInt(), context.dp(COVER_CORNER).toFloat())
            }
        }
    }

    fun show(lorecue: Lorecue, book: Book) {
        if (shown == book.id) return
        shown = book.id
        title = book.title
        author = book.author
        set(lorecue.covers.ready(book.id))
        if (bitmap == null) lorecue.covers.load(book.id) { if (shown == book.id && it != null) set(it) }
    }

    private fun set(b: Bitmap?) {
        bitmap = b
        invalidateOutline()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = invalidateOutline()

    private fun place() {
        val w = bitmap?.width ?: 1
        val h = bitmap?.height ?: 1
        val scale = min(width.toFloat() / w, height.toFloat() / h)
        val left = (width - w * scale) / 2
        val top = if (centred) (height - h * scale) / 2 else height - h * scale
        box.set(left, top, left + w * scale, top + h * scale)
    }

    override fun onDraw(canvas: Canvas) {
        place()
        val b = bitmap
        if (b != null) {
            canvas.drawBitmap(b, null, box, picture)
            return
        }
        canvas.drawRect(box, area)
        val inset = box.width() * 0.1f
        val name = lines(title, box.width() * 0.105f, R.color.ink, true, 5)
        canvas.withTranslation(box.left + inset, box.top + inset) { name.draw(this) }
        val by = lines(author, box.width() * 0.075f, R.color.ink_muted, false, 1)
        canvas.withTranslation(box.left + inset, box.bottom - inset - by.height) { by.draw(this) }
    }

    private fun lines(text: String, size: Float, color: Int, serif: Boolean, most: Int): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            this.color = context.getColor(color)
            if (serif) typeface = ReaderFonts.literata(context, 500)
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, (box.width() * 0.8f).toInt().coerceAtLeast(1))
            .setMaxLines(most).setEllipsize(TextUtils.TruncateAt.END).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
    }
}
