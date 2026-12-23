package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.CarTree
import io.github.gittezla.lorecue.core.Chapter
import io.github.gittezla.lorecue.core.LocalProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What Android Auto gets to see, the tabs, lists, chapters and search, and the ids for playing. */
class CarTreeTest {
    private val tree = CarTree(CarTree.Labels(
        app = "Lorecue", continueListening = "Continue listening", chapters = "Chapters", downloaded = "On this phone", library = "Library", all = "All books",
        series = "Series", authors = "Authors", finished = "Finished", youAreHere = "you are here", left = { "$it left" }, books = { if (it == 1) "1 book" else "$it books" }, chapter = { "Chapter $it" },
    ))

    private fun book(id: String, title: String, author: String, series: String = "", duration: Double = 36_000.0, chapters: List<Chapter> = emptyList()) =
        Book(id, "lib", title, author, "", series, duration, 0, chapters = chapters, ebook = duration == 0.0)

    private val books = listOf(
        book("b1", "Second Volume", "Anna Old", "The Chronicle #2"),
        book("b2", "First Volume", "Anna Old", "The Chronicle #1"),
        book("b3", "Tenth Volume", "Anna Old", "The Chronicle #10"),
        book("b4", "Alone on the Ice", "Ben New"),
        book("b5", "The Gear", "ben new", "Workshop #1, The Chronicle #4"),
        book("e1", "Only Text", "Ben New", duration = 0.0),
        book("b6", "Short Trip", "Clara Middle", duration = 600.0, chapters = listOf(Chapter(0.0, 200.0, "Opening"), Chapter(200.0, 400.0, ""), Chapter(400.0, 600.0, "Ending"))),
    )

    private fun progress(id: String, time: Double, at: Long, finished: Boolean = false) = id to LocalProgress(id, time = time, updatedAt = at, finished = finished)

    private val data = CarTree.Data(
        books,
        mapOf(progress("b1", 18_000.0, 5_000), progress("b4", 3.0, 9_000), progress("b5", 35_995.0, 8_000), progress("b6", 250.0, 7_000), progress("b2", 100.0, 1_000, finished = true)),
        downloaded = setOf("b4", "b1"),
        current = books.last(),
    )

    private fun ids(parent: String) = tree.children(parent, data)!!.map { it.id }

    @Test
    fun theRootHasFourTabs() {
        val root = tree.children(CarTree.ROOT, data)!!
        assertEquals(listOf("Continue listening", "Chapters", "On this phone", "Library"), root.map { it.title })
        assertTrue(root.none { it.playable })
        assertEquals("Short Trip", root[1].subtitle)
    }

    @Test
    fun aBookTakenOutOfContinueStaysAwayUntilItIsUsedAgain() {
        fun ids(aside: Map<String, Long>) = CarTree.continueBooks(CarTree.Data(books, data.progress, emptySet(), null, aside)).map { it.id }
        assertEquals(listOf("b1"), ids(mapOf("b6" to 7_000L)))
        assertEquals("heard after that", listOf("b6", "b1"), ids(mapOf("b6" to 6_999L)))
    }

    @Test
    fun continueListsStartedBooksLatestFirst() {
        // b4 has only 3 seconds, b5 is in its last ten seconds, b2 is finished
        assertEquals(listOf("b6", "b1"), ids(CarTree.CONTINUE))
        val first = tree.children(CarTree.CONTINUE, data)!!.last()
        assertEquals("Anna Old · 5 h left", first.subtitle)
        assertEquals(0.5, first.progress!!, 0.001)
        assertTrue(first.playable)
        assertEquals("b1", first.coverOf)
    }

    @Test
    fun listsSayHowFarABookIs() {
        val all = tree.children(CarTree.ALL, data)!!.associateBy { it.id }
        assertEquals("Anna Old · 50 %", all["b1"]!!.subtitle)
        assertEquals("Anna Old · Finished", all["b2"]!!.subtitle)
        assertEquals(1.0, all["b2"]!!.progress!!, 0.0)
        assertEquals("ben new · Finished", all["b5"]!!.subtitle)
        assertEquals("Ben New", all["b4"]!!.subtitle)
        assertEquals("an e-book cannot be played", listOf("b4", "b2", "b1", "b6", "b3", "b5"), ids(CarTree.ALL))
    }

    @Test
    fun downloadedOnlyListsCompleteBooks() = assertEquals(listOf("b4", "b1"), ids(CarTree.DOWNLOADED))

    @Test
    fun chaptersOfTheCurrentBook() {
        val chapters = tree.children(CarTree.CHAPTERS, data)!!
        assertEquals(listOf("Opening", "Chapter 2", "Ending"), chapters.map { it.title })
        assertEquals(listOf("0:00", "3:20 · you are here", "6:40"), chapters.map { it.subtitle })
        assertEquals(listOf("b6/chapter/0", "b6/chapter/1", "b6/chapter/2"), chapters.map { it.id })
        assertTrue(chapters.all { it.playable })
        val empty = CarTree.Data(books, emptyMap(), emptySet(), null)
        assertEquals(emptyList<CarTree.Node>(), tree.children(CarTree.CHAPTERS, empty))
        assertEquals(emptyList<CarTree.Node>(), tree.children(CarTree.CONTINUE, empty))
    }

    @Test
    fun seriesAreSortedByNumber() {
        val series = tree.children(CarTree.SERIES, data)!!
        assertEquals(listOf("The Chronicle", "Workshop"), series.map { it.title })
        assertEquals(listOf("3 books", "1 book"), series.map { it.subtitle })
        assertEquals("1, 2, 10 and not by letters", listOf("b2", "b1", "b3"), ids(series[0].id))
        assertEquals(listOf("b5"), ids(series[1].id))
    }

    @Test
    fun authorsAreFolders() {
        val authors = tree.children(CarTree.AUTHORS, data)!!
        assertEquals(listOf("Anna Old", "Ben New", "ben new", "Clara Middle"), authors.map { it.title })
        assertEquals(listOf("b2", "b1", "b3"), ids(authors[0].id))
        assertEquals(listOf(CarTree.ALL, CarTree.SERIES, CarTree.AUTHORS), ids(CarTree.LIBRARY))
        assertEquals("6 books", tree.children(CarTree.LIBRARY, data)!![0].subtitle)
    }

    @Test
    fun unknownFoldersAreNull() {
        assertNull(tree.children("lorecue:nothing", data))
        assertNull(tree.children("b1", data))
        assertNull(tree.folder("b1", data))
    }

    @Test
    fun idsForPlaying() {
        assertEquals(CarTree.Play("b1", null), CarTree.play("b1"))
        assertEquals(CarTree.Play("b6", 2), CarTree.play("b6/chapter/2"))
        // Entries that are already in the player ("book/file") mean the book
        assertEquals(CarTree.Play("b1", null), CarTree.play("b1/3"))
        assertEquals(CarTree.Play("b1", null), CarTree.play("b1/chapter/x"))
        assertNull(CarTree.play(""))
        assertNull(CarTree.play(CarTree.CONTINUE))
        assertNull(CarTree.play("lorecue:series:The Chronicle"))
    }

    @Test
    fun searchPrefersTitlesAndAllWords() {
        fun found(query: String) = CarTree.search(books, query).map { it.id }
        assertEquals("b2", found("first volume").first())
        assertEquals("b2", found("First Volume!").first())
        assertEquals(listOf("b2", "b1", "b3"), found("volume"))
        assertEquals("the title counts more than the author", listOf("b5", "b4"), found("gear ben"))
        assertEquals(listOf("b5"), found("workshop"))
        assertEquals(listOf("b6"), found("clara"))
        assertEquals(emptyList<String>(), found("only text"))
        assertEquals(emptyList<String>(), found("  "))
    }

    @Test
    fun seriesNames() {
        assertEquals("The Chronicle" to 2.0, CarTree.seriesOf(books[0]))
        assertEquals("Workshop" to 1.0, CarTree.seriesOf(books[4]))
        assertNull(CarTree.seriesOf(books[3]))
        assertEquals("No Number" to null, CarTree.seriesOf(book("x", "X", "A", "No Number")))
        assertEquals("Half" to 2.5, CarTree.seriesOf(book("x", "X", "A", "Half #2.5")))
    }
}
