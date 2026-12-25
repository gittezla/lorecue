package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.AuthException
import io.github.gittezla.lorecue.data.ReadJson
import io.github.gittezla.lorecue.data.StorageFull
import io.github.gittezla.lorecue.net.AbsApi
import io.github.gittezla.lorecue.net.AbsJson
import io.github.gittezla.lorecue.net.DeviceInfo
import io.github.gittezla.lorecue.net.LoreApi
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
    private var full = false
    private val gone = HashSet<String>()
    private val seen = ArrayList<RecordedRequest>()

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()
    private fun url() = server.url("/").toString()

    private val api by lazy {
        AbsApi({ url() }, object : TokenStore {
            override fun load() = saved
            override fun save(tokens: Tokens?) { if (full && tokens != null) throw StorageFull() else saved = tokens }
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
        assertEquals(Tokens("new", "renew2", "u1", "sam", url().trimEnd('/')), saved)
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

    /** A redirect leads to an address nobody entered. Neither the password nor the tokens go there. */
    @Test
    fun nothingFollowsARedirect() {
        val other = MockWebServer().apply { start() }
        try {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(307).setHeader("Location", other.url(request.url.encodedPath).toString()).build()
            }
            assertEquals(SignInException.Problem.REFUSED, assertThrows(SignInException::class.java) { api.login(url(), "sam", "x") }.problem)
            assertThrows(AuthException::class.java) { api.allProgress() }
            assertTrue("the app can say that the server has moved", api.moved)
            assertTrue("the tokens stay", api.loggedIn)
            api.media.newCall(Request.Builder().url(api.coverUrl("a")).build()).execute().use { assertEquals(307, it.code) }
            assertEquals(0, other.requestCount)
        } finally {
            other.close()
        }
    }

    /** If the tokens cannot be stored the sign-in failed. Renewed ones count until the app closes. */
    @Test
    fun aFullStorageFailsTheSignInButNotTheRenewal() {
        full = true
        refresh = { json(fresh) }
        assertTrue(api.allProgress().isEmpty())
        assertEquals("old", saved?.access)
        assertTrue(api.loggedIn)
        full = false
        api.logout()
        full = true
        login = { json(fresh) }
        assertThrows(StorageFull::class.java) { api.login(url(), "sam", "x") }
        assertFalse(api.loggedIn)
    }

    /** One entry without a position does not hold up the other books. Without the whole list the answer does not count. */
    @Test
    fun oneUnreadablePositionDoesNotStopTheOthers() {
        val body = """{"mediaProgress":[{"libraryItemId":"a","currentTime":null},{"libraryItemId":"b","currentTime":12.5},{"currentTime":3}]}"""
        assertEquals(setOf("b"), AbsJson.allProgress(body).keys)
        assertThrows(org.json.JSONException::class.java) { AbsJson.allProgress("{}") }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = json("""{"libraryItemId":"a","currentTime":null}""")
        }
        assertThrows(ApiException::class.java) { api.getProgress("a") }
    }

    /** Ids from the server become file names. Whatever could lead out of the folder does not get in. */
    @Test
    fun strangeIdsAreRefused() {
        fun item(id: String, ino: String, ext: String) = """{"id":"$id","media":{"duration":1,"tracks":[{"ino":"$ino","metadata":{"ext":"$ext"}}]}}"""
        assertEquals(".mp3", AbsJson.item(item("a-1", "12", ".mp3")).tracks.single().ext)
        assertEquals(".bin", AbsJson.item(item("a-1", "12", "/../../x")).tracks.single().ext)
        for ((id, ino) in listOf("../away" to "12", "a-1" to "../../databases/x.db", "" to "1", "a" to "a/b")) {
            assertThrows("$id $ino", IllegalArgumentException::class.java) { AbsJson.item(item(id, ino, ".mp3")) }
        }
        val keys = ReadJson.entries("""{"books":[{"key":"e-1"},{"key":"../../shared_prefs/x"},{"key":""},{"title":"none"}]}""").map { it.key }
        assertEquals(listOf("e-1"), keys)
    }

    /** The app was ended after storing the tokens of a new server and before storing its address. The old server must not get them. */
    @Test
    fun tokensOfAnotherAddressAreNotUsed() {
        saved = Tokens("new", "renew", "u1", "sam", "https://other.example")
        assertFalse(api.loggedIn)
        assertThrows(AuthException::class.java) { api.allProgress() }
        assertTrue(seen.isEmpty())
    }

    /** Older versions stored no address. An update signs nobody out, and renewing keeps the address. */
    @Test
    fun tokensWithoutAnAddressStillCount() {
        assertTrue(api.loggedIn)
        saved = null
        login = { json(fresh.replace("\"new\"", "\"expired\"")) }
        refresh = { json(fresh) }
        api.login(url(), "sam", "x")
        api.allProgress()
        assertEquals("new", saved?.access)
        assertEquals(url().trimEnd('/'), saved?.server)
    }

    private fun signInAs(user: String, address: String = url()) {
        login = { json(fresh.replace("u1", user)) }
        api.login(address, user, "x")
    }

    /** A call of one account is on its way while another one signs in. It is not repeated with the new token. */
    @Test
    fun aCallIsNotRepeatedForSomebodyElse() {
        val arrived = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val normal = server.dispatcher
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.headers["Authorization"] == "Bearer old") {
                    arrived.countDown()
                    answer.await(5, TimeUnit.SECONDS)
                }
                return normal.dispatch(request)
            }
        }
        var problem: Throwable? = null
        val call = thread { problem = runCatching { api.patchProgress("book", 1.0, 2.0, 3) }.exceptionOrNull() }
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        signInAs("u2")
        answer.countDown()
        call.join()
        assertTrue("$problem", problem is AuthException)
        assertTrue(seen.none { it.method == "PATCH" && it.headers["Authorization"] == "Bearer new" })
        api.allProgress()
    }

    /** The new tokens are there a moment before the new address. The old server does not see them. */
    @Test
    fun theOldServerNeverSeesNewTokens() {
        MockWebServer().use { other ->
            other.start()
            other.enqueue(json(fresh))
            other.enqueue(json("{}"))
            api.login(other.url("/").toString(), "sam", "x")
            assertThrows(AuthException::class.java) { api.allProgress() }
            assertTrue(seen.none { it.headers["Authorization"] == "Bearer new" || it.url.encodedPath == "/auth/refresh" })
            other.takeRequest()
            // Signing out goes to the server the tokens are from
            api.logout()
            assertEquals("/logout", other.takeRequest(5, TimeUnit.SECONDS)?.url?.encodedPath)
        }
    }

    /** Signing in ends a sync, but not a question that costs money. */
    @Test
    fun signingInLeavesQuestionsAlone() {
        signInAs("u1")
        val arrived = CountDownLatch(1)
        val answer = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                answer.await(5, TimeUnit.SECONDS)
                return json("{\"answer\":\"The butler.\"}")
            }
        }
        val lore = LoreApi({ url().trimEnd('/') }, api)
        var said = ""
        val asking = thread { said = runCatching { lore.ask("k", "{}") }.getOrElse { "$it" } }
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        api.cancel()
        answer.countDown()
        asking.join()
        assertTrue(said, "butler" in said)
    }

    /** Only the Lorecue server itself can say that there is no backup. A proxy says 404 as well while the server restarts. */
    @Test
    fun aProxyDoesNotSayThatThereIsNoBackup() {
        signInAs("u1")
        var body = "<html>Not found</html>"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = json(body, 404)
        }
        val lore = LoreApi({ url().trimEnd('/') }, api)
        assertThrows(ApiException::class.java) { lore.backup() }
        body = """{"error":"not_found","message":"There is no backup yet."}"""
        assertNull(lore.backup())
    }
}
