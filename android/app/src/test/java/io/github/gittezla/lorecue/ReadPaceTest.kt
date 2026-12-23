package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.Texts.para
import io.github.gittezla.lorecue.core.ReadPace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The time left in the reader, from words and reading pace or from the times of the audiobook. */
class ReadPaceTest {
    /** Eight sentences with 2, 2, 2, 2, 3, 4, 2 and 1 words. Chapters begin at sentence 0, 1 and 5. */
    private val pace = ReadPace(Texts.timed())

    @Test
    fun countsWordsBetweenSentences() {
        assertEquals(18, pace.words(0, 8))
        assertEquals(7, pace.words(2, 5))
        assertEquals(0, pace.words(5, 5))
        assertEquals(0, pace.words(6, 2))
        assertEquals(1, pace.words(7, 99))
    }

    @Test
    fun aChapterEndsWhereTheNextBegins() {
        assertEquals(1, pace.chapterEnd(0))
        assertEquals(5, pace.chapterEnd(1))
        assertEquals(5, pace.chapterEnd(4))
        assertEquals(8, pace.chapterEnd(5))
        assertEquals(8, pace.chapterEnd(7))
    }

    @Test
    fun readingTimeFollowsTheReadersPace() {
        assertEquals(2.0, pace.readingSeconds(2, 5, 210), 0.001)
        assertEquals(1.0, pace.readingSeconds(2, 5, 420), 0.001)
    }

    @Test
    fun listeningTimeFollowsTheAudiobook() {
        assertEquals(27.5, pace.listeningSeconds(12.5, 5)!!, 0.001)
        assertEquals(13.75, pace.listeningSeconds(12.5, 5, 2f)!!, 0.001)
        assertEquals("up to the end the length of the audiobook counts", 50.0, pace.listeningSeconds(50.0, 8)!!, 0.001)
        assertEquals(0.0, pace.listeningSeconds(45.0, 5)!!, 0.001)
        assertNull(ReadPace(Texts.book(para("One.", "Two."))).listeningSeconds(0.0, 1))
    }

    @Test
    fun paceIsLearnedSlowlyAndIgnoresOutliers() {
        assertEquals(225, ReadPace.learned(200, 100, 20.0))
        assertEquals(200, ReadPace.learned(200, 20, 10.0))
        assertEquals(200, ReadPace.learned(200, 100, 1000.0))
        assertEquals(200, ReadPace.learned(200, 100, 2.0))
    }

    @Test
    fun timeLeftIsShort() {
        assertEquals("<1 min", ReadPace.left(10.0))
        assertEquals("1 min", ReadPace.left(45.0))
        assertEquals("3 h 5 min", ReadPace.left(3 * 3600.0 + 5 * 60))
    }
}
