package io.github.gittezla.lorecue

import androidx.test.core.app.ApplicationProvider
import io.github.gittezla.lorecue.Texts.Para
import io.github.gittezla.lorecue.core.ApiException
import io.github.gittezla.lorecue.core.ChatTurn
import io.github.gittezla.lorecue.core.ReadJump
import io.github.gittezla.lorecue.data.BackupJson
import io.github.gittezla.lorecue.data.BookChat
import io.github.gittezla.lorecue.data.ReadJson
import io.github.gittezla.lorecue.data.ReadStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Texts stay readable on the phone when the server is gone, and the user's places follow a new version. */
@RunWith(RobolectricTestRunner::class)
class ReadStoreTest {
    private val before = listOf("Preface of the publisher.", "Thanks to all.", "The street lay empty.", "Mr. Enfield stopped.", "The wind turned.", "Poole counted the keys.", "Then came the fog.", "Nobody spoke.")
    private val after = before.drop(2)

    // What the server has
    private var online = true
    private var listing = ""
    private var canAsk: Boolean? = null
    private val texts = HashMap<String, String>()
    private val asked = ArrayList<String>()
    private var imagesOnline = true
    private var missingImages = emptySet<Int>()
    private var loreText = "Mr. Enfield tells a story."
    private var loreVersion = "v1"
    private var loreUntil = 3

    private fun make() = ReadStore(
        ApplicationProvider.getApplicationContext(),
        listSource = { if (online) listing else throw IOException("gone") },
        bookSource = { key -> asked += "text $key"; if (online) texts[key]?.toByteArray() ?: throw IOException("gone") else throw IOException("gone") },
        imageSource = { key, i ->
            asked += "image $key $i"
            if (i in missingImages) throw ApiException(404, "missing")
            if (!online || !imagesOnline) throw IOException("gone")
            "image $key $i".toByteArray()
        },
        loreSource = { key ->
            asked += "lore $key"
            if (!online) throw IOException("gone")
            """{"textVersion":"$loreVersion","chapters":[{"index":0,"title":"One","from":0,"until":$loreUntil,"summary":"$loreText","characters":[{"name":"Enfield","role":"Cousin"}]}]}""".toByteArray()
        },
        onFeatures = { canAsk = it.ask },
    )

    private fun entry(key: String, version: String = "v1", itemId: String = "", knowledge: String = "", images: Int = 0, title: String = "Sample") =
        JSONObject().put("key", key).put("itemId", itemId).put("title", title).put("version", version).put("sentences", 8).put("knowledgeVersion", knowledge).put("images", images).put("imageBytes", images * 2000)

    private fun list(vararg e: JSONObject) {
        listing = """{"features":{"ask":true},"books":[${e.joinToString(",")}]}"""
    }

    private fun text(key: String, said: List<String>, version: String = "v1", timed: Boolean = false) {
        texts[key] = Texts.json(listOf(Para(said, if (timed) said.indices.map { it * 10.0 } else null)), key = key, version = version, title = "Sample $version")
    }

    private lateinit var s: ReadStore

    @Before
    fun setUp() {
        s = make()
        s.clear()
    }

    @Test
    fun keepsTextsWithoutTheServerAndFetchesNewVersions() {
        list(entry("k", itemId = "item"))
        text("k", before)
        assertNull(s.entryForItem("item"))
        assertTrue(s.refreshList())
        assertEquals(true, canAsk)
        assertEquals("k", s.entryForItem("item")?.key)
        assertFalse(s.cached("k"))
        repeat(2) { assertEquals("Sample v1", s.load("k")?.title) }
        assertEquals(1, asked.count { it == "text k" })

        // The server is gone. List and text come from the phone, in a new process too
        online = false
        assertFalse(s.refreshList())
        val later = make()
        assertNotNull(later.entryForItem("item"))
        assertEquals("Sample v1", later.load("k")?.title)

        online = true
        list(entry("k", "v2", itemId = "item"))
        text("k", before, "v2")
        assertTrue(later.refreshList())
        assertEquals("Sample v2", later.load("k")?.title)
        assertEquals(2, asked.count { it == "text k" })
    }

    /** An e-book without audio has an item of its own, and an empty id must never match anything. */
    @Test
    fun anEmptyItemMatchesNoBook() {
        list(entry("e"), entry("k", itemId = "item"))
        assertTrue(s.refreshList())
        assertEquals(2, s.all().size)
        assertNull(s.entryForItem(""))
        assertNull(s.readAheadFor("", null))
    }

    /** Audiobook and e-book can be two items in Audiobookshelf. Both lead to the same text, and the audiobook goes first. */
    @Test
    fun aSeparateEbookItemFindsTheText() {
        list(entry("other", itemId = "txt2").put("ebookItemId", "aud"), entry("aud", itemId = "aud").put("ebookItemId", "txt"), entry("solo", itemId = "solo").put("ebookItemId", ""))
        assertTrue(s.refreshList())
        assertEquals("aud", s.entryForItem("aud")?.key)
        assertEquals("aud", s.entryForItem("txt")?.key)
        assertEquals("aud", s.entryForItem("txt")?.itemId)
        assertNull(s.entryForItem("unknown"))
        assertNull(s.entryForItem(""))
    }

    @Test
    fun remembersPositionAndBookmarks() {
        assertNull(s.position("k"))
        s.setPosition("k", 7, at = 123)
        assertEquals(7, s.position("k")?.sentence)
        assertEquals(123L, s.position("k")?.at)
        assertTrue(s.toggleBookmark("k", 9))
        assertTrue(s.toggleBookmark("k", 3))
        assertEquals(listOf(3, 9), s.bookmarks("k").map { it.sentence })
        assertFalse(s.toggleBookmark("k", 9))
        assertEquals(listOf(3), s.bookmarks("k").map { it.sentence })
        s.clear()
        assertNull(s.position("k"))
        assertTrue(s.bookmarks("k").isEmpty())
    }

    /** Removing the server or the text of a book keeps what the user created. */
    @Test
    fun removingTextsKeepsTheUsersOwnData() {
        list(entry("k"))
        text("k", before)
        s.refreshList()
        s.load("k")
        s.setPosition("k", 5)
        s.toggleBookmark("k", 3)
        s.setChat("k", "[]")
        s.drop("k")
        assertFalse(s.cached("k"))
        s.clearTexts()
        assertTrue(s.all().isEmpty())
        assertEquals(5, s.position("k")?.sentence)
        assertEquals(1, s.bookmarks("k").size)
        assertEquals("[]", s.chat("k"))
    }

    // ---- Images and knowledge ----

    /** If the server stops answering, the app does not wait for every single image. One missing image holds up nothing. */
    @Test
    fun fetchingStopsAtADeadServerButNotAtAMissingImage() {
        list(entry("e", images = 5))
        text("e", before)
        s.refreshList()
        imagesOnline = false
        s.prefetch("e")
        assertEquals(1, asked.count { it.startsWith("image") })
        imagesOnline = true
        missingImages = setOf(1)
        s.prefetch("e")
        assertEquals(4, (0 until 5).count { s.imageFile("e", it).length() > 0 })
        assertNull(s.image("e", 1))
    }

    /** Whoever signs out while a text is on its way does not find it on the phone afterwards. */
    @Test
    fun aTextThatArrivesAfterSigningOutIsNotKept() {
        lateinit var store: ReadStore
        store = ReadStore(ApplicationProvider.getApplicationContext(), { listing }, { key -> store.clear(); texts.getValue(key).toByteArray() })
        list(entry("k"))
        text("k", before)
        store.refreshList()
        store.prefetch("k")
        assertFalse(store.cached("k"))
        assertEquals(0, store.usedBytes())
    }

    @Test
    fun keepsImagesAndDropsThemWithANewVersion() {
        list(entry("e", images = 2))
        text("e", before)
        s.refreshList()
        assertFalse(s.complete("e"))
        s.prefetch("e")
        assertTrue(s.complete("e"))
        assertEquals("image e 1", s.image("e", 1)?.readText())
        assertEquals(2, asked.count { it.startsWith("image") })
        online = false
        assertEquals("image e 0", s.image("e", 0)?.readText())
        assertNull(s.image("e", 5))
        online = true
        list(entry("e", "v2", images = 2))
        text("e", before, "v2")
        s.refreshList()
        assertFalse(s.complete("e"))
        s.prefetch("e")
        assertTrue(s.complete("e"))
        assertEquals("fetched again", 2 + 1 + 2, asked.count { it.startsWith("image") })
    }

    @Test
    fun keepsKnowledgeAndFollowsItsVersion() {
        list(entry("e", knowledge = "w1"), entry("k"))
        text("e", before)
        text("k", before)
        s.refreshList()
        assertTrue(s.hasLore("e"))
        assertFalse(s.hasLore("k"))
        assertNull(s.lore("k"))
        assertEquals("nothing is fetched where there is nothing", 0, asked.size)

        s.prefetch("e")
        assertTrue(s.complete("e"))
        assertEquals("Mr. Enfield tells a story.", s.lore("e")?.read(3)?.single()?.summary)
        assertTrue(s.lore("e")!!.read(2).isEmpty())
        online = false
        assertEquals("Cousin", make().lore("e")?.find("Enfield", 3)?.people?.single()?.role)

        // The old knowledge counts until the new one is here
        online = true
        list(entry("e", knowledge = "w2"), entry("k"))
        loreText = "Mr. Enfield walks on."
        s.refreshList()
        assertFalse(s.complete("e"))
        online = false
        assertEquals("Mr. Enfield tells a story.", s.lore("e")?.read(3)?.single()?.summary)
        online = true
        s.refreshLore()
        assertTrue(s.complete("e"))
        assertEquals("Mr. Enfield walks on.", s.lore("e")?.read(3)?.single()?.summary)
        assertEquals("twice, and one attempt without a connection", 3, asked.count { it == "lore e" })

        // Gone on the server, gone on the phone
        list(entry("e"), entry("k"))
        s.refreshList()
        assertNull(s.lore("e"))
        assertNull(s.loreLocal("e"))
    }

    /** New knowledge never meets an old text. The sentences count differently, chapters would show too early. */
    @Test
    fun knowledgeWaitsForItsText() {
        list(entry("e", knowledge = "w1"))
        text("e", before)
        s.refreshList()
        s.prefetch("e")
        assertNotNull(s.loreLocal("e"))
        list(entry("e", "v2", knowledge = "w2"))
        loreVersion = "v2"
        loreUntil = 1
        s.refreshList()
        s.refreshLore()
        assertEquals("the old text still has its old knowledge", 0, s.loreLocal("e")!!.read(2).size)
        assertEquals(1, asked.count { it == "lore e" })
        // The new text without its knowledge shows nothing
        text("e", after, "v2")
        s.load("e")
        assertNull(s.loreLocal("e"))
        s.prefetch("e")
        assertEquals(1, s.loreLocal("e")!!.read(1).size)
    }

    // ---- A new version of a text ----

    @Test
    fun aNewVersionKeepsPlaceBookmarksAndJump() {
        list(entry("e"))
        text("e", before)
        s.refreshList()
        s.load("e")
        s.setPosition("e", 5, at = 77)
        s.toggleBookmark("e", 3)
        s.toggleBookmark("e", 7)
        s.setJump("e", ReadJump(5, 3, 1))
        s.setChat("e", BookChat.format(listOf(ChatTurn("Who?", "Poole.", 5, "One", 9))))
        // The wording is noted too, so a backup fits on another phone
        assertEquals("Poole counted the keys. Then came the fog. Nobody spoke.", s.position("e")?.words)

        list(entry("e", "v2"))
        text("e", after, "v2")
        s.refreshList()
        s.load("e")
        assertEquals(3, s.position("e")?.sentence)
        assertEquals(77L, s.position("e")?.at)
        assertEquals(listOf(1, 5), s.bookmarks("e").map { it.sentence })
        assertEquals(ReadJump(3, 1, 1), s.jump("e"))
        assertEquals("answers move too, or they would count for too early a place", 3, BookChat.parse(s.chat("e")).single().until)
    }

    /** While the reader is open its version stays, after that the new one may come. */
    @Test
    fun theOpenTextIsNotReplaced() {
        list(entry("e"))
        text("e", before)
        s.refreshList()
        assertEquals(8, s.open("e")?.sentences?.size)
        list(entry("e", "v2"))
        text("e", after, "v2")
        s.refreshList()
        s.prefetch("e")
        assertFalse(s.current("e"))
        assertEquals(8, s.loadLocal("e")?.sentences?.size)
        s.close()
        s.prefetch("e")
        assertTrue(s.current("e"))
        assertEquals(6, s.loadLocal("e")?.sentences?.size)
    }

    /** The server accepts the call and never answers. A text on the phone does not wait for it. */
    @Test
    fun openingDoesNotWaitForAHangingServer() {
        list(entry("e"))
        text("e", before)
        s.refreshList()
        s.prefetch("e")
        val gate = CountDownLatch(1)
        val slow = ReadStore(ApplicationProvider.getApplicationContext(), { listing }, { gate.await(20, TimeUnit.SECONDS); throw IOException("gone") })
        list(entry("e", "v2"))
        slow.refreshList()
        val from = System.nanoTime()
        assertEquals(8, slow.open("e", 200)?.sentences?.size)
        assertTrue((System.nanoTime() - from) / 1e9 < 5)
        gate.countDown()
    }

    @Test
    fun aBackupOfAnOlderVersionIsMoved() {
        list(entry("e"))
        text("e", before)
        s.refreshList()
        s.load("e")
        s.setPosition("e", 5, at = 77)
        s.toggleBookmark("e", 3)
        val saved = BackupJson.parse(BackupJson.format(s.backup()))
        s.clear()
        list(entry("e", "v2"))
        text("e", after, "v2")
        s.refreshList()
        s.load("e")
        s.restore(saved)
        assertEquals(3, s.position("e")?.sentence)
        assertEquals(listOf(1), s.bookmarks("e").map { it.sentence })
        // It also works if the text only comes afterwards
        s.clear()
        s.refreshList()
        s.restore(saved)
        assertEquals(5, s.position("e")?.sentence)
        s.load("e")
        assertEquals(3, s.position("e")?.sentence)
    }

    @Test
    fun aBrokenAnswerDoesNotReplaceAText() {
        list(entry("e"))
        text("e", before)
        s.refreshList()
        s.load("e")
        list(entry("e", "v2"))
        texts["e"] = "<html>please wait</html>"
        s.refreshList()
        assertEquals("Sample v1", s.load("e")?.title)
        // Neither does a text without a single sentence. The place in the old one would be lost
        s.setPosition("e", 4)
        text("e", emptyList(), "v2")
        assertEquals("Sample v1", s.load("e")?.title)
        assertEquals(4, s.position("e")?.sentence)
        listing = "<html>"
        assertFalse(s.refreshList())
        assertEquals(1, s.all().size)
        assertNull(runCatching { ReadJson.book("[]") }.getOrNull())
    }

    /** Without a network, opening asks the server once and not twice. */
    @Test
    fun openingWithoutNetworkAsksOnce() {
        list(entry("k"))
        assertTrue(s.refreshList())
        online = false
        assertNull(s.open("k"))
        assertEquals(1, asked.count { it == "text k" })
    }

    /** A damaged file is fetched again, at once or the next time there is a network. The user's places stay. */
    @Test
    fun aDamagedTextIsFetchedAgain() {
        list(entry("k"))
        text("k", before)
        assertTrue(s.refreshList())
        s.load("k")
        s.setPosition("k", 5, at = 77)
        java.io.File(ApplicationProvider.getApplicationContext<android.content.Context>().filesDir, "texts/k.json.gz").writeBytes(byteArrayOf(1, 2, 3))
        val again = make()
        online = false
        assertNull(again.open("k"))
        online = true
        assertEquals(8, again.open("k")?.sentences?.size)
        assertEquals(5, again.position("k")?.sentence)
        assertEquals("v1", again.version("k"))
    }

    /** Two readers with the same text. When the upper one closes, the text still stays for the lower one. */
    @Test
    fun theTextStaysWhileAnyReaderIsOpen() {
        list(entry("k"))
        text("k", before)
        assertTrue(s.refreshList())
        s.open("k", holder = "lower")
        s.open("k", holder = "upper")
        s.close("upper")
        list(entry("k", "v2"))
        text("k", after, "v2")
        assertTrue(s.refreshList())
        s.prefetch("k")
        assertEquals("v1", s.version("k"))
        s.close("lower")
        s.prefetch("k")
        assertEquals("v2", s.version("k"))
    }

    /** Somebody signs out while a text or the list is on its way. None of it is on the phone afterwards. */
    @Test
    fun nothingArrivesAfterSigningOut() {
        list(entry("k"))
        text("k", before)
        var wipe = false
        lateinit var late: ReadStore
        late = ReadStore(
            ApplicationProvider.getApplicationContext(),
            { if (wipe) late.clear(); listing },
            { key -> if (wipe) late.clear(); texts.getValue(key).toByteArray() },
        )
        assertTrue(late.refreshList())
        wipe = true
        assertNull(late.load("k"))
        assertFalse(late.cached("k"))
        assertFalse(late.refreshList())
        assertTrue(late.all().isEmpty())
        // An answer without a list does not empty the one that is there
        wipe = false
        assertTrue(late.refreshList())
        listing = "{}"
        assertFalse(late.refreshList())
        assertEquals(1, late.all().size)
    }

    /** The server answered, and only storing the list failed. That is not the same as being offline. */
    @Test
    fun theListCountsWithAFullStorage() {
        val file = java.io.File(ApplicationProvider.getApplicationContext<android.content.Context>().filesDir, "texts/list.json")
        java.io.File(file, "x").mkdirs()
        list(entry("k", itemId = "item"))
        assertTrue(s.refreshList())
        assertEquals("k", s.entryForItem("item")?.key)
        assertEquals(true, canAsk)
        file.deleteRecursively()
        assertTrue("fetched again although it is new", s.refreshList(60_000))
        assertEquals("k", make().entryForItem("item")?.key)
    }
}
