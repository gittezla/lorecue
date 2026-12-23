package io.github.gittezla.lorecue

import android.widget.EditText
import io.github.gittezla.lorecue.core.ChatTurn
import io.github.gittezla.lorecue.data.BookChat
import io.github.gittezla.lorecue.ui.AiScreen
import io.github.gittezla.lorecue.ui.AskScreen
import io.github.gittezla.lorecue.ui.BookScreen
import io.github.gittezla.lorecue.ui.ChapterLoreScreen
import io.github.gittezla.lorecue.ui.Knowledge
import io.github.gittezla.lorecue.ui.LibraryScreen
import io.github.gittezla.lorecue.ui.LoreScreen
import io.github.gittezla.lorecue.ui.PersonScreen
import io.github.gittezla.lorecue.ui.PlayerScreen
import io.github.gittezla.lorecue.ui.ReaderScreen
import io.github.gittezla.lorecue.ui.RecapScreen
import io.github.gittezla.lorecue.ui.SettingsScreen
import io.github.gittezla.lorecue.ui.StatsScreen
import io.github.gittezla.lorecue.ui.StoredReach
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Draws the real screens with demo data into build/screenshots, once for each theme. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
class ScreenshotTest {
    @Test
    fun searchAndReturnToLibrary() = ScreenRig().use { rig ->
        rig.use()
        rig.open { LibraryScreen(it) }
        rig.waitFor("Library ready") { DemoText.TITLE in rig.texts() }
        rig.tap("Search your library")
        val field = rig.labels(rig.shell).filterIsInstance<EditText>().first { it.isShown }
        field.setText("unmatched xyz")
        rig.waitFor("Empty result") { rig.texts().any { it.startsWith("No matching books") } }
        rig.tapIcon("Clear")
        rig.tapIcon("Back")
        assertTrue("Search your library" in rig.texts())
    }

    @Test
    fun cancellingRestartKeepsTheFinishedPosition() = ScreenRig().use { rig ->
        rig.use()
        val before = rig.lorecue.db.progress("pride")
        assertTrue(before != null)
        rig.open { BookScreen(it, "pride") }
        rig.tap("Listen again")
        rig.tap("Cancel", checkNotNull(rig.dialog()))
        assertTrue(rig.lorecue.db.progress("pride") == before)
    }

    @Test
    fun storyFromThePlayerHonoursListeningProgress() = ScreenRig().use { rig ->
        rig.use()
        rig.open { PlayerScreen(it, DemoText.ITEM) }
        rig.tap("Story so far")
        rig.waitFor("Chapter summaries") { "Last finished chapter" in rig.texts() }
        assertTrue(rig.texts().none { "LATER" in it })
    }

    @Test
    fun lightSetup() = setup("light")

    @Test
    @Config(qualifiers = "+night")
    fun darkSetup() = setup("dark")

    @Test
    fun light() = screens("light")

    @Test
    @Config(qualifiers = "+night")
    fun dark() = screens("dark")

    /** A small phone with large type. Nothing may be cut off or run into something else. */
    @Test
    @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 1.3f)
    fun narrow() = screens("narrow")

    @Test
    @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 1.3f)
    fun narrowSetup() = setup("narrow")

    private fun setup(folder: String): Unit = ScreenRig(folder, signedIn = false).use { rig ->
        rig.save("setup-sign-in")
        val fields = ArrayList<EditText>()
        fun find(v: android.view.View) {
            if (v is EditText) fields += v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))
        }
        find(rig.shell)
        fields[0].setText(rig.server.url)
        fields[1].setText("sam")
        fields[2].setText("demo")
        rig.tap("Sign in", rig.shell.getChildAt(0))
        rig.waitFor("The second step") { "Add a Lorecue server" in rig.texts() }
        rig.save("setup-lorecue-server")
        rig.tap("Go to my library")
        rig.waitFor("Library without optional server") { rig.lorecue.prefs.setupDone }
        rig.tapIcon("Search")
        rig.tapIcon("Back")
        Unit
    }

    private fun screens(folder: String): Unit = ScreenRig(folder).use { rig ->
        rig.use()
        val reach = StoredReach(rig.lorecue, DemoText.KEY, DemoText.ITEM)
        rig.open { LibraryScreen(it) }
        rig.waitFor("Covers") { rig.server.books.count { rig.lorecue.covers.ready(it.id) != null } >= 6 }
        rig.save("library")
        rig.open { BookScreen(it, DemoText.ITEM) }
        rig.save("book")
        rig.open { PlayerScreen(it, DemoText.ITEM) }
        rig.save("player")

        val along = rig.open { ReaderScreen(it, DemoText.KEY, DemoText.ITEM, follow = true) }
        rig.waitFor("The page") { rig.texts().none { it == "Loading" } }
        rig.save("reading-along")
        ReaderScreen::class.java.getDeclaredMethod("sentenceMenu", Int::class.java, String::class.java).apply { isAccessible = true }.invoke(along, DemoText.starts[2] + 1, "Utterson")
        rig.save("look-up")
        checkNotNull(rig.dialog()).let { org.robolectric.shadows.ShadowDialog.getLatestDialog().dismiss() }
        val reader = rig.open { ReaderScreen(it, "frankenstein", null) } as ReaderScreen
        rig.waitFor("The page") { rig.texts().none { it == "Loading" } }
        rig.save("reading")
        reader.showSettings()
        rig.save("reader-settings")
        rig.lorecue.read.look.apply {
            val before = theme
            theme = before.copy(font = "sans", page = "black", fontSp = 20)
            saveTheme("Night")
            theme = before.copy(page = "sepia", justify = true, margin = 32)
            saveTheme("Evening")
            theme = before
        }
        reader.showSettings(2)
        rig.save("reader-themes")
        rig.tap("Save the current look")
        rig.save("reader-theme-name")
        rig.tap("Cancel", checkNotNull(rig.dialog()))

        rig.open { LoreScreen(it, DemoText.KEY, DemoText.TITLE, reach) }
        rig.save("story")
        rig.open { LoreScreen(it, DemoText.KEY, DemoText.TITLE, reach, LoreScreen.PEOPLE) }
        rig.save("characters")
        rig.tap("Show all")
        rig.save("show-all")
        rig.tap("Cancel", checkNotNull(rig.dialog()))
        rig.open { LoreScreen(it, DemoText.KEY, DemoText.TITLE, reach, LoreScreen.TOPICS) }
        rig.save("places")
        val known = checkNotNull(Knowledge.load(rig.lorecue, DemoText.KEY, DemoText.TITLE, reach))
        rig.open { PersonScreen(it, known, "Mr. Utterson") }
        rig.save("character")
        assertTrue(rig.texts().none { "LATER" in it })
        rig.open { ChapterLoreScreen(it, known, 1) }
        rig.save("chapter-summary")
        rig.open { RecapScreen(it, DemoText.KEY, DemoText.TITLE, reach) }
        rig.save("where-was-i")

        rig.open { AskScreen(it, DemoText.KEY, DemoText.TITLE, reach) }
        rig.save("ask-empty")
        val at = DemoText.starts[2] + 2
        rig.lorecue.read.setChat(DemoText.KEY, BookChat.format(listOf(
            ChatTurn("Who was Mr. Enfield again?", "Richard Enfield is a cousin of Mr. Utterson and a well-known man about town. The two go for a walk together every Sunday.\n\nTheir friends cannot imagine what they have in common.", at, DemoText.chapterTitles[2], 1),
            ChatTurn("How do Utterson and Dr. Lanyon know each other?", "They were at school and college together. Utterson visits him at Cavendish Square, and over a glass of wine they talk about old times.", at, DemoText.chapterTitles[2], 2),
        )))
        rig.open { AskScreen(it, DemoText.KEY, DemoText.TITLE, reach) }
        rig.save("ask")

        rig.open { StatsScreen(it) }
        rig.save("statistics")
        rig.server.readAlong = JSONObject().put("state", "running").put("percent", 72).put("secondsLeft", 1136)
        rig.lorecue.read.refreshList()
        rig.open { BookScreen(it, DemoText.ITEM) }
        rig.save("book-preparing")
        rig.tap("Listen and read")
        rig.save("book-preparing-window")
        rig.tap("OK", checkNotNull(rig.dialog()))
        rig.server.readAlong = null
        rig.server.summaryAccess = "start"
        rig.server.summaries = JSONObject().put("state", "none").put("done", 0).put("chapters", 10)
        rig.lorecue.read.refreshList()
        rig.open { BookScreen(it, DemoText.ITEM) }
        rig.scrollTo("About this book")
        rig.save("book-no-summaries")
        rig.tap("Create summaries and characters")
        rig.waitFor("The estimate") { "about $0.45" in rig.texts() }
        rig.save("summaries")
        rig.scrollTo("With Claude Code or Codex")
        rig.save("summaries-agent")
        rig.open { AiScreen(it, DemoText.KEY) }
        rig.waitFor("The providers") { "OpenAI" in rig.texts() }
        rig.save("ai")
        rig.tap("Model for summaries")
        rig.waitFor("The models") { "anthropic/claude-opus-5.6" in rig.texts() }
        rig.save("ai-models")
        rig.server.summaries = JSONObject().put("state", "running").put("done", 4).put("chapters", 10).put("job", "job-1")
        rig.lorecue.read.refreshList()
        rig.open { BookScreen(it, DemoText.ITEM) }
        rig.scrollTo("About this book")
        rig.save("book-summaries-running")
        rig.server.summaries = null
        rig.lorecue.read.refreshList()
        rig.lorecue.prefs.serverUrl = "https://books.example.com"
        rig.lorecue.prefs.loreUrl = "https://lorecue.example.com"
        rig.open { SettingsScreen(it) }
        rig.save("settings")
        rig.lorecue.read.drop(DemoText.KEY)
        rig.open { SettingsScreen(it) }
        rig.scrollTo("Storage")
        rig.save("settings-storage")
        Unit
    }
}
