package io.github.gittezla.lorecue

import android.graphics.Bitmap
import io.github.gittezla.lorecue.core.Book
import io.github.gittezla.lorecue.core.Chapter
import io.github.gittezla.lorecue.core.Track
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Audiobookshelf and a Lorecue server in one, with public domain books. Just enough of both for the app to work. */
class DemoServer(covers: DemoCovers? = null) : AutoCloseable {
    private val web = MockWebServer()
    val requests = CopyOnWriteArrayList<Pair<String, String>>()
    var password = "demo"
    var reachable = true
    val url: String get() = web.url("/").toString().trimEnd('/')

    private class Item(val id: String, val title: String, val author: String, val narrator: String, val hours: Double, val series: String = "", val ebook: Boolean = false)

    private val items = listOf(
        Item(DemoText.ITEM, DemoText.TITLE, "Robert Louis Stevenson", "Eleanor Marsh", DemoText.DURATION / 3600, ebook = true),
        Item("holmes", "The Adventures of Sherlock Holmes", "Arthur Conan Doyle", "Thomas Hale", 10.9, "Sherlock Holmes #3"),
        Item("dracula", "Dracula", "Bram Stoker", "Thomas Hale", 16.2),
        Item("pride", "Pride and Prejudice", "Jane Austen", "Eleanor Marsh", 11.6),
        Item("frankenstein", "Frankenstein", "Mary Shelley", "", 0.0, ebook = true),
        Item("treasure", "Treasure Island", "Robert Louis Stevenson", "Daniel Reed", 7.3),
        Item("hound", "The Hound of the Baskervilles", "Arthur Conan Doyle", "Thomas Hale", 6.4, "Sherlock Holmes #5"),
        Item("moby", "Moby-Dick", "Herman Melville", "Daniel Reed", 24.1),
        Item("time", "The Time Machine", "H. G. Wells", "", 0.0, ebook = true),
        Item("eyre", "Jane Eyre", "Charlotte Bront\u00EB", "Eleanor Marsh", 19.0),
        Item("alice", "Alice\u2019s Adventures in Wonderland", "Lewis Carroll", "Eleanor Marsh", 2.8),
        Item("dorian", "The Picture of Dorian Gray", "Oscar Wilde", "Daniel Reed", 8.6),
    )

    /** The items as the app stores them. */
    val books: List<Book> = items.mapIndexed { i, it ->
        val duration = it.hours * 3600
        val jekyll = it.id == DemoText.ITEM
        val chapters = if (jekyll) {
            DemoText.chapterTitles.mapIndexed { c, title -> Chapter(DemoText.times[DemoText.starts[c]], if (c + 1 < DemoText.chapterTitles.size) DemoText.times[DemoText.starts[c + 1]] else duration, title) }
        } else (0 until 24).map { c -> Chapter(duration * c / 24, duration * (c + 1) / 24, "Chapter ${c + 1}") }
        Book(
            it.id, LIBRARY, it.title, it.author, it.narrator, it.series, duration, BASE - i * 86_400_000L,
            tracks = if (duration > 0) listOf(Track(0, "1", 0.0, duration, "audio/mpeg", ".mp3", (duration * 8000).toLong())) else emptyList(),
            chapters = if (duration > 0) chapters else emptyList(), changedAt = 1, ebook = it.ebook,
        )
    }

    /** Drawn beforehand, because the graphics of Robolectric only work on the thread of the test. */
    private val pictures: Map<String, ByteArray> = if (covers == null) emptyMap() else books.associate { b ->
        val out = ByteArrayOutputStream()
        covers.draw(b.id, b.title, b.author, tall = !b.hasAudio).compress(Bitmap.CompressFormat.JPEG, 92, out)
        b.id to out.toByteArray()
    }

    init {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
        }
        web.start()
    }

    /** The listening positions on the server, by item. */
    val progress = ConcurrentHashMap<String, JSONObject>()

    /** The answer to a question. A test can make it wait or name something. null is a failure. */
    @Volatile
    var onAsk: (JSONObject) -> String? = { "An answer." }

    /** Somebody listened on another device. */
    fun listenedElsewhere(item: String, time: Double, at: Long) {
        progress[item] = JSONObject().put("libraryItemId", item).put("currentTime", time).put("duration", books.first { it.id == item }.duration).put("lastUpdate", at).put("isFinished", false)
    }

    private fun json(body: Any, code: Int = 200) = MockResponse.Builder().code(code).setHeader("Content-Type", "application/json").body(body.toString()).build()

    private fun answer(r: RecordedRequest): MockResponse {
        val path = r.url.encodedPath
        val body = r.body?.utf8().orEmpty()
        requests += "${r.method} $path" to body
        if (!reachable) return MockResponse.Builder().code(503).build()
        val open = path in setOf("/ping", "/status", "/login", "/logout")
        if (!open && r.headers["Authorization"] != "Bearer access") return json("{}", 401)
        return when {
            // One address answers for both, so it says what both would say
            path == "/ping" -> json(JSONObject().put("success", true).put("service", "lorecue").put("version", "0.1.0").put("api", 1))
            path == "/status" -> json(JSONObject().put("app", "audiobookshelf").put("serverVersion", "2.38.0").put("isInit", true))
            path == "/login" -> if (JSONObject(body).getString("password") != password) json("{}", 401) else json(
                JSONObject().put("user", JSONObject().put("id", "user-1").put("username", JSONObject(body).getString("username")).put("accessToken", "access").put("refreshToken", "refresh")),
            )
            path == "/api/me" -> json(JSONObject().put("mediaProgress", JSONArray(progress.values.toList())))
            path == "/api/me/listening-stats" -> json(JSONObject().put("days", JSONObject()))
            path == "/api/libraries" -> json(JSONObject().put("libraries", JSONArray().put(JSONObject().put("id", LIBRARY).put("name", "Books").put("mediaType", "book"))))
            path == "/api/libraries/$LIBRARY/items" -> json(JSONObject().put("results", JSONArray(books.map { item(it, false) })))
            path.endsWith("/cover") -> pictures[path.split('/')[3]]?.let { MockResponse.Builder().setHeader("Content-Type", "image/jpeg").body(Buffer().write(it)).build() } ?: json("{}", 404)
            path.startsWith("/api/items/") -> books.firstOrNull { it.id == path.removePrefix("/api/items/") }?.let { json(item(it, true)) } ?: json("{}", 404)
            path.startsWith("/api/me/progress/") && r.method == "GET" -> progress[path.substringAfterLast('/')]?.let { json(it) } ?: json("{}", 404)
            path.startsWith("/api/me/progress/") && r.method == "PATCH" -> JSONObject(body).let {
                listenedElsewhere(path.substringAfterLast('/'), it.getDouble("currentTime"), it.getLong("lastUpdate"))
                json("{}")
            }
            path.startsWith("/api/") -> json("{}")
            path == "/v1/books" -> json(texts())
            path == "/v1/books/${DemoText.KEY}/text" -> json(DemoText.text())
            path == "/v1/books/frankenstein/text" -> json(DemoFrankenstein.text())
            path.endsWith("/knowledge") -> json(DemoKnowledge.json())
            path.endsWith("/ask") -> onAsk(JSONObject(body))?.let { json(JSONObject().put("answer", it).put("chapter", "Search for Mr. Hyde")) }
                ?: json(JSONObject().put("error", "provider").put("message", "The provider did not answer."), 502)
            path == "/v1/jobs/estimate" -> estimate?.let { json(it) } ?: json(JSONObject().put("error", "provider_error").put("message", "The provider refused the key."), 502)
            path == "/v1/ai" || path == "/v1/ai/key" -> {
                if (r.method == "PUT") JSONObject(body).let { b ->
                    if (b.optString("key") == "wrong") return json(JSONObject().put("error", "bad_request").put("message", "OpenAI does not accept this key."), 400)
                    provider = b.getString("provider")
                    if (b.has("key")) keys += provider
                    if (b.has("model")) model = b.getString("model")
                    if (b.has("askModel")) askModel = b.getString("askModel")
                }
                json(JSONObject().put("provider", provider).put("providers", JSONArray(listOf("anthropic" to "Anthropic", "openai" to "OpenAI", "openrouter" to "OpenRouter", "custom" to "Custom address").map { (id, name) ->
                    JSONObject().put("id", id).put("name", name).put("ready", id in keys).put("model", if (id == "openrouter") model else "").put("askModel", if (id == "openrouter") askModel else "")
                })))
            }
            path == "/v1/ai/models" -> json(JSONObject().put("novel", r.url.queryParameter("key").isNullOrEmpty()).put("suggested", "anthropic/claude-sonnet-5.6").put("models", JSONArray(listOf(
                "anthropic/claude-haiku-5.5" to 0.06, "anthropic/claude-opus-5.6" to 1.63, "anthropic/claude-sonnet-5.6" to 0.82,
                "openai/gpt-6-luna" to 0.04, "openai/gpt-6.2-sol" to 0.82, "someone/new-model" to null,
            ).map { (id, usd) -> JSONObject().put("id", id).put("usd", usd ?: JSONObject.NULL) })))
            path == "/v1/jobs" && r.method == "POST" -> {
                summaries = JSONObject().put("state", "waiting").put("done", 0).put("chapters", 10).put("job", "job-1")
                json(JSONObject().put("id", "job-1"))
            }
            path == "/v1/jobs/job-1" && r.method == "DELETE" -> {
                summaries = JSONObject().put("state", "part").put("done", 4).put("chapters", 10)
                json(JSONObject().put("id", "job-1"))
            }
            path == "/v1/backup" && r.method == "POST" -> json(JSONObject().put("saved", true))
            else -> json(JSONObject().put("error", "not_found").put("message", "There is nothing here."), 404)
        }
    }

    /** While this is set the server still works on reading along with [DemoText]. */
    @Volatile
    var readAlong: JSONObject? = null

    /** How far the summaries of [DemoText] are. Without it they are complete and the server says nothing about it. */
    @Volatile
    var summaries: JSONObject? = null

    /** What the signed-in user can do about missing summaries. */
    @Volatile
    var summaryAccess = ""

    @Volatile
    var provider = "openrouter"
    val keys = CopyOnWriteArrayList(listOf("openrouter"))

    @Volatile
    var model = "anthropic/claude-sonnet-5.6"

    @Volatile
    var askModel = "anthropic/claude-haiku-5.5"

    /** The answer to the question what a book would cost. null is a failure. */
    @Volatile
    var estimate: JSONObject? = JSONObject().put("usd", 0.82).put("inputTokens", 90_000).put("outputTokens", 21_000).put("model", "anthropic/claude-sonnet-5.6").put("providerName", "OpenRouter").put("limit", 1.64)
        .put("chapters", 10).put("leftOut", JSONArray().put(JSONObject().put("index", 0)))

    private fun texts(): JSONObject {
        fun book(key: String, item: String, title: String, author: String, timed: Boolean, knowledge: String, sentences: Int) =
            JSONObject().put("key", key).put("itemId", item).put("title", title).put("author", author).put("timed", timed).put("version", "v1").put("knowledgeVersion", knowledge)
                .put("sentences", sentences).put("size", 200_000).put("images", 0).put("imageBytes", 0)
        return JSONObject().put("features", JSONObject().put("ask", true).put("summaries", summaryAccess)).put("books", JSONArray(listOf(
            book(DemoText.KEY, DemoText.ITEM, DemoText.TITLE, "Robert Louis Stevenson", readAlong == null, if (summaries?.optInt("done") == 0) "" else "k1", DemoText.sentences.size).apply {
                readAlong?.let { put("readAlong", it) }
                summaries?.let { put("summaries", it) }
            },
            book("frankenstein", "frankenstein", "Frankenstein", "Mary Shelley", false, "", DemoFrankenstein.start(25)),
        )))
    }

    private fun item(b: Book, full: Boolean): JSONObject {
        val media = JSONObject().put("duration", b.duration).put(
            "metadata",
            JSONObject().put("title", b.title).put("authorName", b.author).put("narratorName", b.narrator).put("seriesName", b.series),
        )
        if (b.ebook) media.put("ebookFormat", "epub")
        if (full) {
            media.put("tracks", JSONArray(b.tracks.map { t ->
                JSONObject().put("ino", t.ino).put("startOffset", t.startOffset).put("duration", t.duration).put("mimeType", t.mimeType).put("metadata", JSONObject().put("ext", t.ext).put("size", t.size))
            }))
            media.put("chapters", JSONArray(b.chapters.map { JSONObject().put("start", it.start).put("end", it.end).put("title", it.title) }))
        }
        return JSONObject().put("id", b.id).put("libraryId", LIBRARY).put("mediaType", "book").put("addedAt", b.addedAt).put("updatedAt", 1).put("media", media)
    }

    override fun close() = web.close()

    companion object {
        const val LIBRARY = "library-1"
        const val BASE = 1_796_000_000_000L
    }
}
