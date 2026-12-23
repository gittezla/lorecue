package io.github.gittezla.lorecue

import android.widget.EditText
import io.github.gittezla.lorecue.core.ChatTurn
import io.github.gittezla.lorecue.data.BookChat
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

        rig.open { ReaderScreen(it, DemoText.KEY, DemoText.ITEM, follow = true) }
        rig.waitFor("The page") { rig.texts().none { it == "Loading" } }
        rig.save("reading-along")
        val reader = rig.open { ReaderScreen(it, "frankenstein", null) } as ReaderScreen
        rig.waitFor("The page") { rig.texts().none { it == "Loading" } }
        rig.save("reading")
        reader.showSettings()
        rig.save("reader-settings")

        rig.open { LoreScreen(it, DemoText.KEY, DemoText.TITLE, reach) }
        rig.save("story")
        rig.open { LoreScreen(it, DemoText.KEY, DemoText.TITLE, reach, LoreScreen.PEOPLE) }
        rig.save("characters")
        rig.open { LoreScreen(it, DemoText.KEY, DemoText.TITLE, reach, LoreScreen.TOPICS) }
        rig.save("places")
        val known = checkNotNull(Knowledge.load(rig.lorecue, DemoText.KEY, DemoText.TITLE, reach))
        rig.open { PersonScreen(it, known, "Edward Hyde") }
        rig.save("character")
        assertTrue(rig.texts().none { "LATER" in it })
        rig.open { ChapterLoreScreen(it, known, 3) }
        rig.save("chapter-summary")
        rig.open { RecapScreen(it, DemoText.KEY, DemoText.TITLE, reach) }
        rig.save("where-was-i")

        rig.open { AskScreen(it, DemoText.KEY, DemoText.TITLE, reach) }
        rig.save("ask-empty")
        val at = DemoText.starts[4] + 3
        rig.lorecue.read.setChat(DemoText.KEY, BookChat.format(listOf(
            ChatTurn("Why does Hyde have a key to Dr. Jekyll\u2019s laboratory?", "Jekyll gave it to him. The butler Poole says that Hyde comes and goes as he likes and that the servants have orders to obey him.\n\nThe reason has not been told yet. Utterson suspects that Hyde knows something from Jekyll\u2019s past and is blackmailing him.", at, "Incident of the Letter", 1),
            ChatTurn("Where did the murder weapon come from?", "It is a cane that Utterson gave to Jekyll many years ago. One half was found next to Sir Danvers Carew, the other behind the door of Hyde\u2019s rooms in Soho.", at, "Incident of the Letter", 2),
        )))
        rig.open { AskScreen(it, DemoText.KEY, DemoText.TITLE, reach) }
        rig.save("ask")

        rig.open { StatsScreen(it) }
        rig.save("statistics")
        rig.lorecue.prefs.serverUrl = "https://books.example.com"
        rig.lorecue.prefs.loreUrl = "https://lorecue.example.com"
        rig.open { SettingsScreen(it) }
        rig.save("settings")
        Unit
    }
}
