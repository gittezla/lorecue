package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import io.github.gittezla.lorecue.net.AbsApi
import io.github.gittezla.lorecue.net.AbsJson
import io.github.gittezla.lorecue.net.DeviceInfo
import io.github.gittezla.lorecue.net.SignInException
import io.github.gittezla.lorecue.net.TokenStore
import io.github.gittezla.lorecue.net.Tokens
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Signing in and renewing tokens against a server on this machine. The tokens are made up. */
class AbsApiTest {
    private val server = MockWebServer()
    private var saved: Tokens? = Tokens("old", "renew", "u1", "sam")
    private var refresh: () -> MockResponse = { json("{}") }
    private var login: () -> MockResponse = { json("{}") }
    private val gone = HashSet<String>()
    private val seen = ArrayList<RecordedRequest>()

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()
    private fun url() = server.url("/").toString()

    private val api by lazy {
        AbsApi({ url() }, object : TokenStore {
            override fun load() = saved
            override fun save(tokens: Tokens?) { saved = tokens }
        }, { DeviceInfo("g", "h", "m", 34, "0") }) { null }
    }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(seen) { seen += request }
                val path = request.url.encodedPath
                return when {
                    path == "/auth/refresh" -> refresh()
                    path == "/login" -> login()
                    path == "/logout" -> json("{}")
                    request.headers["Authorization"] != "Bearer new" -> json("", 401)
                    path.startsWith("/api/items/") -> if (path.substringAfterLast('/') in gone) json("Not found", 404) else json("{}", if (path.endsWith("broken")) 500 else 200)
                    else -> json("""{"mediaProgress":[]}""")
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private val fresh = """{"user":{"id":"u1","username":"sam","accessToken":"new","refreshToken":"renew2"}}"""

    @Test
    fun signsInAndKeepsOnlyTokens() {
        saved = null
        login = { json(fresh) }
        api.login(url(), "sam", "a password")
        assertTrue(api.loggedIn)
        assertEquals(Tokens("new", "renew2", "u1", "sam"), saved)
        val request = seen.single()
        assertEquals("true", request.headers["x-return-tokens"])
        assertEquals("a password", JSONObject(request.body!!.utf8()).getString("password"))
        assertFalse("the password is not kept", "a password" in saved.toString())
    }

    @Test
    fun saysWhySigningInFailed() {
        saved = null
        fun problem(answer: MockResponse): SignInException.Problem {
            login = { answer }
            return assertThrows(SignInException::class.java) { api.login(url(), "sam", "x") }.problem
        }
        assertEquals(SignInException.Problem.WRONG_PASSWORD, problem(json("Unauthorized", 401)))
        assertEquals(SignInException.Problem.TOO_MANY_TRIES, problem(json("", 429)))
        assertEquals(SignInException.Problem.REFUSED, problem(json("", 500)))
        assertEquals("a server without tokens for apps", SignInException.Problem.OLD_SERVER, problem(json("""{"user":{"id":"u1"}}""")))
        assertFalse(api.loggedIn)
    }

    /** A proxy in front answers with a web page. That is a network failure and no crash on OkHttp's thread. */
    @Test
    fun aBrokenRenewalIsANetworkFailure() {
        for (body in listOf("<html>Please wait</html>", "{}", """{"user":{}}""")) {
            refresh = { json(body) }
            assertThrows(body, IOException::class.java) { api.allProgress() }
            assertTrue("stays signed in", api.loggedIn)
        }
        refresh = { json(fresh) }
        assertTrue(api.allProgress().isEmpty())
        assertEquals("renew2", saved?.refresh)
    }

    @Test
    fun aRevokedSignInIsNoticed() {
        refresh = { json("", 401) }
        assertThrows(AuthException::class.java) { api.allProgress() }
        assertFalse(api.loggedIn)
        assertNull(saved)
    }

    /** Streaming and downloads in the background only catch an IOException. */
    @Test
    fun aBrokenRenewalReachesTheCallbackOfOkHttp() {
        refresh = { json("<html>") }
        val done = CountDownLatch(1)
        var failure: IOException? = null
        api.media.newCall(Request.Builder().url(api.coverUrl("a")).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { failure = e; done.countDown() }
            override fun onResponse(call: Call, response: Response) { response.close(); done.countDown() }
        })
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertTrue(failure!!.message!!.startsWith("Renewing the token failed"))
    }

    @Test
    fun signingOutDuringARenewalLeavesNoTokens() {
        val asked = CountDownLatch(1)
        refresh = { asked.countDown(); Thread.sleep(400); json(fresh) }
        val call = thread { runCatching { api.allProgress() } }
        assertTrue(asked.await(10, TimeUnit.SECONDS))
        api.logout()
        call.join(10_000)
        assertFalse(api.loggedIn)
        assertNull(saved)
    }

    /** Whatever an answer points to, the token only goes to the servers the user entered. */
    @Test
    fun tokensStayWithTheirServers() {
        val other = MockWebServer().apply { start() }
        other.enqueue(json("{}"))
        api.media.newCall(Request.Builder().url(other.url("/file")).build()).execute().close()
        assertNull(other.takeRequest().headers["Authorization"])
        other.close()
    }

    @Test
    fun onlyAClearNoMeansTheBookIsGone() {
        refresh = { json(fresh) }
        gone += "missing"
        assertTrue(api.hasItem("there"))
        assertFalse(api.hasItem("missing"))
        assertThrows(ApiException::class.java) { api.hasItem("broken") }
    }

    /** The list names the state of the server and leaves out items without files. E-books without audio belong to it. */
    @Test
    fun readsTheLibrary() {
        val books = AbsJson.items("""{"results":[
            {"id":"a","libraryId":"lib","mediaType":"book","addedAt":5,"updatedAt":1797094821000,"isMissing":false,"media":{"duration":3600,"metadata":{"title":"Here","authorName":"A"}}},
            {"id":"b","libraryId":"lib","mediaType":"book","addedAt":5,"updatedAt":7,"isMissing":true,"media":{"duration":3600,"metadata":{"title":"Deleted","authorName":"A"}}},
            {"id":"c","libraryId":"lib","mediaType":"book","addedAt":5,"updatedAt":7,"media":{"duration":0,"ebookFormat":"epub","metadata":{"title":"Text","authorName":null}}},
            {"id":"d","libraryId":"lib","mediaType":"podcast","addedAt":5,"updatedAt":7,"media":{"metadata":{"title":"Podcast"}}}]}""")
        assertEquals(listOf("a", "c"), books.map { it.id })
        assertEquals(1797094821000, books[0].changedAt)
        assertFalse(books[0].ebook)
        assertTrue(books[1].ebook)
        assertFalse(books[1].hasAudio)
        assertEquals("", books[1].author)
    }
}
