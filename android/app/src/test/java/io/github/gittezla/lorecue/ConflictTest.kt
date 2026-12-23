package io.github.gittezla.lorecue

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.gittezla.lorecue.core.Conflict
import io.github.gittezla.lorecue.core.ServerProgress
import io.github.gittezla.lorecue.data.Db
import io.github.gittezla.lorecue.data.FileVersion
import io.github.gittezla.lorecue.ui.LibraryScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Two devices moved on, on the real screen with the real database. The rules themselves are in [SyncEngineTest]. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
class ConflictTest {
    private val item = DemoText.ITEM
    private val keep = "Keep this phone"
    private val take = "Use the server"

    private fun ScreenRig.serverTime() = server.progress[item]?.getDouble("currentTime")

    private fun ScreenRig.ask() {
        val now = System.currentTimeMillis()
        lorecue.db.record(item, 1200.0, DemoText.DURATION, now - 60_000, null)
        server.listenedElsewhere(item, 3000.0, now - 30_000)
        lorecue.sync.request(io.github.gittezla.lorecue.sync.SyncReason.MANUAL)
        waitFor("The question") { keep in texts() && take in texts() }
    }

    @Test
    fun askingWritesNothingUntilThePhoneIsChosen() = ScreenRig().use { rig ->
        rig.ask()
        assertTrue(rig.texts().toString(), rig.texts().any { "20:00" in it && "50:00" in it })
        assertEquals(3000.0, rig.serverTime()!!, 0.0)
        assertTrue(rig.server.requests.none { it.first.startsWith("PATCH") || it.first.endsWith("/api/session/local") })
        rig.tap(keep)
        rig.waitFor("The position on the server") { rig.serverTime() == 1200.0 }
        rig.waitFor("The end of the question") { keep !in rig.texts() }
        assertEquals(1200.0, rig.lorecue.db.progress(item)!!.time, 0.0)
    }

    @Test
    fun theServerCanBeChosen() = ScreenRig().use { rig ->
        rig.ask()
        rig.tap(take)
        rig.waitFor("The end of the question") { take !in rig.texts() }
        rig.settle()
        assertEquals(3000.0, rig.lorecue.db.progress(item)!!.time, 0.0)
        assertEquals(3000.0, rig.serverTime()!!, 0.0)
        val seen = rig.lorecue.db.history(item).map { it.time }
        assertTrue("both positions stay in the history, $seen", 1200.0 in seen && 3000.0 in seen)
    }

    /** The question is in the database. A new process shows it without the server. */
    @Test
    fun theQuestionIsBackAfterARestart() = ScreenRig().use { rig ->
        rig.ask()
        rig.server.reachable = false
        rig.lorecue.sync.notices.clear()
        rig.open { LibraryScreen(it) }
        rig.shell.onStop()
        val later = Lorecue::class.java.getDeclaredField("instance").apply { isAccessible = true }
        later.set(null, null)
        val again = Lorecue.get(RuntimeEnvironment.getApplication())
        again.sync.start()
        rig.waitFor("The question") { again.sync.notices.isNotEmpty() }
        assertEquals(listOf(item), again.sync.notices.map { it.itemId })
        assertEquals(3000.0, again.db.conflict(item)!!.server.time, 0.0)
    }

    /** A phone with the database of the first version keeps its positions and gets the new tables. */
    @Test
    fun anOlderDatabaseGoesOn() {
        val app: Context = RuntimeEnvironment.getApplication()
        Db(app, "old.db").use {
            it.record(item, 700.0, 1000.0, 5, null)
            it.writableDatabase.apply {
                execSQL("DROP TABLE conflicts")
                execSQL("DROP TABLE sent")
                execSQL("DROP TABLE files")
                execSQL(
                    "CREATE TABLE files(itemId TEXT NOT NULL, ino TEXT NOT NULL, idx INTEGER NOT NULL, size INTEGER NOT NULL, done INTEGER NOT NULL, " +
                        "complete INTEGER NOT NULL, path TEXT NOT NULL, PRIMARY KEY(itemId, ino))",
                )
                execSQL("INSERT INTO files VALUES('a', 'ino', 0, 10, 5, 0, '/x')")
                version = 1
            }
        }
        Db(app, "old.db").use { db ->
            assertEquals(700.0, db.progress(item)!!.time, 0.0)
            assertTrue(db.conflicts().isEmpty())
            assertEquals("nothing is known about the version", FileVersion(), db.files("a").single().version)
            db.saveConflict(Conflict(item, 700.0, ServerProgress(500.0, 1000.0, 9, false)))
            db.addSent(item, 650.0)
            assertEquals(listOf(650.0), db.sent(item))
            db.settle(item, ServerProgress(500.0, 1000.0, 9, false))
            assertTrue(db.conflicts().isEmpty())
            val p = db.progress(item)!!
            assertTrue("still to be written", p.dirty)
            assertEquals(500.0, p.baseTime!!, 0.0)
            db.saveConflict(Conflict(item, 700.0, ServerProgress(500.0, 1000.0, 9, false)))
            db.wipe()
            assertTrue(db.conflicts().isEmpty() && db.sent(item).isEmpty())
        }
        assertFalse(SQLiteDatabase.openDatabase(app.getDatabasePath("old.db").path, null, SQLiteDatabase.OPEN_READONLY).use { it.version } == 1)
    }
}
