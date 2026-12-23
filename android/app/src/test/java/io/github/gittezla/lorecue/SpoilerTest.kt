package io.github.gittezla.lorecue

import android.view.MotionEvent
import io.github.gittezla.lorecue.core.ReadJump
import io.github.gittezla.lorecue.ui.AskScreen
import io.github.gittezla.lorecue.ui.ChapterLoreScreen
import io.github.gittezla.lorecue.ui.FoundScreen
import io.github.gittezla.lorecue.ui.Knowledge
import io.github.gittezla.lorecue.ui.LibraryScreen
import io.github.gittezla.lorecue.ui.LoreScreen
import io.github.gittezla.lorecue.ui.PersonScreen
import io.github.gittezla.lorecue.ui.Reach
import io.github.gittezla.lorecue.ui.ReaderScreen
import io.github.gittezla.lorecue.ui.RecapScreen
import io.github.gittezla.lorecue.ui.StoredReach
import io.github.gittezla.lorecue.ui.TopicScreen
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The spoiler rule on the real screens. In the demo knowledge everything after chapter 4 of the book contains the
 * word LATER, so it must not be on any screen before those chapters are finished.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
class SpoilerTest {
    private val key = DemoText.KEY
    private val title = DemoText.TITLE
    private val end = DemoText.sentences.size

    private fun fixed(at: Int) = object : Reach {
        override fun until(text: io.github.gittezla.lorecue.core.ReadBook) = at
    }

    /** The texts of every page with book knowledge for a position. */
    private fun ScreenRig.everyPage(reach: Reach): Map<String, List<String>> {
        val pages = LinkedHashMap<String, List<String>>()
        for (tab in listOf(LoreScreen.STORY, LoreScreen.PEOPLE, LoreScreen.TOPICS)) {
            open { LoreScreen(it, key, title, reach, tab) }
            pages["tab $tab"] = texts()
        }
        open { RecapScreen(it, key, title, reach) }
        pages["recap"] = texts()
        val known = checkNotNull(Knowledge.load(lorecue, key, title, reach))
        for (name in listOf("Edward Hyde", "Dr. Henry Jekyll", "Dr. Hastie Lanyon", "Mr. Guest")) {
            open { PersonScreen(it, known, name) }
            pages[name] = texts()
        }
        open { TopicScreen(it, known, "Soho") }
        pages["Soho"] = texts()
        for (word in listOf("Hyde", "Guest", "Lanyon")) {
            open { FoundScreen(it, known, word) }
            // The word itself is the title of the page
            pages["looked up $word"] = texts() - word
        }
        for (chapter in 0 until 10) {
            open { ChapterLoreScreen(it, known, chapter) }
            pages["chapter $chapter"] = texts()
        }
        return pages
    }

    @Test
    fun noPageShowsAChapterBeforeItsEnd() = ScreenRig().use { rig ->
        // The last sentence of chapter 5 is on the screen, but it has not been passed
        for (at in listOf(0, 1, DemoText.starts[4], DemoText.starts[5] - 1)) for ((page, texts) in rig.everyPage(fixed(at))) {
            assertTrue("$page at $at shows $texts", texts.none { "LATER" in it || "Guest" in it })
        }
        val before = rig.everyPage(fixed(DemoText.starts[1] - 1)).values.flatten()
        assertTrue("nothing at all in the first chapter", before.none { "cheque" in it || "Tramples" in it })
        // One sentence further it is there, and at the end of the book everything is
        assertTrue(rig.everyPage(fixed(DemoText.starts[5])).getValue("tab ${LoreScreen.PEOPLE}").any { "Guest" in it })
        assertTrue(rig.everyPage(fixed(end)).getValue("Edward Hyde").any { "LATER" in it })
    }

    /** The position comes from the phone's own records, by listening or by reading, whichever was last. */
    @Test
    fun theStoredPositionDecides() = ScreenRig().use { rig ->
        val reach = StoredReach(rig.lorecue, key, DemoText.ITEM)
        fun until() = checkNotNull(Knowledge.load(rig.lorecue, key, title, reach)).until
        assertEquals(0, until())
        val now = System.currentTimeMillis()
        val heard = DemoText.starts[4] + 2
        rig.lorecue.db.record(DemoText.ITEM, DemoText.times[heard] + 0.5, DemoText.DURATION, now - 5000, null)
        assertTrue("${until()} for $heard", until() in heard..heard + 1)
        assertTrue(rig.everyPage(reach).values.flatten().none { "LATER" in it })
        rig.lorecue.read.setPosition(key, DemoText.starts[2], at = now)
        assertEquals(DemoText.starts[2], until())
        // Jumped to the end from there, with the way back still open
        rig.lorecue.read.setPosition(key, end - 1, at = now + 1)
        rig.lorecue.read.setJump(key, ReadJump(DemoText.starts[2], DemoText.starts[2], 0))
        assertEquals(DemoText.starts[2], until())
        assertTrue(rig.everyPage(reach).values.flatten().none { "LATER" in it || "Newcomen" in it })
    }

    @Test
    fun aQuestionSendsThePositionOfTheMoment() = ScreenRig().use { rig ->
        var at = DemoText.starts[4]
        rig.open { AskScreen(it, key, title, object : Reach { override fun until(text: io.github.gittezla.lorecue.core.ReadBook) = at }) }
        val example = rig.shell.resources.getString(R.string.ask_example_1)
        rig.waitFor("The examples") { example in rig.texts() }
        fun asked() = rig.server.requests.filter { it.first == "POST /v1/books/$key/ask" }.map { JSONObject(it.second) }
        // The audio went on while the page was open
        at += 3
        rig.tap(example)
        rig.waitFor("The answer") { "An answer." in rig.texts() }
        assertEquals(at, asked().single().getInt("sentence"))
        assertEquals("v1", asked().single().getString("version"))
        assertEquals(example, asked().single().getString("question"))
        // Back in chapter 2, the earlier answer stays out of the conversation
        at = DemoText.starts[1]
        rig.lorecue.chat.ask(key, "Who is Poole?", at)
        rig.waitFor("The second question") { asked().size == 2 }
        assertEquals(at, asked()[1].getInt("sentence"))
        assertEquals(0, asked()[1].getJSONArray("history").length())
    }

    /** A new text without its knowledge. The numbers no longer fit, so nothing may be shown from the old one. */
    @Test
    fun knowledgeOfAnotherTextShowsNothing() = ScreenRig().use { rig ->
        rig.lorecue.read.let { store ->
            store.setEntries(store.all().map { it.copy(version = "v2") })
            val known = Knowledge.load(rig.lorecue, key, title, fixed(end))
            // The text on the phone is still the old one and keeps its own knowledge
            assertTrue(known == null || known.lore == null || known.text.version == "v1")
        }
        assertFalse(io.github.gittezla.lorecue.data.ReadJson.knowledge(DemoKnowledge.json(), end - 1).fits(io.github.gittezla.lorecue.data.ReadJson.book(DemoText.text())))
    }

    // ---- The reader ----

    private fun <T> peek(of: Any, name: String): T {
        @Suppress("UNCHECKED_CAST")
        return of.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(of) as T
    }

    private fun call(of: Any, name: String, vararg args: Any) {
        of.javaClass.declaredMethods.first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(of, *args)
    }

    private fun ScreenRig.reader(key: String, item: String?): ReaderScreen {
        val reader = open { ReaderScreen(it, key, item) } as ReaderScreen
        waitFor("The pages") { peek<Any?>(reader, "pages") != null }
        return reader
    }

    /** The way back after a jump still counts when the reader was closed. Otherwise the knowledge would tell too much. */
    @Test
    fun theLimitAfterAJumpSurvivesClosing() = ScreenRig().use { rig ->
        rig.lorecue.read.setPosition(key, 10)
        val first = rig.reader(key, null)
        val text = peek<io.github.gittezla.lorecue.core.ReadBook>(first, "text")
        call(first, "jumpTo", end - 1)
        call(first, "jumpTo", DemoText.starts[6])
        assertTrue(rig.lorecue.read.jump(key).limit <= 10)
        assertTrue(first.until(text) <= 10)
        rig.open { LibraryScreen(it) }
        val again = rig.reader(key, null)
        assertTrue("${again.until(text)}", again.until(text) <= 10)
        assertTrue(rig.everyPage(again).values.flatten().none { "LATER" in it })
    }

    @Test
    fun theLastPageIsTheEndOfTheBook() = ScreenRig().use { rig ->
        rig.lorecue.read.setPosition(key, end - 1)
        val reader = rig.reader(key, null)
        assertEquals(end, reader.until(peek(reader, "text")))
        rig.lorecue.read.setPosition(key, DemoText.starts[3])
        val earlier = rig.reader(key, null)
        assertTrue(earlier.until(peek(earlier, "text")) <= DemoText.starts[3])
    }

    /** "Listen from here" before the player has the book. The page stays and does not go to the old place. */
    @Test
    fun listeningFromHereWaitsForThePlayer() = ScreenRig().use { rig ->
        val reader = rig.reader(key, DemoText.ITEM)
        val target = DemoText.starts[3] + 2
        call(reader, "listenFromHere", target)
        repeat(3) { reader.onTick() }
        assertEquals(target, peek<Int>(reader, "active"))
        rig.lorecue.db.record(DemoText.ITEM, DemoText.times[target] + 0.5, DemoText.DURATION, System.currentTimeMillis(), null)
        reader.onTick()
        assertTrue(peek<Double>(reader, "awaited") < 0)
        assertEquals(target, peek<Int>(reader, "active"))
    }

    @Test
    fun quickTapsTurnEveryPage() = ScreenRig().use { rig ->
        rig.lorecue.read.look.fullPageHintShown = true
        val reader = rig.reader(DemoFrankenstein.KEY, null)
        call(reader, "setBars", false)
        rig.settle(1)
        val page = peek<io.github.gittezla.lorecue.ui.PageView>(reader, "pageView")
        val from = peek<Int>(reader, "pageIndex")
        var clock = android.os.SystemClock.uptimeMillis()
        repeat(4) {
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val e = MotionEvent.obtain(clock, clock, action, page.width * 0.95f, page.height * 0.5f, 0)
                page.dispatchTouchEvent(e)
                e.recycle()
                clock += 40
            }
            clock += 60
        }
        assertEquals(from + 4, peek<Int>(reader, "pageIndex"))
    }
}
