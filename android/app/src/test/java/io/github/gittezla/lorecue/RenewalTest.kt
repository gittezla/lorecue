package io.github.gittezla.lorecue

import androidx.test.core.app.ApplicationProvider
import io.github.gittezla.lorecue.Texts.para
import io.github.gittezla.lorecue.core.ChatTurn
import io.github.gittezla.lorecue.data.BookChat
import io.github.gittezla.lorecue.data.ChatFailure
import io.github.gittezla.lorecue.data.ReadStore
import io.github.gittezla.lorecue.net.AbsApi
import io.github.gittezla.lorecue.net.DeviceInfo
import io.github.gittezla.lorecue.net.LoreApi
import io.github.gittezla.lorecue.net.TokenStore
import io.github.gittezla.lorecue.net.Tokens
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Lorecue server has processed the text again and refuses sentence numbers of the old version with 409. The
 * server here keeps to docs/api.md.
 */
@RunWith(RobolectricTestRunner::class)
class RenewalTest {
    private val server = MockWebServer()
    private val asked = ArrayList<String>()

    /** The version of the text, and the one in the list, which may lag behind. */
    private var version = "v1"
    private var listed: String? = null
    private var error: MockResponse? = null

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                asked += path
                if (request.headers["Authorization"] != "Bearer a") return json("{}", 401)
                return when (path) {
                    "/v1/books" -> json("""{"features":{"ask":true},"books":[{"key":"k","title":"Sample","version":"${listed ?: version}","sentences":3}]}""")
                    "/v1/books/k/text" -> json(Texts.json(listOf(para("One.", "Two.", "Three.")), version = version, title = "Sample $version"))
                    "/v1/books/k/ask" -> error ?: JSONObject(request.body!!.utf8()).let { o ->
                        if (o.optString("version", version) != version) json("""{"error":"stale","message":"The text has changed."}""", 409)
                        else json("""{"answer":"The butler.","chapter":"One"}""")
                    }
                    else -> json("""{"error":"not_found","message":"Not here."}""", 404)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private val api by lazy {
        val url = server.url("/").toString().trimEnd('/')
        val abs = AbsApi({ "http://127.0.0.1:9" }, object : TokenStore {
            override fun load() = Tokens("a", "b", "u", "sam")
            override fun save(tokens: Tokens?) = Unit
        }, { DeviceInfo("g", "h", "m", 34, "0") }, { url }) { null }
        LoreApi({ url }, abs)
    }
    private val store by lazy {
        ReadStore(ApplicationProvider.getApplicationContext(), { api.books() }, { api.book(it) }).apply {
            clear()
            assertTrue(refreshList())
        }
    }
    private val chat by lazy { BookChat(store, { key, body -> api.ask(key, body) }, { it() }, { it() }) }

    /** The reader is open. It keeps its version, the question stays, and after opening the book again it goes through. */
    @Test
    fun aQuestionSurvivesTheNewVersion() {
        store.setChat("k", BookChat.format(listOf(ChatTurn("Earlier?", "Yes.", 1, "One", 1))))
        assertEquals("Sample v1", store.open("k")?.title)
        version = "v2"
        assertTrue(chat.ask("k", "Who is Poole?", 1))
        assertEquals(ChatFailure("Who is Poole?", 1, ChatFailure.Kind.REOPEN), chat.failure("k"))
        assertNull(chat.pending("k"))
        assertEquals(listOf("Earlier?"), chat.turns("k").map { it.question })
        assertEquals("v1", store.version("k"))
        assertEquals("Sample v1", store.loadLocal("k")?.title)

        // The new text is ready and is not fetched a second time
        store.close("k")
        assertEquals("Sample v2", store.open("k")?.title)
        assertEquals(2, asked.count { it == "/v1/books/k/text" })
        chat.ask("k", "Who is Poole?", 1)
        assertNull(chat.failure("k"))
        assertEquals("The butler.", chat.turns("k").last().answer)
    }

    @Test
    fun withoutAnOpenReaderTheTextIsReplacedAtOnce() {
        store.load("k")
        version = "v2"
        chat.ask("k", "Who?", 1)
        assertEquals(ChatFailure.Kind.RENEWED, chat.failure("k")?.kind)
        assertEquals("v2", store.version("k"))
        chat.ask("k", "Who?", 1)
        assertNull(chat.failure("k"))
    }

    /** The list still names the old version, so there is nothing to fetch yet. */
    @Test
    fun waitsWhileTheServerIsStillWorking() {
        store.load("k")
        listed = "v1"
        version = "v2"
        chat.ask("k", "Who?", 1)
        assertEquals(ChatFailure.Kind.LATER, chat.failure("k")?.kind)
        assertEquals(1, asked.count { it == "/v1/books/k/text" })
    }

    /** Everything else shows the sentence of the server and fetches nothing. */
    @Test
    fun otherErrorsSpeakForThemselves() {
        store.load("k")
        for ((code, reason) in listOf(503 to "no_ai_key", 429 to "budget_reached", 502 to "provider_error")) {
            error = json("""{"error":"$reason","message":"A sentence about $reason."}""", code)
            chat.ask("k", "Who?", 1)
            assertEquals(ChatFailure("Who?", 1, ChatFailure.Kind.SERVER, "A sentence about $reason."), chat.failure("k"))
        }
        assertEquals(1, asked.count { it == "/v1/books" })
        assertNull("no backup yet is no failure", api.backup())
    }
}
