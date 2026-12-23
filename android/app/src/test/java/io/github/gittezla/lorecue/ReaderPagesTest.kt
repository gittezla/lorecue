package io.github.gittezla.lorecue

import android.graphics.Typeface
import android.text.Spanned
import io.github.gittezla.lorecue.Texts.Para
import io.github.gittezla.lorecue.core.ReadBook
import io.github.gittezla.lorecue.data.ReadJson
import io.github.gittezla.lorecue.ui.FaceSpan
import io.github.gittezla.lorecue.ui.PageStyle
import io.github.gittezla.lorecue.ui.ReaderPages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CancellationException

/** The pages of the reader. Every line is on exactly one page, no page overflows, chapters start at the top. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderPagesTest {
    private val words = listOf(
        "The street was quiet.", "Only the lamps flickered in their brackets as the two men reached the corner and the older one raised his hand.", "Nobody spoke.",
        "Behind the door something heavy moved, slowly and patiently, and the boards trembled under every one of its steps.",
    )

    private fun prose(p: Int) = (0 until 5).map { words[(p + it) % words.size] }

    private fun book(count: Int = 60): ReadBook = ReadJson.book(Texts.json((0 until count).flatMap { p ->
        listOfNotNull(if (p % 20 == 0) Texts.head("Chapter ${p / 20 + 1}") else null, Para(prose(p)))
    }))

    /** An ornament before every heading, a large image in the text, italic and bold passages and a very tall image. */
    private fun pictureBook(): ReadBook = ReadJson.book(Texts.json(
        (0 until 40).flatMap { p ->
            val s = prose(p)
            val styles = if (p % 2 == 0) """[[0,0,${s[0].length},"i"],[1,0,${s[1].length},"b"]]""" else ""
            listOfNotNull(
                if (p % 20 == 0) Para(emptyList(), image = 0) else null, if (p % 20 == 0) Texts.head("Chapter ${p / 20 + 1}") else null,
                if (p == 3) Para(emptyList(), image = 1) else null, Para(s, styles = styles),
            )
        } + Para(emptyList(), image = 2),
        images = listOf(215 to 225, 800 to 520, 1200 to 4000),
    ))

    private fun style(justify: Boolean, indent: Boolean, hyphens: Boolean = true, stroke: Float = 0f) = PageStyle(
        width = 900, height = 1600, fontPx = 48f, spacing = 1.5f,
        face = Typeface.SERIF, headFace = Typeface.create(Typeface.SERIF, Typeface.BOLD), stroke = stroke,
        justify = justify, hyphens = hyphens, indent = indent,
        gapPx = if (indent) 0 else 26, indentPx = 60, headTopPx = 70, headBottomPx = 36,
    )

    /** Goes through the pages line by line and returns how often each paragraph was seen. */
    private fun walk(book: ReadBook, pages: ReaderPages, style: PageStyle): IntArray {
        val seen = IntArray(book.paragraphs)
        var paragraph = 0
        var line = 0
        for (page in 0 until pages.count) {
            // A page starts where the one before ends
            assertEquals(paragraph, pages.startParagraph(page))
            assertEquals(line, pages.startLine(page))
            var height = 0
            val last = pages.endParagraph(page)
            for (p in paragraph..last.coerceAtMost(book.paragraphs - 1)) {
                val from = if (p == paragraph) line else 0
                val to = if (p == last) pages.endLine(page) else pages.lineCount(p)
                if (from >= to) continue
                if (from == 0) height += pages.topSpace(p)
                height += pages.lineTop(p, to) - pages.lineTop(p, from)
                for (l in from until to) assertEquals(page, pages.pageAt(p, l))
                seen[p]++
            }
            assertTrue("page $page is $height high", height in 1..style.height)
            paragraph = last
            line = pages.endLine(page)
        }
        assertEquals(book.paragraphs, paragraph)
        return seen
    }

    @Test
    fun everyLineIsOnExactlyOnePage() {
        val book = book()
        for (style in listOf(style(justify = true, indent = false), style(justify = false, indent = true), style(justify = true, indent = true, hyphens = false, stroke = 0.03f))) {
            val pages = ReaderPages(book, style)
            assertTrue(pages.count > 5)
            walk(book, pages, style)
        }
    }

    @Test
    fun chaptersStartAtTheTopAndSentencesFindTheirPage() {
        val book = book()
        val pages = ReaderPages(book, style(justify = true, indent = false))
        for (p in (0 until book.paragraphs).filter(book::isHeading)) {
            val page = pages.pageOf(book.firstSentence(p))
            assertEquals(p, pages.startParagraph(page))
            assertEquals(0, pages.startLine(page))
        }
        var before = 0
        for (s in book.sentences.indices) {
            val page = pages.pageOf(s)
            assertTrue(page >= before)
            assertTrue(pages.pageOfPart(s, 1.0) in page..page + 1)
            before = page
        }
        for (page in 0 until pages.count) assertEquals("the position of a page leads back to it", page, pages.pageOf(pages.firstSentence(page)))
    }

    /** Several threads share the work on long books. The result must not depend on that. */
    @Test
    fun longBooksAlwaysHaveTheSamePages() {
        val book = book(600)
        val style = style(justify = true, indent = false)
        val first = ReaderPages(book, style)
        val second = ReaderPages(book, style)
        assertEquals(first.count, second.count)
        for (page in 0 until first.count) {
            assertEquals(first.startParagraph(page), second.startParagraph(page))
            assertEquals(first.startLine(page), second.startLine(page))
        }
        val short = ReaderPages(book(60), style)
        for (p in 0 until 60) assertEquals(short.lineCount(p), first.lineCount(p))
    }

    @Test
    fun imagesFitThePage() {
        val book = pictureBook()
        val style = style(justify = true, indent = false).copy(density = 3f)
        val pages = ReaderPages(book, style)
        val seen = walk(book, pages, style)
        val images = (0 until book.paragraphs).filter { book.image(it) >= 0 }
        assertEquals(4, images.size)
        for (p in images) {
            assertEquals("every image is there once", 1, seen[p])
            val image = book.images[book.image(p)]
            assertTrue(pages.imageWidth(p) in 1..style.width)
            assertTrue(pages.imageHeight(p) in 1..style.height - 2 * style.imageGapPx)
            assertEquals(image.width.toFloat() / image.height, pages.imageWidth(p).toFloat() / pages.imageHeight(p), 0.02f)
        }
        assertTrue("the tall image has a page of its own", pages.imageOnly(pages.count - 1))
        assertFalse(pages.imageOnly(0))
        assertEquals("an ornament keeps its size", 645, pages.imageWidth(0))
        assertEquals("a wide image fills the line", style.width, pages.imageWidth(images.first { book.image(it) == 1 }))
        // Ornament and heading start a page together
        for (p in (1 until book.paragraphs).filter(book::isHeading)) assertEquals(p - 1, pages.startParagraph(pages.pageOf(book.firstSentence(p))))
    }

    @Test
    fun italicAndBoldHaveTheirOwnFaces() {
        val book = pictureBook()
        val pages = ReaderPages(book, style(justify = false, indent = false).copy(italic = Typeface.MONOSPACE, bold = Typeface.create(Typeface.SERIF, Typeface.BOLD)))
        val p = (0 until book.paragraphs).first { book.styles(it) != null }
        val shown = pages.styled(p) as Spanned
        val spans = shown.getSpans(0, shown.length, FaceSpan::class.java)
        assertEquals(2, spans.size)
        assertEquals(0, shown.getSpanStart(spans[0]))
        assertEquals(book.sentences[book.firstSentence(p)].length, shown.getSpanEnd(spans[0]))
        // The width is measured with the other font, so the lines break elsewhere
        val plain = ReaderPages(book, style(justify = false, indent = false).copy(italic = Typeface.SERIF, bold = Typeface.SERIF))
        assertTrue((0 until book.paragraphs).any { pages.lineCount(it) != plain.lineCount(it) })
    }

    @Test
    fun anOutdatedRunStops() {
        assertThrows(CancellationException::class.java) { ReaderPages(book(), style(justify = true, indent = false)) { false } }
    }
}
