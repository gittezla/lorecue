package io.github.gittezla.lorecue

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.ServerProgress
import io.github.gittezla.lorecue.data.Db
import io.github.gittezla.lorecue.data.TokenVault
import io.github.gittezla.lorecue.net.Tokens
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The real database, where the tests of the sync only use a copy in memory. */
@RunWith(RobolectricTestRunner::class)
class StorageTest {
    private val db = Db(ApplicationProvider.getApplicationContext<Application>(), null)

    @After
    fun close() = db.close()

    /** Somebody signed out while a sync was running. An empty row would count as a synced position 0 later. */
    @Test
    fun aSyncThatEndsAfterDeletingCreatesNothing() {
        assertFalse(db.commitSynced("x", 3, ServerProgress(600.0, 3600.0, 1, false)))
        assertNull(db.progress("x"))
        // A book the phone never had anything for is something else
        assertTrue(db.commitSynced("y", 0, ServerProgress(0.0, 3600.0, 1, false)))
    }

    /** The entry in the history and the new position come together or not at all. */
    @Test
    fun aPositionFromTheServerIsAlwaysInTheHistory() {
        db.record("x", 600.0, 3600.0, 1, null)
        db.commitSynced("x", 1, ServerProgress(600.0, 3600.0, 1, false))
        db.writableDatabase.execSQL("ALTER TABLE history RENAME TO away")
        assertThrows(SQLiteException::class.java) { db.adoptServer("x", 1, ServerProgress(2400.0, 3600.0, 2, false), 5) }
        assertEquals(600.0, db.progress("x")!!.time, 0.0)
        db.writableDatabase.execSQL("ALTER TABLE away RENAME TO history")
        assertTrue(db.adoptServer("x", 1, ServerProgress(2400.0, 3600.0, 2, false), 5))
        assertEquals(2400.0, db.progress("x")!!.time, 0.0)
        val noted = db.history("x").single { it.note == Note.FROM_SERVER }
        assertEquals(600.0, noted.fromTime!!, 0.0)
        assertEquals(2400.0, noted.time, 0.0)
        // Without a position of its own there is nothing to go back to
        assertTrue(db.adoptServer("new", 0, ServerProgress(100.0, 3600.0, 2, false), null))
        assertTrue(db.history("new").isEmpty())
    }

    /** Signing in again helps when the key store has lost its key. The old sign-in is gone, and the app does not crash. */
    @Test
    fun aBrokenKeyIsReplaced() {
        TestKeyStore.install()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tokens = Tokens("a", "b", "u1", "sam", "https://books.example.com")
        TokenVault(app).save(tokens)
        assertEquals(tokens, TokenVault(app).load())
        TestKeyStore.spoil()
        assertNull(TokenVault(app).load())
        TokenVault(app).save(tokens)
        assertEquals(tokens, TokenVault(app).load())
    }

    /** A full phone. The backup was not restored, so nothing says that it was, and it is offered again. */
    @Test
    fun aFailedRestoreIsNoSuccess() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val full = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val real = super.getSharedPreferences(name, mode)
                return object : android.content.SharedPreferences by real {
                    override fun edit(): android.content.SharedPreferences.Editor {
                        val e = real.edit()
                        return object : android.content.SharedPreferences.Editor by e {
                            override fun putString(key: String?, value: String?) = apply { e.putString(key, value) }
                            override fun remove(key: String?) = apply { e.remove(key) }
                            override fun commit(): Boolean { e.commit(); return false }
                        }
                    }
                }
            }
        }
        val store = io.github.gittezla.lorecue.data.ReadStore(full, { "" }, { ByteArray(0) })
        val book = io.github.gittezla.lorecue.core.BackupBook(io.github.gittezla.lorecue.core.ReadMark(80, 500))
        org.junit.Assert.assertThrows(io.github.gittezla.lorecue.data.StorageFull::class.java) { store.restore(io.github.gittezla.lorecue.core.Backup(mapOf("e-1" to book))) }
    }
}
