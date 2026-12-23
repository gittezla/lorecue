package io.github.gittezla.lorecue

import androidx.test.core.app.ApplicationProvider
import io.github.gittezla.lorecue.Texts.Para
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import io.github.gittezla.lorecue.data.ReadStore
import io.github.gittezla.lorecue.data.TextLoader
import io.github.gittezla.lorecue.data.TextLoader.End
import io.github.gittezla.lorecue.data.TextLoader.Progress
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** All texts at once. What was fetched stays, and a server that is gone is not asked for every single book. */
@RunWith(RobolectricTestRunner::class)
class TextLoaderTest {
    private var listed = listOf("a", "b", "c")
    private val asked = ArrayList<String>()

    /** What the server does when it is asked for a text, before it answers. */
    private var onText: (String) -> Unit = {}
    private var listOnline = true
    private var free = 1_000_000_000L

    private val store = ReadStore(
        ApplicationProvider.getApplicationContext(),
        listSource = {
            if (!listOnline) throw IOException("gone")
            """{"books":[${listed.joinToString(",") { JSONObject().put("key", it).put("title", it).put("version", "v1").put("size", 1000).toString() }}]}"""
        },
        bookSource = { key ->
            asked += key
            onText(key)
            Texts.json(listOf(Para(listOf("One.", "Two."), null)), key = key, version = "v1", title = key).toByteArray()
        },
    )

    private val seen = ArrayList<Progress?>()
    private val ends = ArrayList<End>()
    private val loader = TextLoader(store, { free }, { it() }, { it() })

    @Before
    fun setUp() {
        store.clear()
        loader.listeners += { end -> if (end != null) ends += end else seen += loader.progress }
    }

    private fun here() = listed.filter { store.complete(it) }

    @Test
    fun fetchesEverythingAndCountsAlong() {
        loader.start()
        assertEquals(listOf("a", "b", "c"), here())
        assertEquals(listOf(Progress(0, 3), Progress(1, 3), Progress(2, 3), Progress(3, 3)), seen)
        assertEquals(listOf(End.DONE), ends)
        assertNull(loader.progress)

        // A second time only fetches what is new
        listed = listed + "d"
        loader.start()
        assertEquals(listOf("a", "b", "c", "d"), asked)
        assertEquals(listOf(End.DONE, End.DONE), ends)
    }

    @Test
    fun countsWhatIsMissing() {
        store.refreshList()
        store.prefetch("b")
        assertEquals(listOf("a" to 1000L, "c" to 1000L), store.missing().map { (e, bytes) -> e.key to bytes })
    }

    @Test
    fun stopsAtAServerThatIsGone() {
        onText = { if (it == "b") throw IOException("gone") }
        loader.start()
        assertEquals(listOf("a"), here())
        assertEquals("the third one is not tried", listOf("a", "b"), asked)
        assertEquals(listOf(End.OFFLINE), ends)

        listOnline = false
        loader.start()
        assertEquals(listOf(End.OFFLINE, End.OFFLINE), ends)

        onText = {}
        listOnline = true
        loader.start()
        assertEquals(listOf("a", "b", "c"), here())
    }

    @Test
    fun anExpiredSignInStopsToo() {
        onText = { throw AuthException("expired") }
        loader.start()
        assertEquals(listOf("a"), asked)
        assertEquals(listOf(End.OFFLINE), ends)
    }

    @Test
    fun oneBrokenTextDoesNotHoldUpTheOthers() {
        onText = { if (it == "b") throw ApiException(500, "broken") }
        loader.start()
        assertEquals(listOf("a", "c"), here())
        assertEquals(listOf(End.INCOMPLETE), ends)
    }

    @Test
    fun leavesSpaceOnThePhone() {
        free = 1000
        loader.start()
        assertTrue(asked.isEmpty())
        assertEquals(listOf(End.NO_SPACE), ends)
    }

    /** Stopping keeps the text on its way, removing all texts does not. */
    @Test
    fun canBeStopped() {
        onText = { if (it == "b") loader.stop() }
        loader.start()
        assertEquals(listOf("a", "b"), here())
        assertEquals(listOf("a", "b"), asked)
        assertNull(loader.progress)
        assertTrue("the user knows already", ends.isEmpty())

        onText = { loader.stop(discard = true) }
        loader.start()
        assertFalse(store.cached("c"))
        onText = {}
        loader.start()
        assertEquals(listOf("a", "b", "c"), here())
    }
}
