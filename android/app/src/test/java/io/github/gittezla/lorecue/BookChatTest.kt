package io.github.gittezla.lorecue

import androidx.test.core.app.ApplicationProvider
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.ChatTurn
import io.github.gittezla.lorecue.core.ReadEntry
import io.github.gittezla.lorecue.data.BookChat
import io.github.gittezla.lorecue.data.ChatFailure
import io.github.gittezla.lorecue.data.ReadStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** Questions about a book, what goes to the server, what is kept and what happens on failures. */
@RunWith(RobolectricTestRunner::class)
class BookChatTest {
    private val sent = ArrayList<JSONObject>()
    private val jobs = ArrayList<() -> Unit>()
    private var reply: () -> String = { """{"answer":"The butler.","chapter":"One"}""" }
    private val store = ReadStore(ApplicationProvider.getApplicationContext(), { "" }, { ByteArray(0) }).apply {
        clear()
        setEntries(listOf(ReadEntry("k", "", "Sample", "", false, "a", 100, 1)))
    }
    private val chat = BookChat(store, { _, body -> sent += JSONObject(body); reply() }, { jobs += it }, { it() }, { 7L })

    private fun work() = jobs.toList().also { jobs.clear() }.forEach { it() }
    private fun history(o: JSONObject) = o.getJSONArray("history").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }

    @Test
    fun asksAndRemembers() {
        var calls = 0
        chat.listeners += { calls++ }
        assertFalse(chat.ask("k", "  ", 1))
        assertTrue(chat.ask("k", " Who is Poole? ", 40))
        assertEquals("Who is Poole?", chat.pending("k"))
        assertFalse("one question at a time", chat.ask("k", "And Lanyon?", 40))
        work()
        assertNull(chat.pending("k"))
        assertEquals(1, calls)
        assertEquals(ChatTurn("Who is Poole?", "The butler.", 40, "One", 7), chat.turns("k").single())
        assertEquals("Who is Poole?", sent[0].getString("question"))
        assertEquals(40, sent[0].getInt("sentence"))
        assertEquals(0, sent[0].getJSONArray("history").length())

        // The next question takes the conversation along, every answer with its position
        chat.ask("k", "Where does he work?", 45)
        work()
        assertEquals(listOf(40), history(sent[1]).map { it.getInt("sentence") })
        repeat(8) { chat.ask("k", "Question $it", 50); work() }
        assertEquals("the last few are enough", 6, history(sent.last()).size)
        assertEquals("Question 6", history(sent.last()).last().getString("question"))
        chat.clear("k")
        assertTrue(chat.turns("k").isEmpty())
    }

    /** Asked in chapter 9, then started over. The answer from chapter 9 must not come back through the conversation. */
    @Test
    fun answersFromFurtherOnStayAtHome() {
        chat.ask("k", "Who is Hyde really?", 90)
        work()
        chat.ask("k", "Who is Poole?", 20)
        work()
        chat.ask("k", "And Lanyon?", 20)
        work()
        assertEquals(20, sent[1].getInt("sentence"))
        assertTrue(history(sent[1]).isEmpty())
        assertEquals(listOf("Who is Poole?"), history(sent[2]).map { it.getString("question") })
        assertEquals(listOf(20), history(sent[2]).map { it.getInt("sentence") })
    }

    /** Whatever happens, a question never leaves without the position it was asked at. */
    @Test
    fun everyQuestionCarriesItsPosition() {
        for (at in listOf(0, 1, 57, 99)) {
            chat.ask("k", "Question at $at", at)
            work()
            assertTrue(sent.last().has("sentence"))
            assertEquals(at, sent.last().getInt("sentence"))
            assertTrue(history(sent.last()).all { it.getInt("sentence") <= at })
        }
    }

    @Test
    fun namesTheVersionOfTheText() {
        assertFalse(JSONObject(BookChat.request("q", 1, emptyList(), "")).has("version"))
        assertEquals("v7", JSONObject(BookChat.request("q", 1, emptyList(), "v7")).getString("version"))
    }

    @Test
    fun aLongQuestionIsCut() {
        chat.ask("k", "x".repeat(5000), 1)
        work()
        assertEquals(BookChat.QUESTION_MAX, sent[0].getString("question").length)
    }

    @Test
    fun keepsAFailedQuestion() {
        fun failed(e: Exception): ChatFailure? {
            reply = { throw e }
            chat.ask("k", "Who is Poole?", 1)
            assertNull("the old failure is gone once it runs again", chat.failure("k"))
            work()
            return chat.failure("k")
        }
        assertEquals(ChatFailure("Who is Poole?", ChatFailure.Kind.SERVER, "No AI provider is set up."), failed(ApiException(503, "No AI provider is set up.", "no_ai_key")))
        assertEquals(ChatFailure.Kind.OFFLINE, failed(IOException("timeout"))?.kind)
        assertEquals(ChatFailure.Kind.SIGN_IN, failed(io.github.gittezla.lorecue.core.AuthException("expired"))?.kind)
        reply = { "<html>" }
        chat.ask("k", "Who is Poole?", 1)
        work()
        assertEquals(ChatFailure.Kind.UNREADABLE, chat.failure("k")?.kind)
        assertTrue(chat.turns("k").isEmpty())
    }

    /** Somebody signs out while a question runs. Its answer is not on the phone afterwards. */
    @Test
    fun forgetsAfterSigningOut() {
        chat.ask("k", "Who is Poole?", 1)
        store.clear()
        work()
        assertTrue(chat.turns("k").isEmpty())
    }

    /** The same when somebody has signed in again and the book is back in the list. */
    @Test
    fun nothingOfTheOldAccountReachesTheNewOne() {
        reply = { throw IOException("gone") }
        chat.ask("k", "Old question?", 1)
        work()
        reply = { """{"answer":"The butler."}""" }
        chat.ask("k", "Who is Poole?", 1)
        chat.reset()
        assertNull(chat.pending("k"))
        assertNull(chat.failure("k"))
        assertTrue(chat.ask("k", "New question?", 1))
        work()
        assertEquals(listOf("New question?"), chat.turns("k").map { it.question })
        assertEquals("", chat.turns("k").single().chapter)
    }
}
