package io.github.gittezla.lorecue.ui

import android.annotation.SuppressLint
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import io.github.gittezla.lorecue.core.ReadBook
import io.github.gittezla.lorecue.core.ReadStyle
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Everything the page breaks depend on. When one of these changes, the pages are worked out again. */
internal data class PageStyle(
    /** Width and height of the text on a page in pixels, without margins. */
    val width: Int,
    val height: Int,
    val fontPx: Float,
    val spacing: Float,
    /** Fonts for text and headings, see [ReaderFonts]. */
    val face: Typeface,
    val headFace: Typeface,
    /** Thicker outline as a share of the text size, 0 without. */
    val stroke: Float,
    val justify: Boolean,
    val hyphens: Boolean,
    val indent: Boolean,
    /** Space after a paragraph; 0 with indents. */
    val gapPx: Int,
    val indentPx: Int,
    val headTopPx: Int,
    val headBottomPx: Int,
    /** Cuts for italic and bold passages. */
    val italic: Typeface = Typeface.create(face, Typeface.ITALIC),
    val bold: Typeface = Typeface.create(face, Typeface.BOLD),
    val boldItalic: Typeface = Typeface.create(face, Typeface.BOLD_ITALIC),
    /** Screen pixels per pixel of an image. Images are as large as on a web page, at most as wide as the text. */
    val density: Float = 1f,
    /** Language of the book, for hyphenation. */
    val locale: Locale = Locale.ENGLISH,
) {
    /** Space above and below an image. */
    val imageGapPx: Int get() = (fontPx * 0.6f).toInt()

    /** The font for a kind from [ReadStyle]. */
    fun faceFor(kind: Int): Typeface = when (kind and 3) {
        ReadStyle.ITALIC -> italic
        ReadStyle.BOLD -> bold
        ReadStyle.ITALIC or ReadStyle.BOLD -> boldItalic
        else -> face
    }

    fun bodyPaint(color: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = fontPx
        typeface = face
        textLocale = locale
        this.color = color
        if (stroke > 0f) {
            style = Paint.Style.FILL_AND_STROKE
            strokeWidth = fontPx * stroke
            strokeJoin = Paint.Join.ROUND
        }
    }

    fun headPaint(color: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = fontPx * 1.25f
        typeface = headFace
        textLocale = locale
        this.color = color
    }
}

/** Sets a passage in another cut of the font. This also affects line breaks, because the letters have other widths. */
internal class FaceSpan(private val face: Typeface) : MetricAffectingSpan() {
    override fun updateDrawState(paint: TextPaint) {
        paint.typeface = face
    }

    override fun updateMeasureState(paint: TextPaint) {
        paint.typeface = face
    }
}

/**
 * Gives every line the same height, whatever the font says about its own. Fonts differ a lot there, and the usual
 * line spacing leaves out the last line of a paragraph.
 */
internal class LinePitch(private val height: Int) : LineHeightSpan {
    override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanStart: Int, lineTop: Int, fm: Paint.FontMetricsInt) {
        val own = fm.descent - fm.ascent
        if (own <= 0) return
        val extra = height - own
        fm.ascent -= extra - extra / 2
        fm.descent += extra / 2
        fm.top = fm.ascent
        fm.bottom = fm.descent
    }
}

/**
 * The text of a book, split into pages. A page starts at a line of a paragraph and ends where the next page starts.
 * Headings start a new page. An image is a paragraph with a single line as high as the image.
 *
 * This is worked out once for the whole book, away from the main thread and on several cores for long books. Only the
 * starts and heights of lines are kept; [PageView] builds the lines of the shown page again with the same [layout].
 * When [alive] returns false because the look has changed again, it stops with a [CancellationException].
 */
internal class ReaderPages(val book: ReadBook, val style: PageStyle, alive: () -> Boolean = { true }) {
    /** Per paragraph the character each line starts at, and at the end the length of the paragraph. */
    private val starts = arrayOfNulls<IntArray>(book.paragraphs)

    /** Per paragraph the top of each line, and at the end the height of the paragraph. */
    private val tops = arrayOfNulls<IntArray>(book.paragraphs)
    private val pageParagraph: IntArray
    private val pageLine: IntArray

    init {
        measure(alive)
        val paragraphs = ArrayList<Int>()
        val lines = ArrayList<Int>()
        paragraphs += 0
        lines += 0
        var y = 0
        var filled = false
        for (p in 0 until book.paragraphs) {
            val count = starts[p]!!.size - 1
            // A heading starts a new page, together with an image right before it (a chapter ornament)
            if (opensBlock(p) && filled && !opensBlock(p - 1)) {
                paragraphs += p
                lines += 0
                y = 0
                filled = false
            }
            y += topSpace(p)
            for (i in 0 until count) {
                val h = tops[p]!![i + 1] - tops[p]!![i]
                if (filled && y + h > style.height) {
                    paragraphs += p
                    lines += i
                    // If the new page starts with the paragraph, its space above goes there too
                    y = if (i == 0) topSpace(p) else 0
                    filled = false
                }
                y += h
                filled = true
            }
            y += bottomSpace(p)
        }
        pageParagraph = paragraphs.toIntArray()
        pageLine = lines.toIntArray()
    }

    /** Breaks every paragraph into lines. Paragraphs do not depend on each other, so several threads share the work. */
    private fun measure(alive: () -> Boolean) {
        val total = book.paragraphs
        val next = AtomicInteger(0)
        val failure = AtomicReference<Throwable>()
        val work = Runnable {
            try {
                val body = style.bodyPaint(0)
                val head = style.headPaint(0)
                while (failure.get() == null && alive()) {
                    val from = next.getAndAdd(CHUNK)
                    if (from >= total) break
                    for (p in from until minOf(from + CHUNK, total)) {
                        if (book.image(p) >= 0) {
                            starts[p] = intArrayOf(0, 0)
                            tops[p] = intArrayOf(0, imageHeight(p))
                            continue
                        }
                        val l = layout(p, styled(p), if (book.isHeading(p)) head else body)
                        val count = l.lineCount
                        starts[p] = IntArray(count + 1) { if (it < count) l.getLineStart(it) else l.text.length }
                        tops[p] = IntArray(count + 1) { l.getLineTop(it) }
                    }
                }
            } catch (e: Throwable) {
                failure.compareAndSet(null, e)
            }
        }
        val helpers = if (total < 4 * CHUNK) 0 else (Runtime.getRuntime().availableProcessors() - 1).coerceIn(0, 3)
        val threads = (1..helpers).map { Thread(work, "lorecue-pages-$it").apply { start() } }
        work.run()
        threads.forEach { it.join() }
        failure.get()?.let { throw it }
        if (!alive()) throw CancellationException()
    }

    val count: Int get() = pageParagraph.size

    private fun opensBlock(paragraph: Int): Boolean = paragraph in 0 until book.paragraphs &&
        (book.isHeading(paragraph) || (book.image(paragraph) >= 0 && paragraph + 1 < book.paragraphs && book.isHeading(paragraph + 1)))

    fun topSpace(paragraph: Int): Int = when {
        book.image(paragraph) >= 0 -> style.imageGapPx
        book.isHeading(paragraph) -> style.headTopPx
        else -> 0
    }

    fun bottomSpace(paragraph: Int): Int = when {
        book.image(paragraph) >= 0 -> style.imageGapPx
        book.isHeading(paragraph) -> style.headBottomPx
        else -> style.gapPx
    }

    /** Width of an image on the page: its own, at most as wide as the text and as high as the page. */
    fun imageWidth(paragraph: Int): Int {
        val image = book.images[book.image(paragraph)]
        val room = (style.height - 2 * style.imageGapPx).coerceAtLeast(1)
        val wide = minOf(style.width.toFloat(), image.width * style.density)
        return minOf(wide, room.toFloat() * image.width / image.height).toInt().coerceAtLeast(1)
    }

    fun imageHeight(paragraph: Int): Int {
        val image = book.images[book.image(paragraph)]
        return (imageWidth(paragraph).toLong() * image.height / image.width).toInt().coerceAtLeast(1)
    }

    /** The text of a paragraph with its italic and bold passages. */
    fun styled(paragraph: Int): CharSequence {
        val text = chars(book, paragraph)
        val marks = book.styles(paragraph) ?: return text
        val shown = SpannableString(text)
        for (i in marks.indices step 3) {
            val to = marks[i + 1].coerceAtMost(text.length)
            if (marks[i] < to) shown.setSpan(FaceSpan(style.faceFor(marks[i + 2])), marks[i], to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return shown
    }

    /** The lines of a paragraph. [text] is [chars], with colours for display. */
    @SuppressLint("WrongConstant") // The same values, but the names lint asks for only exist from Android 10 on
    fun layout(paragraph: Int, text: CharSequence, paint: TextPaint): StaticLayout {
        val heading = book.isHeading(paragraph)
        val spaced = text as? Spannable ?: SpannableString(text)
        spaced.setSpan(LinePitch((paint.textSize * if (heading) HEAD_SPACING else style.spacing).toInt()), 0, spaced.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        val builder = StaticLayout.Builder.obtain(spaced, 0, spaced.length, paint, style.width.coerceAtLeast(1))
            .setIncludePad(false)
            .setAlignment(if (heading) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
        if (!heading && style.justify) {
            builder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD).setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
        }
        builder.setHyphenationFrequency(if (!heading && style.hyphens) Layout.HYPHENATION_FREQUENCY_NORMAL else Layout.HYPHENATION_FREQUENCY_NONE)
        // Indent of the first line, but not right below a heading
        if (!heading && style.indent && paragraph > 0 && !book.isHeading(paragraph - 1) && book.image(paragraph - 1) < 0) {
            builder.setIndents(intArrayOf(style.indentPx, 0), null)
        }
        return builder.build()
    }

    fun lineCount(paragraph: Int): Int = (starts[paragraph]?.size ?: 1) - 1

    fun lineTop(paragraph: Int, line: Int): Int = tops[paragraph]!![line]

    fun startParagraph(page: Int): Int = pageParagraph[page]

    fun startLine(page: Int): Int = pageLine[page]

    /** The paragraph the page ends in, up to but without line [endLine]; one past the last paragraph at the end of the book. */
    fun endParagraph(page: Int): Int = if (page + 1 < count) pageParagraph[page + 1] else book.paragraphs

    fun endLine(page: Int): Int = if (page + 1 < count) pageLine[page + 1] else 0

    /** The page only holds images, no text. */
    fun imageOnly(page: Int): Boolean {
        val last = if (endLine(page) > 0) endParagraph(page) else endParagraph(page) - 1
        return (startParagraph(page)..last).all { book.image(it) >= 0 }
    }

    /** The page a line of a paragraph is on. */
    fun pageAt(paragraph: Int, line: Int): Int {
        var low = 0
        var high = count - 1
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            val before = pageParagraph[mid] < paragraph || (pageParagraph[mid] == paragraph && pageLine[mid] <= line)
            if (before) low = mid else high = mid - 1
        }
        return low
    }

    /** The line of a paragraph that holds a character position. */
    fun lineOf(paragraph: Int, offset: Int): Int {
        val s = starts[paragraph] ?: return 0
        var low = 0
        var high = (s.size - 2).coerceAtLeast(0)
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (s[mid] <= offset) low = mid else high = mid - 1
        }
        return low
    }

    /** The page a sentence starts on. */
    fun pageOf(sentence: Int): Int = pageOfPart(sentence, 0.0)

    /** The page that holds the point [fraction] (0 to 1) of a sentence. A sentence can run over the end of a page. */
    fun pageOfPart(sentence: Int, fraction: Double): Int {
        if (book.paragraphs == 0 || book.sentences.isEmpty()) return 0
        val s = sentence.coerceIn(0, book.sentences.lastIndex)
        val p = book.paragraphOf(s)
        val inside = ((book.sentences[s].length - 1).coerceAtLeast(0) * fraction.coerceIn(0.0, 1.0)).toInt()
        return pageAt(p, lineOf(p, offsetOf(book, p, s) + inside))
    }

    /** The first sentence that starts on a page, or the one that fills it completely. On a page with images only the next sentence after it. */
    fun firstSentence(page: Int): Int {
        if (book.paragraphs == 0 || book.sentences.isEmpty()) return 0
        val p = pageParagraph[page]
        if (book.sentenceCount(p) == 0) return book.firstSentence(p).coerceAtMost(book.sentences.lastIndex)
        val offset = starts[p]!![pageLine[page]]
        val inside = sentenceAt(p, offset)
        if (offsetOf(book, p, inside) >= offset) return inside
        val next = inside + 1
        return if (next < book.sentences.size && pageOf(next) == page) next else inside
    }

    /** The sentence of a paragraph that holds a character position. */
    fun sentenceAt(paragraph: Int, offset: Int): Int {
        val first = book.firstSentence(paragraph)
        val n = book.sentenceCount(paragraph)
        var end = 0
        for (i in 0 until n) {
            end += book.sentences[first + i].length + 1
            if (offset < end) return first + i
        }
        return first + (n - 1).coerceAtLeast(0)
    }

    companion object {
        /** This many paragraphs a thread takes at once. */
        private const val CHUNK = 48

        /** Line spacing of headings that run over several lines. */
        private const val HEAD_SPACING = 1.25f

        /** The text of a paragraph: its sentences with a space between them. */
        fun chars(book: ReadBook, paragraph: Int): String {
            val first = book.firstSentence(paragraph)
            val joined = StringBuilder()
            for (i in 0 until book.sentenceCount(paragraph)) {
                if (i > 0) joined.append(' ')
                joined.append(book.sentences[first + i])
            }
            return joined.toString()
        }

        /** The character position where a sentence starts in its paragraph. */
        fun offsetOf(book: ReadBook, paragraph: Int, sentence: Int): Int {
            var offset = 0
            for (i in book.firstSentence(paragraph) until sentence) offset += book.sentences[i].length + 1
            return offset
        }
    }
}
