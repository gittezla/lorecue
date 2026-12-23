package io.github.gittezla.lorecue

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.Chapter
import io.github.gittezla.lorecue.core.ServerProgress
import io.github.gittezla.lorecue.core.Track
import io.github.gittezla.lorecue.data.Db
import io.github.gittezla.lorecue.data.FileRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** When the server changes a book (a file was replaced, new chapters), the stored tracks and chapters are out of date. */
@RunWith(RobolectricTestRunner::class)
class BookChangeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun listed(id: String, changedAt: Long, title: String = "Book") = Book(id, "lib", title, "Author", "", "", 3600.0, 1, changedAt = changedAt)

    private fun detail(id: String, ino: String, chapters: Int, changedAt: Long) = Book(
        id, "lib", "Book", "Author", "", "", 3600.0, 1,
        tracks = listOf(Track(0, ino, 0.0, 3600.0, "audio/mp4", ".m4b", 1000)),
        chapters = (0 until chapters).map { Chapter(it * 10.0, it * 10.0 + 10, "Chapter ${it + 1}") },
        changedAt = changedAt,
    )

    @Test
    fun aChangedBookIsStaleUntilItIsFetchedAgain() {
        val db = Db(context, null)
        db.saveLibrary("lib", listOf(listed("a", 100), listed("b", 100)))
        assertTrue("without stored tracks nothing is stale", db.staleBooks("lib").isEmpty())
        db.saveBook(detail("a", "old", 161, 100))
        db.saveLibrary("lib", listOf(listed("a", 100), listed("b", 100)))
        assertTrue(db.staleBooks("lib").isEmpty())

        // The old tracks can still be used
        db.saveLibrary("lib", listOf(listed("a", 200, "Book (chapters)"), listed("b", 100)))
        assertEquals(listOf("a"), db.staleBooks("lib"))
        assertEquals(161, db.book("a")!!.chapters.size)
        assertEquals("Book (chapters)", db.book("a")!!.title)

        db.saveBook(detail("a", "new", 22, 200))
        assertTrue(db.staleBooks("lib").isEmpty())
        assertEquals(22, db.book("a")!!.chapters.size)
        assertEquals("new", db.book("a")!!.tracks.single().ino)
        db.close()
    }

    /** The state in the list decides, not the one of the single item. Otherwise it would be fetched forever. */
    @Test
    fun aDifferentTimestampInTheItemIsNoLoop() {
        val db = Db(context, null)
        db.saveLibrary("lib", listOf(listed("a", 200)))
        db.saveBook(detail("a", "new", 22, 205))
        db.saveLibrary("lib", listOf(listed("a", 200)))
        assertTrue(db.staleBooks("lib").isEmpty())
        db.close()
    }

    /** When metadata is embedded a file keeps its name and id, only its content is new. */
    @Test
    fun aFileChangedInPlaceNoLongerCountsAsDownloaded() {
        val instance = Lorecue::class.java.getDeclaredField("instance").apply { isAccessible = true }
        TestKeyStore.install()
        instance.set(null, null)
        val lorecue = Lorecue.get(context)
        val file = File(context.filesDir, "sample.m4b").apply { writeBytes(ByteArray(1000)) }
        lorecue.db.saveFile(FileRow("a", "ino", 0, 1000, 1000, true, file.path))
        val same = detail("a", "ino", 3, 100)
        lorecue.downloads.dropForeign(same)
        assertTrue(file.exists())
        lorecue.downloads.dropForeign(same.copy(tracks = same.tracks.map { it.copy(size = 1200) }))
        assertFalse(file.exists())
        assertTrue(lorecue.db.files("a").isEmpty())
        instance.set(null, null)
    }

    @Test
    fun aBookGoneFromTheServerStaysOnlyWithADownloadOrAPendingPosition() {
        val db = Db(context, null)
        db.saveLibrary("lib", listOf("downloaded", "pending", "synced", "untouched", "stays").map { listed(it, 1) })
        db.saveFile(FileRow("downloaded", "ino", 0, 10, 10, true, "/x"))
        db.record("pending", 50.0, 3600.0, 1, null)
        db.record("synced", 50.0, 3600.0, 1, null)
        assertTrue(db.commitSynced("synced", db.progress("synced")!!.version, ServerProgress(50.0, 3600.0, 1, false)))

        db.saveLibrary("lib", listOf(listed("stays", 1)))
        assertNotNull(db.book("downloaded"))
        assertNotNull(db.book("pending"))
        assertNull("the server knows the position, the book is gone", db.book("synced"))
        assertNull(db.book("untouched"))
        assertNotNull(db.book("stays"))
        db.close()
    }
}
