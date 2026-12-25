package io.github.gittezla.lorecue.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.view.View
import androidx.core.graphics.withTranslation
import io.github.gittezla.lorecue.core.Lore

/**
 * Shows a page from [ReaderPages]. The spoken sentence is highlighted, bookmarks are a bar in the margin. Turning
 * pages and taps are handled by [ReaderScreen].
 */
internal class PageView(context: Context) : View(context) {
    var pages: ReaderPages? = null
        set(value) {
            field = value
            changed()
        }
    var page = 0
        set(value) {
            field = value
            // Only the lines of the shown page stay, otherwise half the book would pile up while reading
            pages?.let { p ->
                val shown = HashSet<Int>()
                blocks(p) { paragraph, _, _, _ -> shown += paragraph }
                layouts.keys.retainAll(shown)
            }
            invalidate()
        }
    var colors: PageColors = PageColors.of(context, "app")
        set(value) {
            field = value
            changed()
        }

    /** The spoken sentence, -1 without. */
    var active = -1
        set(value) {
            if (field != value) {
                field = value
                changed()
            }
        }

    /** How the spoken sentence is highlighted: fill, colour, line, focus or off. */
    var markStyle = "fill"
        set(value) {
            field = value
            changed()
        }

    /** With "focus" the other text fades, but only while the page follows playback. */
    var dimOthers = false
        set(value) {
            if (field != value) {
                field = value
                changed()
            }
        }
    var bookmarks: Set<Int> = emptySet()
        set(value) {
            field = value
            invalidate()
        }

    /** Returns the image with this number once it is loaded, null until then. Whoever loads it calls [invalidate] afterwards. */
    var imageOf: ((Int) -> Bitmap?)? = null

    /** Margins in pixels. */
    var padX = 0
    var padTop = 0
    var padBottom = 0
    var onResize: (() -> Unit)? = null

    internal val layouts = HashMap<Int, StaticLayout>()
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG)
    private val picture = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val box = RectF()
    private val multiply = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
    private val screen = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    private val inverted = ColorMatrixColorFilter(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f))

    val textWidth: Int get() = width - 2 * padX
    val textHeight: Int get() = height - padTop - padBottom

    private fun changed() {
        layouts.clear()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        onResize?.invoke()
    }

    private fun dimmed(): Boolean = dimOthers && markStyle == "focus" && active >= 0

    /** The text colour, half mixed into the background. */
    private fun faded(): Int {
        fun mix(a: Int, b: Int) = (a * 0.42f + b * 0.58f).toInt()
        return Color.rgb(
            mix(Color.red(colors.text), Color.red(colors.background)),
            mix(Color.green(colors.text), Color.green(colors.background)),
            mix(Color.blue(colors.text), Color.blue(colors.background)),
        )
    }

    private fun layoutFor(pages: ReaderPages, paragraph: Int): StaticLayout = layouts.getOrPut(paragraph) {
        val book = pages.book
        val heading = book.isHeading(paragraph)
        val shown = SpannableString(pages.styled(paragraph))
        if (active >= 0 && markStyle != "off" && book.paragraphOf(active) == paragraph) {
            val from = ReaderPages.offsetOf(book, paragraph, active)
            val to = (from + book.sentences[active].length).coerceAtMost(shown.length)
            fun span(what: Any) = shown.setSpan(what, from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            when (markStyle) {
                "colour" -> span(ForegroundColorSpan(colors.accent))
                "line" -> span(UnderlineSpan())
                "focus" -> span(ForegroundColorSpan(colors.text))
                else -> span(BackgroundColorSpan(colors.mark))
            }
        }
        val color = when {
            dimmed() -> faded()
            else -> colors.text
        }
        pages.layout(paragraph, shown, if (heading) pages.style.headPaint(color) else pages.style.bodyPaint(color))
    }

    /** Goes through the parts of the shown page: paragraph, first line, line after the last one, and top on the screen. */
    private inline fun blocks(pages: ReaderPages, visit: (paragraph: Int, from: Int, to: Int, top: Int) -> Unit) {
        val book = pages.book
        if (book.paragraphs == 0 || page !in 0 until pages.count) return
        val first = pages.startParagraph(page)
        val last = pages.endParagraph(page)
        var y = padTop
        for (p in first..last.coerceAtMost(book.paragraphs - 1)) {
            val from = if (p == first) pages.startLine(page) else 0
            val to = if (p == last) pages.endLine(page) else pages.lineCount(p)
            if (from >= to) continue
            if (from == 0) y += pages.topSpace(p)
            visit(p, from, to, y)
            y += pages.lineTop(p, to) - pages.lineTop(p, from)
            if (to == pages.lineCount(p)) y += pages.bottomSpace(p)
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(colors.background)
        val pages = pages ?: return
        val book = pages.book
        edge.color = colors.accent
        blocks(pages) { p, from, to, top ->
            if (book.image(p) >= 0) {
                drawImage(canvas, pages, p, top)
                return@blocks
            }
            val l = layoutFor(pages, p)
            val upper = pages.lineTop(p, from)
            val lower = pages.lineTop(p, to)
            canvas.withTranslation(padX.toFloat(), (top - upper).toFloat()) {
                clipRect(-padX, upper, width, lower)
                l.draw(this)
            }
            if (bookmarks.isNotEmpty()) {
                val firstSentence = book.firstSentence(p)
                for (i in 0 until book.sentenceCount(p)) {
                    if (firstSentence + i !in bookmarks) continue
                    val line = pages.lineOf(p, ReaderPages.offsetOf(book, p, firstSentence + i))
                    if (line !in from until to) continue
                    val a = top + pages.lineTop(p, line) - upper
                    val b = top + pages.lineTop(p, line + 1) - upper
                    val x = padX * 0.45f
                    canvas.drawRect(x, a + (b - a) * 0.15f, x + padX * 0.14f, b - (b - a) * 0.2f, edge)
                }
            }
        }
    }

    /** Where an image stands on the page: centred, in [box]. */
    private fun place(pages: ReaderPages, paragraph: Int, top: Int) {
        val w = pages.imageWidth(paragraph)
        val left = padX + (pages.style.width - w) / 2f
        box.set(left, top.toFloat(), left + w, (top + pages.imageHeight(paragraph)).toFloat())
    }

    /**
     * Draws an image. On light pages the white of the image takes the colour of the page. On dark pages small images
     * (ornaments, dividers) are inverted, so that no white box shines; large ones stay as they are.
     */
    private fun drawImage(canvas: Canvas, pages: ReaderPages, paragraph: Int, top: Int) {
        place(pages, paragraph, top)
        val index = pages.book.image(paragraph)
        val bitmap = imageOf?.invoke(index)
        if (bitmap == null) {
            frame.color = faded()
            frame.strokeWidth = 2f
            canvas.drawRect(box, frame)
            return
        }
        val image = pages.book.images[index]
        val dark = Color.luminance(colors.background) < 0.35f
        picture.colorFilter = if (dark && image.width < SMALL && image.height < SMALL) inverted else null
        picture.xfermode = when {
            !dark -> multiply
            picture.colorFilter != null -> screen
            else -> null
        }
        picture.alpha = if (dimmed()) 110 else 255
        canvas.drawBitmap(bitmap, null, box, picture)
    }

    /** The number of the image at a point of the page, otherwise null. */
    fun imageAt(x: Float, y: Float): Int? {
        val pages = pages ?: return null
        var hit: Int? = null
        blocks(pages) { p, _, _, top ->
            if (pages.book.image(p) >= 0) {
                place(pages, p, top)
                if (box.contains(x, y)) hit = pages.book.image(p)
            }
        }
        return hit
    }

    /** Paragraph and character position at a point of the page. */
    private fun charAt(x: Float, y: Float): Pair<Int, Int>? {
        val pages = pages ?: return null
        if (pages.book.sentences.isEmpty()) return null
        var hit: Pair<Int, Int>? = null
        blocks(pages) { p, from, to, top ->
            val upper = pages.lineTop(p, from)
            val bottom = top + pages.lineTop(p, to) - upper + pages.bottomSpace(p)
            if (hit == null && y < bottom && pages.book.image(p) < 0) {
                val l = layoutFor(pages, p)
                val line = l.getLineForVertical((y - top + upper).toInt().coerceIn(upper, pages.lineTop(p, to) - 1)).coerceIn(from, to - 1)
                hit = p to l.getOffsetForHorizontal(line, x - padX)
            }
        }
        return hit
    }

    /** The sentence at a point of the page. */
    fun sentenceAt(x: Float, y: Float): Int? = charAt(x, y)?.let { (p, offset) -> pages?.takeIf { it.book.sentenceCount(p) > 0 }?.sentenceAt(p, offset) }

    /** The word at a point of the page, null next to the text. */
    fun wordAt(x: Float, y: Float): String? = charAt(x, y)?.let { (p, offset) ->
        pages?.let { Lore.wordAt(ReaderPages.chars(it.book, p), offset) }
    }

    private companion object {
        /** Images up to this size count as ornaments. */
        const val SMALL = 400
    }
}
