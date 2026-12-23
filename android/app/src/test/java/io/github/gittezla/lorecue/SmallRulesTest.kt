package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.ui.initials
import android.net.NetworkCapabilities
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.LocalProgress
import io.github.gittezla.lorecue.core.ReadEntry
import io.github.gittezla.lorecue.core.ReadMark
import io.github.gittezla.lorecue.core.TimeText
import io.github.gittezla.lorecue.data.FileRow
import io.github.gittezla.lorecue.download.enoughSpace
import io.github.gittezla.lorecue.download.replaced
import io.github.gittezla.lorecue.download.retryLater
import io.github.gittezla.lorecue.sync.SyncReason
import io.github.gittezla.lorecue.sync.SyncRunner.State
import io.github.gittezla.lorecue.sync.networkKind
import io.github.gittezla.lorecue.sync.worthLogging
import io.github.gittezla.lorecue.ui.Shelf
import io.github.gittezla.lorecue.ui.ShelfBook
import io.github.gittezla.lorecue.ui.ShelfFilter
import io.github.gittezla.lorecue.ui.ShelfSort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

/** Small rules for downloads, networks and the log. */
@RunWith(RobolectricTestRunner::class)
class SmallRulesTest {
    @Test
    fun initialsLeaveTitlesOut() {
        val names = mapOf("Mr. Utterson" to "U", "Dr. Hastie Lanyon" to "HL", "Poole" to "P", "the lawyer" to "TL", "Jean-Luc Moreau" to "JM", "Ludwig von Berg" to "LB", "Dr." to "D", "?" to "", "" to "")
        for ((name, short) in names) assertEquals(name, short, initials(name))
    }

    @Test
    fun downloadsRetryServerErrorsOnly() {
        assertTrue(listOf(429, 500, 502, 503, 504).all(::retryLater))
        assertFalse(listOf(0, 400, 401, 403, 404, 416).any(::retryLater))
    }

    /** A download must not fill the storage so far that the position no longer fits. */
    @Test
    fun downloadsLeaveSomeSpace() {
        val mb = 1024L * 1024
        assertTrue(enoughSpace(400 * mb, 1000 * mb))
        assertFalse(enoughSpace(600 * mb, 1000 * mb))
        assertTrue("already complete", enoughSpace(0, 10 * mb))
    }

    @Test
    fun aDifferentSizeIsADifferentFile() {
        val row = FileRow("b", "ino", 0, 1000, 1000, true, "/x")
        assertTrue(replaced(row, 1200))
        assertFalse(replaced(row, 1000))
        assertFalse("the server did not say", replaced(row, 0))
    }

    @Test
    fun signalStrengthIsNotANewNetwork() {
        val network = ShadowNetwork.newInstance(7)
        fun caps(signal: Int, vararg transports: Int): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also { c ->
            transports.forEach { shadowOf(c).addTransportType(it) }
            shadowOf(c).setLinkDownstreamBandwidthKbps(signal)
        }
        val wifi = networkKind(network, caps(1000, NetworkCapabilities.TRANSPORT_WIFI))
        assertEquals(wifi, networkKind(network, caps(20, NetworkCapabilities.TRANSPORT_WIFI)))
        assertNotEquals(wifi, networkKind(network, caps(1000, NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_VPN)))
        assertNotEquals(wifi, networkKind(ShadowNetwork.newInstance(8), caps(1000, NetworkCapabilities.TRANSPORT_WIFI)))
    }

    @Test
    fun theLogSkipsOrdinarySyncs() {
        for (reason in listOf(SyncReason.PLAYING, SyncReason.PAUSED, SyncReason.MANUAL)) assertFalse(worthLogging(reason, State.OK, 1, 0))
        assertFalse(worthLogging(SyncReason.BACKGROUND, State.OK, 0, 0))
        assertTrue(worthLogging(SyncReason.PLAYING, State.WAITING, 0, 0))
        assertTrue(worthLogging(SyncReason.MANUAL, State.LOGIN, 0, 0))
        assertTrue(worthLogging(SyncReason.RETRY, State.PARTIAL, 1, 0))
        assertTrue(worthLogging(SyncReason.PLAYING, State.OK, 1, 1))
        assertTrue(worthLogging(SyncReason.PAUSED, State.OK, 2, 0))
        assertTrue(worthLogging(SyncReason.BACKGROUND, State.OK, 1, 0))
        assertTrue(worthLogging(SyncReason.NETWORK, State.OK, 1, 0))
    }

    @Test
    fun timesAreShort() {
        assertEquals("2:35:27", TimeText.clock(9327.2))
        assertEquals("0:05", TimeText.clock(5.9))
        assertEquals("0:00", TimeText.clock(-3.0))
        assertEquals("7 h 12 min", TimeText.span(7 * 3600.0 + 12 * 60))
        assertEquals("7 h", TimeText.span(7 * 3600.0))
        assertEquals("48 min", TimeText.span(48 * 60.0))
        assertEquals("9 s", TimeText.span(9.0))
    }
}

/** The library with books that are heard, read or both. */
class ShelfTest {
    private fun shelf(id: String, title: String, author: String, addedAt: Long, usedAt: Long = 0, fraction: Float = 0f, finished: Boolean = false, audio: Boolean = true, onPhone: Boolean = false) =
        ShelfBook(Book(id, "lib", title, author, "", "", if (audio) 3600.0 else 0.0, addedAt, ebook = !audio), fraction, finished, usedAt, onPhone)

    private val books = listOf(
        shelf("a", "Zeta", "Anna", 300, usedAt = 9000, fraction = 0.5f),
        shelf("b", "alpha", "Clara", 100, onPhone = true),
        shelf("c", "Middle", "Ben", 200, usedAt = 5000, fraction = 0.1f, audio = false),
        shelf("d", "Beta", "Anna", 200, usedAt = 9500, fraction = 1f, finished = true),
    )

    @Test
    fun everyOrderWorksWithAndWithoutProgress() {
        fun ids(sort: ShelfSort) = sort.sort(books).map { it.book.id }
        assertEquals(listOf("b", "d", "c", "a"), ids(ShelfSort.TITLE))
        assertEquals(listOf("d", "a", "c", "b"), ids(ShelfSort.AUTHOR))
        assertEquals(listOf("d", "a", "c", "b"), ids(ShelfSort.RECENT))
        assertEquals(listOf("a", "d", "c", "b"), ids(ShelfSort.ADDED))
        assertEquals(ShelfSort.TITLE, ShelfSort.of("nothing"))
        for (sort in ShelfSort.entries) assertTrue(sort.sort(emptyList()).isEmpty())
    }

    @Test
    fun filtersAndSearches() {
        fun ids(filter: ShelfFilter) = books.filter(filter::accepts).map { it.book.id }
        assertEquals(listOf("a", "b", "c", "d"), ids(ShelfFilter.ALL))
        assertEquals(listOf("a", "b", "d"), ids(ShelfFilter.AUDIO))
        assertEquals(listOf("c"), ids(ShelfFilter.EBOOK))
        assertEquals(listOf("b"), ids(ShelfFilter.PHONE))
        assertEquals(listOf("a", "d"), Shelf.search(books, " anna ").map { it.book.id })
        assertEquals(listOf("d"), Shelf.search(books, "ANNA bet").map { it.book.id })
        assertEquals(4, Shelf.search(books, "  ").size)
    }

    @Test
    fun continueHasListeningAndReading() = assertEquals(listOf("a", "c"), Shelf.started(books).map { it.book.id })

    @Test
    fun booksCanBeTakenOutOfContinue() {
        val used = books.associate { it.book.id to it.usedAt }
        assertEquals(listOf("c"), Shelf.started(books, mapOf("a" to used.getValue("a"))).map { it.book.id })
        assertEquals("used again", listOf("a", "c"), Shelf.started(books, mapOf("a" to used.getValue("a") - 1)).map { it.book.id })
    }

    @Test
    fun anAudiobookCountsByListeningAndAnEbookByReading() {
        val audio = Book("a", "lib", "T", "A", "", "", 1000.0, 0)
        val heard = ShelfBook.of(audio, LocalProgress("a", time = 250.0, updatedAt = 5), null, ReadMark(3, 9))
        assertEquals(0.25f, heard.fraction, 0.001f)
        assertEquals("the later of both", 9L, heard.usedAt)
        assertTrue(ShelfBook.of(audio, LocalProgress("a", time = 995.0), null, null).finished)
        assertFalse(ShelfBook.of(audio, null, null, null).started)

        val text = Book("e", "lib", "T", "A", "", "", 0.0, 0, ebook = true)
        val entry = ReadEntry("e", "e", "T", "A", false, "v", 101, 1)
        assertEquals(0.4f, ShelfBook.of(text, null, entry, ReadMark(40, 7)).fraction, 0.001f)
        assertTrue(ShelfBook.of(text, null, entry, ReadMark(100, 7)).finished)
        assertFalse(ShelfBook.of(text, null, null, ReadMark(40, 7)).started)
    }

    @Test
    fun readingBeforeListeningDoesNotSeekAudio() {
        val audio = Book("a", "lib", "T", "A", "", "", 1000.0, 0)
        val entry = ReadEntry("e", "a", "T", "A", true, "v", 101, 1)
        val mark = ReadMark(40, 100, 400.0)
        val read = ShelfBook.of(audio, null, entry, mark)
        assertTrue(read.started && read.resumeText)
        assertEquals(0.4f, read.fraction, 0.001f)
        assertEquals(listOf(read), Shelf.started(listOf(read)))
        val linked = ShelfBook.of(audio, null, entry.copy(ebookItemId = "e"), mark)
        val ebook = ShelfBook.of(Book("e", "lib", "T", "A", "", "", 0.0, 0, ebook = true), null, entry, mark)
        assertEquals(listOf(ebook), Shelf.started(listOf(linked, ebook)))
        assertEquals(listOf(linked), Shelf.started(listOf(linked)))
        assertTrue(ShelfFilter.EBOOK.accepts(read))
        val heard = LocalProgress("a", time = 250.0, updatedAt = 50)
        val mixed = ShelfBook.of(audio, heard, entry, mark)
        assertFalse(mixed.resumeText)
        assertEquals(0.25f, mixed.fraction, 0.001f)
        assertFalse(ShelfBook.of(audio, heard.copy(time = 0.0, updatedAt = 101), entry, mark).started)
        assertFalse(ShelfBook.of(audio, null, entry, mark.copy(sentence = 101)).started)
    }
}
