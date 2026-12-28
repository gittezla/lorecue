package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.core.BackupBook
import io.github.gittezla.lorecue.core.ChatTurn
import io.github.gittezla.lorecue.core.ReadBook
import io.github.gittezla.lorecue.core.ReadJump
import io.github.gittezla.lorecue.core.ReadMark
import io.github.gittezla.lorecue.core.TextMove
import io.github.gittezla.lorecue.ui.followTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A new version counts the sentences differently. Position and bookmarks follow the wording. */
class TextMoveTest {
    private fun book(vararg said: String, times: DoubleArray = DoubleArray(said.size) { -1.0 }) =
        ReadBook("k", "", "T", "v", 0.0, emptyList(), intArrayOf(0), booleanArrayOf(false), arrayOf(*said), times)

    private val old = book("Preface.", "Thanks.", "The harbour lay in fog.", "Yes.", "Lanyon came on board.", "Yes.", "The captain was silent.")

    @Test
    fun followsTheWordingNearestToTheOldNumber() {
        val new = book("The harbour lay in fog.", "Yes.", "Lanyon came on board.", "Yes.", "The captain was silent.")
        val moved = TextMove.moved(old, new, BackupBook(ReadMark(4, 7), listOf(ReadMark(2, 1), ReadMark(5, 2))))
        assertEquals(2, moved.position?.sentence)
        assertEquals(7L, moved.position?.at)
        // "Yes." is there twice, the sentence after it tells them apart
        assertEquals(listOf(0, 3), moved.marks.map { it.sentence })
        // Converting again, for example after an interruption, changes nothing
        assertEquals(moved, TextMove.moved(null, new, moved))
    }

    /** The first place in an empty text is not the end of the book. */
    @Test
    fun anEmptyTextIsNotReadToTheEnd() {
        val empty = ReadBook("k", "", "T", "v", 0.0, emptyList(), intArrayOf(), booleanArrayOf(), emptyArray(), doubleArrayOf())
        val data = BackupBook(ReadMark(0, 7), turns = listOf(ChatTurn("Who?", "She.", 0, "", 1)))
        val moved = TextMove.moved(empty, old, data)
        assertEquals(0, moved.position?.sentence)
        assertEquals(0, moved.turns.single().until)
        assertEquals(0, TextMove.moved(null, old, TextMove.moved(null, empty, data)).position?.sentence)
    }

    @Test
    fun usesTheAudioTimeWhenTheSentenceWasRewritten() {
        val timed = book("One was here.", "Two was here.", "Three was here.", "Four was here.", times = doubleArrayOf(0.0, 10.0, 20.0, 30.0))
        val mark = ReadMark(1, 5, 20.0, "Quite another sentence that is gone.")
        assertEquals(2, TextMove.find(timed, mark))
        // If the old number is still at the same time it stays. Without anything the number counts, up to the end
        assertEquals(1, TextMove.find(timed, mark.copy(time = 10.2)))
        assertEquals(3, TextMove.find(timed, ReadMark(9, 5)))
    }

    @Test
    fun aTextThatGetsAudioGivesTimesToThePosition() {
        val new = book("The harbour lay in fog.", "Yes.", "Lanyon came on board.", times = doubleArrayOf(1.0, 4.0, 6.0))
        val moved = TextMove.moved(old, new, BackupBook(ReadMark(4, 7), turns = listOf(ChatTurn("q", "a", 4, "One", 1))))
        assertEquals(6.0, moved.position!!.time, 0.0)
        assertEquals(2, moved.turns.single().until)
    }

    /** Read to the end stays read to the end, however many sentences the new version has. */
    @Test
    fun theEndStaysTheEnd() {
        val new = book("The harbour lay in fog.", "Yes.", "Lanyon came on board.")
        val moved = TextMove.moved(old, new, BackupBook(ReadMark(7, 7), turns = listOf(ChatTurn("q", "a", 7, "One", 1))))
        assertEquals(3, moved.position?.sentence)
        assertEquals(3, moved.turns.single().until)
        assertEquals(3, TextMove.moved(null, new, moved).position?.sentence)
    }

    /** Read up to 100, then to 5000, then to 3000. Known is still only what came before 100. */
    @Test
    fun aSecondJumpKeepsTheLimitOfTheFirst() {
        var jump = ReadJump.NONE.jumped(100)
        assertEquals(100, jump.known(5000))
        jump = jump.jumped(5000)
        assertEquals(5000, jump.back)
        assertEquals(100, jump.known(3000))
        assertTrue(jump.hides(3000))
        assertEquals("back before the limit the shown position counts", 40, jump.known(40))
        repeat(ReadJump.TURNS) { jump = jump.turned() }
        assertEquals(100, jump.known(3010))
        jump = jump.turned()
        assertFalse(jump.open)
        assertEquals(3020, jump.known(3020))
        assertEquals(7, ReadJump.NONE.known(7))
    }

    /** Two image pages in a row are both shown instead of turning past the first one. */
    @Test
    fun followingShowsEveryImagePage() {
        val images = setOf(11, 12, 13)
        fun next(shown: Int, target: Int, held: Boolean = false) = followTo(shown, target, held) { it in images }
        assertEquals(11, next(10, 14))
        assertEquals(11, next(11, 14, held = true))
        assertEquals(12, next(11, 14))
        assertEquals(13, next(12, 14))
        assertEquals(14, next(13, 14))
        assertEquals(10, next(10, 10))
        // A jump in the audiobook shows no images on the way
        assertEquals(40, next(10, 40))
        assertEquals(3, next(10, 3))
    }
}
