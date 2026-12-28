package io.github.gittezla.lorecue

import android.app.Notification
import android.app.NotificationManager
import android.content.SharedPreferences
import android.graphics.Bitmap
import io.github.gittezla.lorecue.core.ChatTurn
import io.github.gittezla.lorecue.core.Note
import io.github.gittezla.lorecue.core.ReadJump
import io.github.gittezla.lorecue.core.ServerProgress
import io.github.gittezla.lorecue.core.SyncEvent
import io.github.gittezla.lorecue.core.TimeText
import io.github.gittezla.lorecue.data.BackupJson
import io.github.gittezla.lorecue.data.BookChat
import io.github.gittezla.lorecue.data.KeyStoreTrouble
import io.github.gittezla.lorecue.data.Prefs
import io.github.gittezla.lorecue.data.ReadJson
import io.github.gittezla.lorecue.data.ReadStore
import io.github.gittezla.lorecue.data.TokenVault
import io.github.gittezla.lorecue.net.Tokens
import io.github.gittezla.lorecue.ui.HistoryScreen
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/** What a second look at the app found: changing the account, a full storage, and a text change that breaks off. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
class SecondLookTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val item = DemoText.ITEM

    /** While [step] runs no settings can be stored, as with a full phone. */
    private fun fullStorage(step: () -> Unit) {
        val dir = File(context.dataDir, "shared_prefs")
        assertTrue(dir.setWritable(false))
        try {
            step()
        } finally {
            dir.setWritable(true)
        }
    }

    private fun ScreenRig.said(id: Int) = ShadowToast.getTextOfLatestToast() == shell.resources.getString(id)

    private fun ScreenRig.refuse(table: String) = listOf("INSERT", "UPDATE").forEach {
        lorecue.db.writableDatabase.execSQL("CREATE TRIGGER full_${table}_$it BEFORE $it ON $table BEGIN SELECT RAISE(ABORT, 'full'); END")
    }

    private fun ScreenRig.accept(table: String) = listOf("INSERT", "UPDATE").forEach { lorecue.db.writableDatabase.execSQL("DROP TRIGGER full_${table}_$it") }

    // ---- Changing the account ----

    /** What the app only remembers belongs to the account too. A book that was gone for the old one would never be synced for the next. */
    @Test
    fun nothingInMemoryStaysWithTheNextAccount() = ScreenRig().use { rig ->
        val app = rig.lorecue
        @Suppress("UNCHECKED_CAST")
        (app.engine.javaClass.getDeclaredField("goneItems").apply { isAccessible = true }.get(app.engine) as MutableSet<String>) += item
        app.sync.notices += SyncEvent.Adopted(item, 100.0, 900.0, 1, false)
        // Heard while the storage was full, so it is only in memory
        rig.refuse("heard")
        app.recorder.onPlay(item, 10.0)
        Thread.sleep(30)
        android.os.SystemClock.setCurrentTimeMillis(android.os.SystemClock.uptimeMillis() + 5000)
        assertTrue(runCatching { app.recorder.onTick(item, 15.0, 1000.0) }.isFailure)
        rig.accept("heard")
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.notify(7, Notification.Builder(context, "notices").setSmallIcon(R.drawable.ic_notification).setContentTitle("A book").build())
        nm.notify(8, Notification.Builder(context, "other").setSmallIcon(R.drawable.ic_notification).build())

        thread { app.signOut() }.join()
        rig.settle()
        assertTrue(app.engine.gone.isEmpty())
        assertTrue(app.sync.notices.isEmpty())
        assertEquals(listOf(8), nm.activeNotifications.map { it.id })
        app.recorder.onPlay("next", 0.0)
        app.recorder.onTick("next", 0.0, 1000.0)
        assertTrue(app.db.heardDays().toString(), app.db.heardDays().values.all { it < 1.0 })
    }

    /** A cover and a text were on their way while somebody signed out. They arrive for nobody. */
    @Test
    fun whatArrivesAfterSigningOutIsNotKept() = ScreenRig().use { rig ->
        val covers = rig.lorecue.covers
        val image = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        covers.file("late").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        var done = false
        val lock = covers.javaClass.getDeclaredField("missing").apply { isAccessible = true }.get(covers)!!
        synchronized(lock) {
            covers.load("late") { done = true }
            // It has read the file by now and is about to keep it
            Thread.sleep(500)
            covers.clear()
        }
        rig.waitFor("The cover") { done }
        assertNull(covers.ready("late"))

        version = "v1"
        var fetched = 0
        lateinit var s: ReadStore
        s = ReadStore(
            context,
            { JSONObject().put("books", JSONArray().put(JSONObject().put("key", "k").put("title", "Sample").put("version", version))).toString() },
            { fetched++; text().also { if (fetched == 2) s.clear() } },
        )
        s.refreshList()
        s.open("k")
        version = "v2"
        s.renew("k")
        assertEquals(2, fetched)
        s.refreshList()
        s.load("k")
        assertEquals("fetched for the new account and not left over", 3, fetched)
    }

    // ---- A full storage ----

    @Test
    fun aPlaceFromTheHistoryIsOnlySetWhenItWasStored() = ScreenRig().use { rig ->
        rig.lorecue.db.record(item, 1200.0, DemoText.DURATION, System.currentTimeMillis(), null)
        rig.lorecue.db.addHistory(item, 5, 600.0, null, Note.PAUSED)
        rig.open { HistoryScreen(it, item, "A book") }
        rig.waitFor("The history") { TimeText.clock(600.0) in rig.texts() }
        rig.refuse("progress")
        rig.tap(TimeText.clock(600.0))
        assertTrue(ShadowToast.getTextOfLatestToast(), rig.said(R.string.play_not_saved))
        assertEquals(1200.0, rig.lorecue.db.progress(item)!!.time, 0.0)
        rig.accept("progress")
        // Only the history has no room. The position is set, and that is what it says
        rig.refuse("history")
        rig.tap(TimeText.clock(600.0))
        assertTrue(ShadowToast.getTextOfLatestToast(), rig.said(R.string.moved_without_history))
        assertEquals(600.0, rig.lorecue.db.progress(item)!!.time, 0.0)
        rig.accept("history")
        rig.lorecue.db.record(item, 1200.0, DemoText.DURATION, System.currentTimeMillis(), null)
        rig.tap(TimeText.clock(600.0))
        assertEquals(rig.shell.resources.getString(R.string.history_moved, TimeText.clock(600.0)), ShadowToast.getTextOfLatestToast())
    }

    /** "Undo" did not work, so it is still there. */
    @Test
    fun aNoticeStaysUntilItsAnswerWasStored() = ScreenRig().use { rig ->
        val undo = rig.shell.resources.getString(R.string.undo)
        rig.lorecue.db.record(item, 1200.0, DemoText.DURATION, System.currentTimeMillis(), null)
        rig.server.reachable = false
        rig.lorecue.sync.notices += SyncEvent.Adopted(item, 100.0, 1200.0, 1, false)
        rig.open { HistoryScreen(it, item, "A book") }
        rig.waitFor("The notice") { undo in rig.texts() }
        rig.refuse("progress")
        rig.tap(undo)
        assertTrue(undo in rig.texts() && rig.said(R.string.play_not_saved))
        rig.accept("progress")
        rig.tap(undo)
        assertFalse(undo in rig.texts())
        assertEquals(100.0, rig.lorecue.db.progress(item)!!.time, 0.0)

        // The same for a question. The answer has to reach the phone before the question goes
        val seen = ServerProgress(3000.0, DemoText.DURATION, 9, false)
        val keep = rig.shell.resources.getString(R.string.notice_keep_phone)
        rig.lorecue.db.saveConflict(io.github.gittezla.lorecue.core.Conflict(item, 100.0, seen))
        rig.lorecue.sync.notices += SyncEvent.Conflict(item, 100.0, seen)
        rig.open { HistoryScreen(it, item, "A book") }
        rig.refuse("progress")
        rig.tap(keep)
        assertTrue(keep in rig.texts() && rig.said(R.string.answer_not_saved))
        rig.accept("progress")
        rig.tap(keep)
        assertFalse(keep in rig.texts())
        assertNull(rig.lorecue.db.conflict(item))
    }

    @Test
    fun whatIsOnlyInMemoryIsNoticed() {
        val prefs = Prefs(context)
        val s = store()
        assertTrue(prefs.setAside("a", 1) && s.flush())
        fullStorage {
            assertFalse(prefs.setAside("b", 2))
            s.toggleBookmark("k", 3)
            s.setPosition("k", 4)
            assertFalse(s.flush())
        }
        assertTrue(s.flush())
        assertTrue(File(context.dataDir, "shared_prefs/reading.xml").readText().let { "marks.k" in it && "pos.k" in it })
    }

    /** The key store fails for a moment. That is no reason to throw the key away. */
    @Test
    fun aShortFailureKeepsTheKey() {
        TestKeyStore.install()
        val tokens = Tokens("a", "b", "u1", "sam", "https://books.example.com")
        TokenVault(context).save(tokens)
        val key = TestKeyStore.key()
        TestKeyStore.failures = 1
        TokenVault(context).save(tokens.copy(access = "c"))
        assertEquals(key, TestKeyStore.key())
        assertEquals("c", TokenVault(context).load()?.access)
        // Twice in a row counts as broken. A new key takes over, and the tokens can be read
        TestKeyStore.failures = 2
        TokenVault(context).save(tokens.copy(access = "d"))
        assertFalse(key == TestKeyStore.key())
        assertEquals("d", TokenVault(context).load()?.access)
        // It does not work at all. That is not a problem of the network, and the screen says so
        TestKeyStore.failures = 100
        try {
            assertThrows(KeyStoreTrouble::class.java) { TokenVault(context).save(tokens) }
        } finally {
            TestKeyStore.failures = 0
        }
    }

    // ---- A new version of a text ----

    private val before = listOf("Preface.", "Thanks.", "The harbour lay still.", "Mara came on board.", "The captain was silent.", "Orlo counted the crates.", "Then came the flood.", "Nobody spoke.")
    private val after = before.drop(2) + listOf("The ship was gone.", "Only the bell remained.", "It rang until morning.", "Then it was quiet.")
    private var version = "v1"

    private fun text() = Texts.json(listOf(Texts.Para(if (version == "v1") before else after)), version = version).toByteArray()

    private fun store() = ReadStore(
        context,
        { JSONObject().put("books", JSONArray().put(JSONObject().put("key", "k").put("title", "Sample").put("version", version))).toString() },
        { text() },
    )

    private fun turn(until: Int, at: Long) = ChatTurn("Who?", "She.", until, "One", at)

    /**
     * The app ends right after the new text is there and before position, limit and conversation were converted. The new text is
     * longer. What was asked at the end of the old one stays behind the end of the new one.
     */
    @Test
    fun anInterruptedTextChangeKeepsTheLimits() {
        for (end in listOf(false, true)) {
            version = "v1"
            val s = store()
            s.clear()
            s.refreshList()
            s.load("k")
            s.setPosition("k", if (end) before.size else 5, at = 77)
            s.setJump("k", ReadJump(5, 3, 1))
            // As older versions stored it, without the wording
            s.setChat("k", BookChat.format(listOf(turn(4, 9), turn(before.size, 10))))
            version = "v2"
            s.refreshList()
            // Once the limit is noted with its wording, a folder takes the place of the text. Everything before that still works
            val file = File(context.filesDir, "texts/k.json.gz")
            val sp = context.getSharedPreferences("reading", 0)
            val stop = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "jump.k" && file.isFile) {
                    file.delete()
                    File(file, "x").mkdirs()
                }
            }
            sp.registerOnSharedPreferenceChangeListener(stop)
            assertTrue(runCatching { s.save("k", text(), "v2") }.isFailure)
            sp.unregisterOnSharedPreferenceChangeListener(stop)
            assertTrue("it broke off before the text", file.isDirectory)
            // And now as if it had happened right after the text
            file.deleteRecursively()
            GZIPOutputStream(file.outputStream()).use { it.write(text()) }

            // Without a network nothing is fetched. The numbers still have to fit the text that is shown
            val reading = context.getSharedPreferences("reading", 0)
            val left = reading.all.toMap()
            val chat = File(context.filesDir, "texts/k.questions.json")
            val asked = chat.readText()
            val offline = ReadStore(context, { throw IOException("gone") }, { throw IOException("gone") })
            repeat(2) {
                assertEquals(after.size, offline.open("k")?.sentences?.size)
                assertEquals(if (end) after.size else 3, offline.position("k")?.sentence)
                assertEquals(ReadJump(3, 1, 1), offline.jump("k"))
                assertEquals(listOf(2, after.size), BookChat.parse(offline.chat("k")).map { it.until })
            }
            reading.edit().clear().apply { left.forEach { (k, v) -> if (v is String) putString(k, v) else if (v is Int) putInt(k, v) } }.commit()
            chat.writeText(asked)

            val again = store()
            again.refreshList()
            assertEquals("v1", again.version("k"))
            again.load("k")
            assertEquals("v2", again.version("k"))
            assertEquals(if (end) after.size else 3, again.position("k")?.sentence)
            assertEquals(ReadJump(3, 1, 1), again.jump("k"))
            assertEquals(listOf(2, after.size), BookChat.parse(again.chat("k")).map { it.until })
        }
    }

    /** A backup made with the old version comes back on another phone, before or after its text. */
    @Test
    fun questionsFromABackupFollowTheText() {
        val s = store()
        s.clear()
        s.refreshList()
        s.load("k")
        assertTrue(s.appendTurn("k", turn(5, 9), 60, s.generation))
        assertTrue(s.appendTurn("k", turn(before.size, 10), 60, s.generation))
        s.setPosition("k", 6)
        val saved = BackupJson.parse(JSONObject(BackupJson.format(s.backup()).toString()))
        version = "v2"
        for (textFirst in listOf(false, true)) {
            s.clear()
            s.refreshList()
            if (textFirst) s.load("k")
            s.restore(saved)
            s.load("k")
            assertEquals(listOf(3, after.size), BookChat.parse(s.chat("k")).map { it.until })
            assertEquals("the sixth of ten sentences is not the end", 4, s.position("k")?.sentence)
        }
    }

    // ---- Incomplete answers ----

    /** A chapter that does not say where it ends waits for the end of the book. */
    @Test
    fun aChapterWithoutItsEndWaitsForTheEnd() {
        val lore = ReadJson.knowledge(
            """{"key":"k","textVersion":"v1","chapters":[{"index":0,"title":"One","from":0,"until":100,"summary":"a"},{"index":1,"title":"Two","from":100,"summary":"b"},
            {"index":2,"title":"Three","from":200,"until":null,"summary":"c"},{"index":3,"title":"Four","from":250,"until":40,"summary":"d"},{"index":4,"title":"Five","until":999,"summary":"e"}]}""",
            300,
        )
        assertTrue(lore.read(0).isEmpty())
        assertEquals(listOf("One"), lore.read(299).map { it.title })
        assertEquals(5, lore.read(300).size)
    }
}
