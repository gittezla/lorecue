package io.github.gittezla.lorecue

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.Track
import io.github.gittezla.lorecue.data.FileRow
import io.github.gittezla.lorecue.data.FileVersion
import io.github.gittezla.lorecue.data.TokenVault
import io.github.gittezla.lorecue.download.Downloads
import io.github.gittezla.lorecue.download.condition
import io.github.gittezla.lorecue.download.contentRange
import io.github.gittezla.lorecue.download.sameVersion
import io.github.gittezla.lorecue.net.Tokens
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Downloads from start to end, with the real worker, WorkManager and database against a small file server. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [36])
class DownloadTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val web = MockWebServer()
    private lateinit var lorecue: Lorecue

    private class Asked(val range: String?, val ifRange: String?, val token: String?)

    private val asked = CopyOnWriteArrayList<Asked>()

    // What the server has right now
    @Volatile
    private var bytes = Random(1).nextBytes(SIZE)

    @Volatile
    private var headers = mapOf("ETag" to "\"one\"")

    /** The connection breaks after about half of the file. */
    @Volatile
    private var breaks = false

    /** A server that sends the rest without looking at If-Range. */
    @Volatile
    private var careless = false

    /** Moves the start of a partial answer. */
    @Volatile
    private var shift = 0

    @Volatile
    private var slow = false

    /** The size the list of tracks names, if it is not the real one, and an answer other than the file. */
    @Volatile
    private var listed = 0L

    @Volatile
    private var status = 0

    /** What comes in place of the details of the book. */
    @Volatile
    private var details: String? = null

    private fun file(r: RecordedRequest): MockResponse {
        val range = r.headers["Range"]
        val ifRange = r.headers["If-Range"]
        asked += Asked(range, ifRange, r.headers["Authorization"])
        if (status != 0) return MockResponse.Builder().code(status).build()
        val now = bytes
        val b = MockResponse.Builder()
        headers.forEach { (name, value) -> b.setHeader(name, value) }
        val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
        if (from != null && (careless || ifRange in headers.values)) {
            if (from >= now.size) return b.code(416).build()
            val start = from + shift
            b.code(206).setHeader("Content-Range", "bytes $start-${now.size - 1}/${now.size}").body(Buffer().write(now, start, now.size - start))
        } else {
            b.body(Buffer().write(now))
        }
        if (breaks) b.onResponseBody(SocketEffect.CloseSocket())
        if (slow) b.throttleBody(20_000, 200, TimeUnit.MILLISECONDS)
        return b.build()
    }

    private fun item(): JSONObject = JSONObject().put("id", "a").put("libraryId", "lib").put("mediaType", "book").put("addedAt", 1).put("updatedAt", 2).put(
        "media",
        JSONObject().put("duration", 100.0).put("metadata", JSONObject().put("title", "Dracula").put("authorName", "Bram Stoker")).put(
            "tracks",
            JSONArray().put(JSONObject().put("ino", "1").put("startOffset", 0).put("duration", 100.0).put("mimeType", "audio/mpeg").put("metadata", JSONObject().put("ext", ".mp3").put("size", if (listed > 0) listed else bytes.size))),
        ).put("chapters", JSONArray()),
    )

    private val book = Book("a", "lib", "Dracula", "Bram Stoker", "", "", 100.0, 1, listOf(Track(0, "1", 0.0, 100.0, "audio/mpeg", ".mp3", SIZE.toLong())), emptyList())

    @Before
    fun start() {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/items/a/file/1" -> file(request)
                "/api/items/a" -> MockResponse.Builder().body(details ?: item().toString()).build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
        web.start()
        TestKeyStore.install()
        startWork()
        instance().set(null, null)
        val app = context
        app.getSharedPreferences("settings", 0).edit().putString("userId", "user-1").putString("serverUrl", address()).commit()
        TokenVault(app).save(Tokens("access-1", "refresh", "user-1", "sam"))
        lorecue = Lorecue.get(app)
        lorecue.db.saveBook(book)
    }

    @After
    fun stop() {
        lorecue.downloads.stopAll()
        web.close()
        instance().set(null, null)
    }

    /** Only the app starts WorkManager by itself. The one of the test before is gone with its database. */
    private fun startWork() {
        for (name in listOf("sDelegatedInstance", "sDefaultInstance")) {
            Class.forName("androidx.work.impl.WorkManagerImpl").getDeclaredField(name).apply { isAccessible = true }.set(null, null)
        }
        WorkManager.initialize(context, Configuration.Builder().setDefaultProcessName(Application.getProcessName()).setExecutor(Executors.newFixedThreadPool(2)).build())
    }

    /** Downloads wait for a network, and off the device nobody says that there is one. A request never wants LOCAL_NETWORK. */
    private fun online() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        for (c in (0..NetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED) - NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK) shadowOf(caps).addCapability(c)
        val network = checkNotNull(cm.activeNetwork)
        shadowOf(cm).setNetworkCapabilities(network, caps)
        shadowOf(cm).networkCallbacks.toList().forEach {
            it.onCapabilitiesChanged(network, caps)
            it.onBlockedStatusChanged(network, false)
        }
    }

    private fun instance() = Lorecue::class.java.getDeclaredField("instance").apply { isAccessible = true }

    private fun address() = web.url("/").toString().trimEnd('/')

    private fun waitFor(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!done()) {
            check(System.currentTimeMillis() < end) { "$what did not happen. ${lorecue.db.files("a")}, ${asked.map { it.range }}, ${lorecue.db.logLines().map { it.text }}" }
            online()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    private fun state() = lorecue.downloads.info(lorecue.db.book("a") ?: book).state

    private fun partial(): File = lorecue.downloads.target("a", book.tracks[0])

    /** One attempt that breaks in the middle. Returns how many bytes surely reached the storage, the file may have more. */
    private fun interrupted(): Long {
        breaks = true
        lorecue.downloads.start(book)
        waitFor("The interruption") { asked.isNotEmpty() && "a" !in lorecue.downloads.running }
        breaks = false
        assertEquals(Downloads.State.PARTIAL, state())
        val have = lorecue.db.files("a").single().done
        assertTrue("$have", have in 1..partial().length() && partial().length() < SIZE)
        asked.clear()
        return have
    }

    private fun finish() {
        lorecue.downloads.start(lorecue.db.book("a")!!)
        waitFor("The download") { state() == Downloads.State.DONE }
        assertArrayEquals(bytes, checkNotNull(lorecue.downloads.localFile("a", "1")).readBytes())
    }

    @Test
    fun aBookComesInOnePiece() {
        finish()
        assertNull(asked.single().range)
        assertEquals("Bearer access-1", asked.single().token)
    }

    @Test
    fun goesOnWhereItWasInterrupted() {
        val have = interrupted()
        finish()
        assertEquals("bytes=$have-", asked.single().range)
        assertEquals("\"one\"", asked.single().ifRange)
    }

    /** Audiobookshelf itself sends weak ETags. Those are not allowed in If-Range, the date is. */
    @Test
    fun aWeakTagResumesByDate() {
        headers = mapOf("ETag" to "W/\"one\"", "Last-Modified" to DATE)
        interrupted()
        finish()
        assertEquals(DATE, asked.single().ifRange)
    }

    /** Everything arrived, but the app was stopped before it could note that the file is complete. */
    @Test
    fun aCompleteFileIsRecognised() {
        interrupted()
        partial().writeBytes(bytes)
        lorecue.db.saveFile(lorecue.db.files("a").single().copy(done = SIZE.toLong()))
        finish()
        assertEquals("bytes=${SIZE - 1}-", asked.single().range)
    }

    /** Same length, other content. Beginning and end of two versions would make a broken file. */
    @Test
    fun aChangedFileOfTheSameSizeStartsAgain() {
        interrupted()
        bytes = Random(2).nextBytes(SIZE)
        headers = mapOf("ETag" to "\"two\"")
        finish()
        assertNotNull(asked.single().ifRange)
    }

    @Test
    fun aServerThatIgnoresIfRangeIsCaught() {
        careless = true
        interrupted()
        bytes = Random(2).nextBytes(SIZE)
        headers = mapOf("ETag" to "\"two\"")
        finish()
        assertEquals("the rest is refused, then the whole file", listOf(true, false), asked.map { it.range != null })
    }

    @Test
    fun anAnswerFromTheWrongPlaceIsRefused() {
        interrupted()
        shift = 5
        finish()
        assertEquals(listOf(true, false), asked.map { it.range != null })
    }

    @Test
    fun withoutAVersionItStartsAgain() {
        headers = emptyMap()
        interrupted()
        finish()
        assertNull(asked.single().range)
    }

    /** The file got longer on the server. The app fetches the new list of tracks and then the new file. */
    @Test
    fun aFileOfAnotherSizeRefreshesTheBook() {
        interrupted()
        bytes = Random(3).nextBytes(SIZE + 1000)
        headers = mapOf("ETag" to "\"two\"")
        lorecue.downloads.start(book)
        waitFor("The new list") { lorecue.db.book("a")!!.tracks[0].size == SIZE + 1000L && "a" !in lorecue.downloads.running }
        finish()
    }

    /** The account changes in the middle of a slow file. Nothing of the old one may be left or arrive later. */
    @Test
    fun switchingTheAccountEndsTheDownloadFirst() {
        slow = true
        lorecue.downloads.start(book)
        waitFor("The first bytes") { partial().length() > 0 }
        TokenVault(context).save(null)
        // As in the sign-in screen: the new tokens are there before the old data is gone
        signInAs("user-2")
        assertNull("nothing belongs to anybody during the switch", lorecue.owner)
        lorecue.wipeAccount()
        assertFalse(partial().exists())
        assertTrue(lorecue.db.allFiles().isEmpty())
        lorecue.prefs.userId = "user-2"
        Thread.sleep(600)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(partial().exists())
        assertTrue(lorecue.db.allFiles().isEmpty())
        assertNull(lorecue.db.book("a"))
        assertTrue("the new token was never used for the old download", asked.all { it.token == "Bearer access-1" })
    }

    /** Without the cancelling in between: work that survived must refuse by itself. */
    @Test
    fun workOfAnotherAccountIsDropped() {
        lorecue.prefs.userId = "user-1"
        val old = checkNotNull(lorecue.downloads.begin("a", Owner(address(), "user-1")))
        signInAs("user-2")
        lorecue.prefs.userId = "user-2"
        assertTrue(runCatching { old.keep { error("stored") } }.exceptionOrNull() is Downloads.Stopped)
        assertNull(lorecue.downloads.begin("a", Owner(address(), "user-1")))
        assertNull(lorecue.downloads.begin("a", Owner("http://other.example", "user-2")))
        assertNotNull(lorecue.downloads.begin("a", Owner(address(), "user-2")).also { lorecue.downloads.end(it!!) })
        lorecue.downloads.end(old)
    }

    @Test
    fun signingOutLeavesNothing() {
        slow = true
        lorecue.downloads.start(book)
        waitFor("The first bytes") { partial().length() > 0 }
        lorecue.signOut()
        Thread.sleep(400)
        assertFalse(partial().exists())
        assertTrue(lorecue.db.allFiles().isEmpty())
        lorecue.downloads.start(book)
        assertEquals("signed out nothing starts", Downloads.State.NONE, state())
        assertNotNull(lorecue.downloads.problem("a"))
    }

    @Test
    fun removingARunningDownloadLeavesNothing() {
        slow = true
        lorecue.downloads.start(book)
        waitFor("The first bytes") { partial().length() > 0 }
        lorecue.downloads.delete("a")
        waitFor("The end") { state() == Downloads.State.NONE && !partial().exists() }
        Thread.sleep(400)
        assertFalse(partial().exists())
        assertTrue(lorecue.db.allFiles().isEmpty())
    }

    @Test
    fun readsTheHeaders() {
        assertEquals(100L to 200L, contentRange("bytes 100-199/200"))
        for (bad in listOf(null, "", "bytes */200", "bytes 100-199/*", "items 1-2/3")) assertNull(contentRange(bad))
        assertEquals("\"a\"", condition(FileVersion("\"a\"", DATE)))
        assertEquals(DATE, condition(FileVersion("W/\"a\"", DATE)))
        assertNull(condition(FileVersion("W/\"a\"", "")))
        assertTrue(sameVersion(FileVersion("\"a\"", DATE), FileVersion("\"a\"", "")))
        assertFalse("changed within the same second", sameVersion(FileVersion("W/\"a\"", DATE), FileVersion("W/\"b\"", DATE)))
        assertFalse(sameVersion(FileVersion("", DATE), FileVersion("", "Tue, 02 Jan 2024 10:00:00 GMT")))
    }

    private fun signInAs(user: String) {
        val fresh = Tokens("access-2", "refresh", user, "alex")
        lorecue.api.javaClass.getDeclaredField("cached").apply { isAccessible = true }.set(lorecue.api, fresh)
    }

    private companion object {
        const val SIZE = 600_000
        const val DATE = "Mon, 01 Jan 2024 10:00:00 GMT"
    }

    // ---- Every failure ends with a message ----

    private fun problem() = lorecue.downloads.problem("a").orEmpty()
    private fun idle() = "a" !in lorecue.downloads.running

    /** A row alone does not make a book that plays on the go. */
    @Test
    fun aFileThatIsGoneOrCutOffDoesNotCount() {
        finish()
        partial().writeBytes(ByteArray(10))
        assertEquals(Downloads.State.NONE, state())
        partial().delete()
        assertEquals(Downloads.State.NONE, state())
        assertNull(lorecue.downloads.localFile("a", "1"))
        finish()
    }

    /** After a crash the file may be longer than what surely reached the storage. Only the noted part counts. */
    @Test
    fun resumesWhereTheRowEnds() {
        partial().parentFile!!.mkdirs()
        partial().writeBytes(bytes.copyOf(200_000) + ByteArray(50_000))
        lorecue.db.saveFile(FileRow("a", "1", 0, SIZE.toLong(), 200_000, false, partial().path, FileVersion("\"one\"", "")))
        finish()
        assertEquals("bytes=200000-", asked.single().range)
    }

    /** The server keeps naming a size the file does not have. The app stops and says why instead of going round in circles. */
    @Test
    fun aWrongSizeEndsWithAMessage() {
        listed = SIZE.toLong()
        bytes = Random(3).nextBytes(SIZE + 1000)
        lorecue.downloads.start(book)
        waitFor("The message") { idle() && problem().isNotEmpty() }
        assertEquals(context.getString(R.string.download_mismatch), problem())
        assertEquals(2, asked.size)
        assertFalse(partial().exists())
        assertTrue(lorecue.db.allFiles().isEmpty())
    }

    /** The folder on the server is not there right now. What is loaded stays, and later it goes on from there. */
    @Test
    fun aMissingFileKeepsWhatIsLoaded() {
        val have = interrupted()
        status = 404
        lorecue.downloads.start(book)
        waitFor("The message") { idle() && problem().isNotEmpty() }
        assertEquals(context.getString(R.string.download_missing), problem())
        assertTrue(partial().length() >= have)
        assertEquals(Downloads.State.PARTIAL, state())
        status = 0
        asked.clear()
        finish()
        assertEquals("bytes=$have-", asked.single().range)
    }

    @Test
    fun aRefusalIsShown() {
        status = 403
        lorecue.downloads.start(book)
        waitFor("The message") { idle() && problem().isNotEmpty() }
        assertEquals(context.getString(R.string.download_refused, 403), problem())
    }

    /** Another app fills the storage in the meantime. The download makes room, so that the position still fits. */
    @Test
    fun stopsWhenTheStorageFillsUp() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        lorecue.downloads.usable = { if (calls.getAndIncrement() == 0) 10_000_000_000 else 100_000_000 }
        lorecue.downloads.start(book)
        waitFor("The message") { idle() && problem().isNotEmpty() }
        assertEquals(context.getString(R.string.download_no_space), problem())
        assertFalse(partial().exists())
        assertEquals(Downloads.State.NONE, state())
    }

    /** Deleted and wanted again at once. The new download waits for the deleting and is not deleted with it. */
    @Test
    fun startingRightAfterDeletingWorks() {
        finish()
        // Work that has not ended yet holds up the deleting
        val old = checkNotNull(lorecue.downloads.begin("a", Owner(address(), "user-1")))
        lorecue.downloads.delete("a")
        lorecue.downloads.start(book)
        repeat(10) {
            online()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue("nothing starts before that", idle() && asked.size == 1)
        lorecue.downloads.end(old)
        waitFor("The second download") { asked.size == 2 }
        waitFor("The download") { state() == Downloads.State.DONE && idle() }
        assertArrayEquals(bytes, partial().readBytes())
    }

    /** A proxy answers with a web page in place of the details. */
    @Test
    fun anUnreadableAnswerEndsWithAMessage() {
        details = "<html>Please wait</html>"
        lorecue.db.saveBook(book.copy(tracks = emptyList()))
        lorecue.downloads.start(book)
        waitFor("The message") { idle() && problem().isNotEmpty() }
        assertEquals(context.getString(R.string.download_failed), problem())
    }

    /** Another request finds out that the sign-in has expired while a file is on its way. */
    @Test
    fun anExpiredSignInIsNamed() {
        slow = true
        lorecue.downloads.start(book)
        waitFor("The first bytes") { partial().length() > 0 }
        lorecue.api.javaClass.getDeclaredField("cached").apply { isAccessible = true }.set(lorecue.api, null)
        waitFor("The message") { idle() && problem().isNotEmpty() }
        assertEquals(context.getString(R.string.download_sign_in), problem())
    }

    /** "On this phone" only lists what plays without a connection. */
    @Test
    fun onlyCompleteBooksAreOnThisPhone() {
        interrupted()
        assertTrue(lorecue.downloads.completeIds().isEmpty())
        finish()
        assertEquals(setOf("a"), lorecue.downloads.completeIds())
        partial().delete()
        assertTrue(lorecue.downloads.completeIds().isEmpty())
    }
}
