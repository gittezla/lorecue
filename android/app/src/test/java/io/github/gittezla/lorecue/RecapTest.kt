package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.Texts.head
import io.github.gittezla.lorecue.Texts.para
import io.github.gittezla.lorecue.core.LoreChapter
import io.github.gittezla.lorecue.core.Recap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Where was I?" is offered after three days and never shows anything after the position. */
class RecapTest {
    private val day = 86_400_000L
    private val now = 1_000 * day

    @Test
    fun waitsForThreeDays() {
        assertFalse("never used", Recap.due(0, 0, now))
        assertFalse(Recap.due(now - 3 * day + 1, 0, now))
        assertTrue(Recap.due(now - 3 * day, 0, now))
        // Dismissed, so not again before another three days
        assertFalse(Recap.due(now - 9 * day, now - day, now))
        assertTrue(Recap.due(now - 9 * day, now - 3 * day, now))
        assertFalse("used since", Recap.due(now - day, now - 5 * day, now))
    }

    private val text = Texts.book(head("One"), para("A.", "B.", "C."), para("D."), head("Two"), para("E.", "F.", "G."), para("H.", "I."))

    @Test
    fun quotesOnlySentencesBeforeThePosition() {
        // Sentence 9 is "H.", it and everything after it is missing, and so are headings
        assertEquals(listOf("B. C.", "D.", "E. F. G."), Recap.passage(text, 9))
        assertEquals(listOf("F. G."), Recap.passage(text, 9, 2))
        assertEquals(listOf("A."), Recap.passage(text, 2))
        assertTrue(Recap.passage(text, 1).isEmpty())
        assertTrue(Recap.passage(text, -1).isEmpty())
        assertEquals(6, Recap.passage(text, 99).joinToString(" ").split(' ').size)
    }

    @Test
    fun showsTheLastFinishedChapter() {
        val lore = Texts.lore(11, LoreChapter(0, "One", 0, 5, "Mr. Enfield tells a story."), LoreChapter(1, "Two", 5, 11, "Mr. Utterson searches."))
        assertNull(Recap.chapter(null, 9))
        assertNull(Recap.chapter(lore, 4))
        assertNull(Recap.chapter(lore, -1))
        assertEquals("One", Recap.chapter(lore, 5)?.title)
        assertEquals("One", Recap.chapter(lore, 10)?.title)
        assertEquals("Two", Recap.chapter(lore, 11)?.title)
    }
}
