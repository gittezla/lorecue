package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.Texts.Para
import io.github.gittezla.lorecue.Texts.para
import io.github.gittezla.lorecue.core.LocalProgress
import io.github.gittezla.lorecue.core.ReadJump
import io.github.gittezla.lorecue.core.ReadMark
import io.github.gittezla.lorecue.core.ReadState
import io.github.gittezla.lorecue.data.ReadJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The text of a book, which sentence is spoken when, and which position counts. */
class ReadBookTest {
    private val book = Texts.timed()

    @Test
    fun parsesStylesAndImages() {
        val styled = ReadJson.book(Texts.json(
            listOf(
                Para(emptyList(), image = 0),
                Para(listOf("One"), heading = true, styles = """[[0,0,3,"i"]]"""),
                Para(listOf("Master, came the thought.", "It was no word."), styles = """[[0,0,6,"i"],[1,0,99,"bi"],[0,5,5,"i"],[0,3,9,""],[7,0,2,"b"]]"""),
                Para(emptyList(), image = 1),
                Para(emptyList(), image = 7),
                para("The end."),
            ),
            images = listOf(215 to 225, 0 to 10),
        ))
        assertEquals(listOf(0, -1, -1, -1, -1, -1), (0 until styled.paragraphs).map { styled.image(it) })
        assertEquals(215, styled.images[0].width)
        // An image has no sentences, the next sentence belongs to the next paragraph with text
        assertEquals(0, styled.sentenceCount(0))
        assertEquals(0, styled.firstSentence(0))
        assertEquals(1, styled.paragraphOf(0))
        assertEquals(2, styled.paragraphOf(2))
        assertEquals(5, styled.paragraphOf(3))
        // Headings stay plain, runs end with their sentence, empty and foreign ones are dropped
        assertNull(styled.styles(1))
        assertEquals(listOf(0, 6, 1, 26, 41, 3), styled.styles(2)?.toList())
        assertNull(styled.styles(5))
        assertTrue(book.images.isEmpty())
        assertNull(book.styles(2))
    }

    @Test
    fun parsesParagraphsAndChapters() {
        assertEquals(4, book.paragraphs)
        assertEquals(8, book.sentences.size)
        assertEquals("v1", book.version)
        assertTrue(book.isHeading(1))
        assertFalse(book.isHeading(2))
        assertEquals(2, book.firstSentence(2))
        assertEquals(3, book.sentenceCount(2))
        assertEquals(3, book.sentenceCount(3))
        assertEquals(2, book.paragraphOf(4))
        assertEquals(3, book.paragraphOf(7))
        assertEquals("Chapter 1", book.chapterAt(2)?.title)
        assertEquals("Chapter 2", book.chapterTitle(5))
        assertTrue(book.timed)
    }

    @Test
    fun findsTheSpokenSentence() {
        assertEquals(-1, book.sentenceAt(3.0))
        assertEquals(1, book.sentenceAt(10.0))
        assertEquals(2, book.sentenceAt(19.9))
        assertEquals(3, book.sentenceAt(20.0))
        // A sentence without a time is passed over, the one before stays marked
        assertEquals(3, book.sentenceAt(39.0))
        assertEquals(5, book.sentenceAt(41.0))
        assertEquals(6, book.sentenceAt(99.0))
        assertEquals(1, book.nearestSentence(0.0))
    }

    @Test
    fun timeForUsesTheNextSpokenSentence() {
        assertEquals(10.0, book.timeFor(0)!!, 0.001)
        assertEquals(20.0, book.timeFor(3)!!, 0.001)
        assertEquals(40.0, book.timeFor(4)!!, 0.001)
        assertEquals("after the last spoken sentence its time counts", 55.5, book.timeFor(7)!!, 0.001)
    }

    @Test
    fun aSentenceLastsUntilTheNextSpokenOne() {
        assertEquals(20.0, book.timeAfter(2)!!, 0.001)
        assertEquals(40.0, book.timeAfter(3)!!, 0.001)
        assertEquals(40.0, book.timeAfter(4)!!, 0.001)
        assertEquals(100.0, book.timeAfter(6)!!, 0.001)
        assertEquals(100.0, book.timeAfter(7)!!, 0.001)
    }

    @Test
    fun anEbookHasNoTimes() {
        val plain = Texts.book(para("One.", "Two."))
        assertFalse(plain.timed)
        assertNull(plain.timeFor(1))
        assertEquals(-1, plain.sentenceAt(5.0))
        assertEquals(100, plain.percent(1))
        assertEquals(listOf(1), plain.find("two"))
    }

    @Test
    fun searchEndsBeforeALimit() {
        val plain = Texts.book(para("Poole comes.", "It rains.", "Poole leaves."))
        assertEquals(listOf(0, 2), plain.find("poole"))
        assertEquals(listOf(0), plain.find("poole", before = 2))
        assertEquals(listOf(0, 2), plain.find("poole", before = 3))
        assertEquals(emptyList<Int>(), plain.find("leaves", before = 2))
        assertEquals(emptyList<Int>(), plain.find("poole", before = 0))
        assertEquals(listOf(0, 2), plain.find("poole", before = 99))
        assertEquals("one letter is no search", emptyList<Int>(), plain.find("p"))
    }

    @Test
    fun aReadingPositionCountsOnlyWhenNewerAndElsewhere() {
        val heard = LocalProgress("item", time = 12.5, updatedAt = 1000)
        assertEquals(55.5, ReadState.readAhead(book, ReadMark(6, 2000), heard)!!, 0.001)
        assertNull("listened after that", ReadState.readAhead(book, ReadMark(6, 500), heard))
        assertNull("practically the same place", ReadState.readAhead(book, ReadMark(3, 2000), heard))
        assertEquals(40.0, ReadState.readAhead(book, ReadMark(5, 2000), null)!!, 0.001)
        assertNull(ReadState.readAhead(book, null, heard))
        // Without the text the noted audio time counts, an e-book has none
        assertEquals(55.5, ReadState.readAhead(ReadMark(6, 2000, 55.5), heard)!!, 0.001)
        assertNull(ReadState.readAhead(ReadMark(6, 2000), heard))
    }

    // ---- How far the book is known ----

    @Test
    fun theSpokenSentenceIsNotKnownYet() {
        assertEquals(0, book.readUntil(0.0))
        assertEquals(0, book.readUntil(9.0))
        assertEquals(2, book.readUntil(19.0))
        assertEquals(6, book.readUntil(80.0))
    }

    /** The audio is 100 seconds long. The ending may be spoken up to the last moment. */
    @Test
    fun theEndIsKnownWhenTheAudioIsOver() {
        assertEquals("ten seconds to go", 6, book.readUntil(90.5))
        assertEquals("two seconds to go", 6, book.readUntil(98.0))
        assertEquals(8, book.readUntil(99.0))
        assertEquals(8, book.readUntil(100.0))
        // Without a last sentence that is spoken, only the end of the audio counts as well
        val endless = Texts.timed()
        assertEquals(0, endless.readUntil(9.9))
    }

    /** The server marks a book as finished in its last seconds on its own. By hand it can be anywhere. */
    @Test
    fun aBookFinishedByHandIsKnown() {
        assertEquals(8, book.readUntil(41.0, finished = true))
        assertEquals("the server's own mark says nothing", 6, book.readUntil(95.0, finished = true))
        assertEquals(8, ReadState.known(book, null, ReadJump.NONE, LocalProgress("item", time = 41.0, finished = true)))
        assertEquals(6, ReadState.known(book, null, ReadJump.NONE, LocalProgress("item", time = 95.0, finished = true)))
    }

    @Test
    fun atAChangeOfChapterTheNewOneIsNotKnown() {
        // Chapter 2 begins with sentence 5 at 40 seconds
        assertEquals("Chapter 2", book.chapterTitle(5))
        assertEquals(3, book.readUntil(39.9))
        assertEquals(5, book.readUntil(40.0))
        assertEquals(5, book.readUntil(41.0))
    }

    @Test
    fun theWholeBookIsReadBehindTheLastSentence() {
        assertEquals(0, ReadState.readUntil(book, null))
        assertEquals(0, ReadState.readUntil(book, ReadMark(0, 1)))
        assertEquals(6, ReadState.readUntil(book, ReadMark(6, 1)))
        assertEquals("the last sentence is still on the page", 7, ReadState.readUntil(book, ReadMark(7, 1)))
        assertEquals(8, ReadState.readUntil(book, ReadMark(8, 1)))
        assertEquals("never more than there is", 8, ReadState.readUntil(book, ReadMark(80, 1)))
        assertEquals("a jump to the end reveals nothing", 2, ReadState.readUntil(book, ReadMark(8, 1), ReadJump(2, 2)))
        val short = Texts.book(para("One."))
        assertEquals(0, ReadState.readUntil(short, ReadMark(0, 1)))
        assertEquals(1, ReadState.readUntil(short, ReadMark(1, 1)))
    }

    @Test
    fun whateverWasUsedLastCounts() {
        val heard = LocalProgress("item", time = 41.0, updatedAt = 1000)
        fun known(mark: ReadMark?, p: LocalProgress?, jump: ReadJump = ReadJump.NONE) = ReadState.known(book, mark, jump, p)
        assertEquals(0, known(null, null))
        assertEquals(5, known(null, heard))
        assertEquals(5, known(ReadMark(2, 500), heard))
        assertEquals(2, known(ReadMark(2, 1500), heard))
        assertEquals(3, known(ReadMark(3, 1500), null))
        // The limit after a jump in the reader does not apply to listening
        assertEquals(1, known(ReadMark(6, 1500), heard, ReadJump(1, 1)))
        assertEquals(5, known(ReadMark(6, 500), heard, ReadJump(1, 1)))
        // Without times only reading counts, whatever the item was played to
        val plain = Texts.book(para("One.", "Two.", "Three."))
        assertEquals(1, ReadState.known(plain, ReadMark(1, 500), ReadJump.NONE, heard))
        assertEquals(0, ReadState.known(plain, null, ReadJump.NONE, heard))
    }

    @Test
    fun readsTheListOfTexts() {
        val body = """{"features":{"ask":true},"books":[
            {"key":"a","itemId":"item","title":"With audio","author":"A","timed":true,"version":"x1","knowledgeVersion":"w1","sentences":10,"size":900,"images":2,"imageBytes":50},
            {"key":"e-2","itemId":"other","title":"Without","timed":false,"version":"y","sentences":5,"size":100,"later":[1]},
            {"key":"../up","title":"No file name"}]}"""
        val list = ReadJson.entries(body)
        assertEquals(listOf("a", "e-2"), list.map { it.key })
        assertTrue(list[0].timed)
        assertEquals("item", list[0].itemId)
        assertEquals("w1", list[0].knowledge)
        assertEquals(2, list[0].images)
        assertFalse(list[1].timed)
        assertEquals("", list[1].knowledge)
        assertTrue(ReadJson.features(body).ask)
        assertFalse(ReadJson.features("""{"books":[],"features":{"ask":false}}""").ask)
        assertFalse(ReadJson.features("""{"books":[]}""").ask)
    }
}
