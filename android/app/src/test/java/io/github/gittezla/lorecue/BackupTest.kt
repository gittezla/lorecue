package io.github.gittezla.lorecue

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.Backup
import io.github.gittezla.lorecue.core.BackupBook
import io.github.gittezla.lorecue.core.BackupRules
import io.github.gittezla.lorecue.core.ChatTurn
import io.github.gittezla.lorecue.core.ReadMark
import io.github.gittezla.lorecue.data.BackupJson
import io.github.gittezla.lorecue.data.BookChat
import io.github.gittezla.lorecue.data.Prefs
import io.github.gittezla.lorecue.data.ReadStore
import io.github.gittezla.lorecue.data.ServerBackup
import io.github.gittezla.lorecue.data.ServerBackup.Result
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** The backup on the Lorecue server. An empty app never replaces a good one, and restoring deletes nothing. */
@RunWith(RobolectricTestRunner::class)
class BackupTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val store = ReadStore(context, { "" }, { ByteArray(0) })
    private val prefs = Prefs(context)
    private var clock = 1_000_000_000_000L

    /** What is on the server, null without a backup. [failure] comes instead of an answer. */
    private var server: String? = null
    private var failure: Exception? = null
    private var asked = 0
    private var sent = 0
    private val backup = ServerBackup(store, prefs, { asked++; failure?.let { throw it }; server }, { body ->
        failure?.let { throw it }
        sent++
        server = body
    }, now = { clock })

    private fun turn(question: String, at: Long) = ChatTurn(question, "An answer", 3, "One", at)
    private fun onServer(b: Backup) {
        server = JSONObject().put("device", "old phone").put("data", BackupJson.format(b)).toString()
    }

    private val good = Backup(mapOf(
        "e-1" to BackupBook(ReadMark(80, 500), listOf(ReadMark(10, 1), ReadMark(20, 2)), listOf(turn("Who is Mr. Hyde?", 5))),
        "e-2" to BackupBook(ReadMark(7, 400, 33.5)),
    ))

    @Before
    fun clean() {
        store.clear()
        prefs.clearBackup()
    }

    @Test
    fun aFreshInstallNeverReplacesTheBackup() {
        onServer(good)
        val before = server
        assertEquals(Result.OFFER, backup.run())
        // Not with data of its own either, however often. Without an answer nothing is uploaded
        store.setPosition("e-9", 4)
        clock += BackupRules.GAP_MS * 5
        backup.auto()
        assertEquals(Result.OFFER, backup.run())
        assertEquals(0, sent)
        assertEquals(before, server)

        backup.restore(checkNotNull(backup.offer))
        assertNull(backup.offer)
        assertEquals(80, store.position("e-1")?.sentence)
        assertEquals(33.5, store.position("e-2")!!.time, 0.0)
        assertEquals(listOf(10, 20), store.bookmarks("e-1").map { it.sentence })
        assertEquals("Who is Mr. Hyde?", BookChat.parse(store.chat("e-1")).single().question)
        // After that the combined state goes up, with what was added here
        assertEquals(Result.SAVED, backup.run())
        assertEquals(setOf("e-1", "e-2", "e-9"), checkNotNull(backup.saved()).books.keys)
    }

    @Test
    fun anEmptyStateIsNeverSent() {
        assertEquals(Result.EMPTY, backup.run())
        prefs.clearBackup()
        onServer(good)
        assertEquals(Result.OFFER, backup.run())
        backup.decline()
        assertEquals(Result.EMPTY, backup.run())
        assertEquals(0, sent)
        store.toggleBookmark("e-1", 5)
        assertEquals(Result.SAVED, backup.run())
        assertEquals(listOf(5), checkNotNull(backup.saved()).books.getValue("e-1").marks.map { it.sentence })
    }

    @Test
    fun sendsOnlyChangesAndNotTooOften() {
        store.setPosition("e-1", 10)
        backup.auto()
        assertEquals(1, sent)
        assertEquals(clock, backup.savedAt)
        assertEquals(Result.UNCHANGED, backup.run())
        store.setPosition("e-1", 11)
        clock += BackupRules.LEAVE_GAP_MS
        backup.auto()
        assertEquals(1, sent)
        // Sooner when leaving the reader
        backup.auto(BackupRules.LEAVE_GAP_MS)
        assertEquals(2, sent)
        store.setPosition("e-1", 12)
        clock += BackupRules.GAP_MS
        backup.auto()
        assertEquals(3, sent)
    }

    /** Signing out deletes everything, so it has to be clear whether the backup really has it. */
    @Test
    fun knowsWhatIsNotSaved() {
        assertFalse(backup.unsaved)
        store.toggleBookmark("e-1", 5)
        assertTrue(backup.unsaved)
        failure = IOException("gone")
        backup.run()
        assertTrue(backup.unsaved)
        failure = null
        backup.run()
        assertFalse(backup.unsaved)
        store.setPosition("e-1", 6)
        assertTrue(backup.unsaved)
        // An open offer means that nothing was saved since signing in
        prefs.clearBackup()
        onServer(good)
        assertEquals(Result.OFFER, backup.run())
        assertTrue(backup.unsaved)
    }

    @Test
    fun failuresStayQuietAndAreRetriedLater() {
        store.setPosition("e-1", 10)
        failure = IOException("gone")
        repeat(2) { backup.auto() }
        assertEquals("only again after a while", 1, asked)
        failure = null
        clock += 2 * 60_000
        backup.auto()
        assertEquals(1, sent)
        store.setPosition("e-1", 11)
        failure = ApiException(500, "broken")
        assertEquals(Result.FAILED, backup.run())
        failure = IOException("gone")
        assertEquals(Result.OFFLINE, backup.run())
        failure = null
        assertEquals(Result.SAVED, backup.run())
    }

    /** A failed look is not the same as no backup. The question stays open. */
    @Test
    fun aFailureSettlesNothing() {
        store.setPosition("e-1", 10)
        failure = ApiException(503, "busy")
        assertEquals(Result.FAILED, backup.run())
        assertFalse(prefs.backupAnswered)
        failure = null
        onServer(good)
        assertEquals(Result.OFFER, backup.run())
        assertEquals(0, sent)
    }

    @Test
    fun aKnownBackupAsksNothing() {
        store.setPosition("e-1", 90, at = 900)
        onServer(Backup(mapOf("e-1" to BackupBook(ReadMark(80, 500)))))
        assertEquals(Result.SAVED, backup.run())
        assertNull(backup.offer)
        // After signing out the question comes up again
        store.clear()
        backup.reset()
        assertEquals(Result.OFFER, backup.run())
        assertNotNull(backup.offer)
    }

    @Test
    fun mergingAddsAndNeverDeletes() {
        val mine = BackupBook(ReadMark(50, 600), listOf(ReadMark(20, 9), ReadMark(30, 9)), listOf(turn("New", 8)))
        val theirs = good.books.getValue("e-1")
        val both = BackupRules.merge(mine, theirs)
        assertEquals(50, both.position?.sentence)
        assertEquals(listOf(10, 20, 30), both.marks.map { it.sentence })
        assertEquals("the own bookmark stays", 9L, both.marks[1].at)
        assertEquals(listOf("Who is Mr. Hyde?", "New"), both.turns.map { it.question })
        // The later reading position wins. Without a time the existing one stays
        assertEquals(80, BackupRules.merge(mine.copy(position = ReadMark(50, 100)), theirs).position?.sentence)
        assertEquals(50, BackupRules.merge(mine.copy(position = ReadMark(50, 0)), theirs).position?.sentence)
        assertEquals(50, BackupRules.merge(mine, BackupBook(ReadMark(80, 0))).position?.sentence)
    }

    @Test
    fun readsForeignAndBrokenBackups() {
        val b = BackupJson.parse(JSONObject(
            """{"format":7,"new":{"x":1},"books":{"e-1":{"position":{"sentence":4,"at":2,"colour":"red"},"bookmarks":[{"sentence":3},"broken",{"at":1}],"questions":[{"question":"no answer"},{"question":"Q","answer":"A","until":4}]},
                "e-2":"broken","../up":{"position":{"sentence":1}},"e-3":{}}}""",
        ))
        assertEquals(setOf("e-1"), b.books.keys)
        assertEquals(4, b.books.getValue("e-1").position?.sentence)
        assertEquals(listOf(3), b.books.getValue("e-1").marks.map { it.sentence })
        assertEquals("Q", b.books.getValue("e-1").turns.single().question)
        assertTrue(BackupJson.parse(JSONObject()).empty)
        // There and back the content is the same, so an unchanged state is not uploaded again
        val json = BackupJson.format(good)
        assertEquals(BackupJson.hash(json), BackupJson.hash(BackupJson.format(BackupJson.parse(JSONObject(json.toString())))))
    }
}
