package io.github.gittezla.lorecue

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import io.github.gittezla.lorecue.data.ReaderLook
import io.github.gittezla.lorecue.data.ReadyTheme
import io.github.gittezla.lorecue.ui.ReaderScreen
import io.github.gittezla.lorecue.ui.SettingsScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Themes of the reader, and the row that fetches all texts. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderThemeTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val sp = context.getSharedPreferences("reading", Context.MODE_PRIVATE)
    private fun look() = ReaderLook(sp, File(context.filesDir, "font/own"))

    @Test
    fun aNewAppHasTheStandardTheme() {
        val now = look().theme
        assertEquals(now, ReadyTheme.STANDARD.on(now))
        for (t in ReadyTheme.entries) if (t != ReadyTheme.STANDARD) assertNotEquals(t.name, now, t.on(now))
    }

    @Test
    fun readyThemesLeaveFontAndColourAlone() {
        val look = look()
        look.font = "sans"
        look.page = "sepia"
        look.justify = true
        for (t in ReadyTheme.entries) {
            look.theme = t.on(look.theme)
            assertEquals("no value is outside of what the sliders allow", t.on(look.theme), look().theme)
        }
        assertEquals("sans", look.font)
        assertEquals("sepia", look.page)
        assertTrue(look.justify)
        assertEquals(29, look.fontSp)
    }

    @Test
    fun ownThemesComeBackExactly() {
        val look = look()
        // Every step of the slider for the line spacing, whole numbers included
        for (step in 0..20) {
            look.spacing = 1f + step / 20f
            look.saveTheme("Step $step")
            val saved = look().ownThemes().last()
            assertEquals("Step $step", saved.first)
            assertEquals(look.theme, saved.second)
        }
        assertEquals(21, look.ownThemes().size)
    }

    @Test
    fun ownThemesAreReplacedAndDeletedByName() {
        val look = look()
        look.page = "black"
        look.saveTheme("Night")
        look.page = "white"
        look.saveTheme("Day")
        look.page = "grey"
        look.saveTheme("Night")
        assertEquals(listOf("Night" to "grey", "Day" to "white"), look.ownThemes().map { it.first to it.second.page })
        look.theme = look.ownThemes().last().second
        assertEquals("white", look.page)
        look.deleteTheme("Night")
        assertEquals(listOf("Day"), look().ownThemes().map { it.first })
    }

    @Test
    fun aBrokenEntryIsLeftOut() {
        look().saveTheme("Good")
        val good = checkNotNull(sp.getString("themes", null))
        sp.edit { putString("themes", good.dropLast(1) + """,{"name":"Half"}]""") }
        assertEquals(listOf("Good"), look().ownThemes().map { it.first })
        sp.edit { putString("themes", "nothing") }
        assertTrue(look().ownThemes().isEmpty())
    }

    @Test
    fun savesAppliesAndDeletesInTheReader(): Unit = ScreenRig().use { rig ->
        val look = rig.lorecue.read.look
        val reader = rig.open { ReaderScreen(it, "frankenstein", null) } as ReaderScreen
        rig.waitFor("The page") { rig.texts().none { it == "Loading" } }
        reader.showSettings(2)
        rig.settle()
        rig.tap("Large")
        assertEquals(23, look.fontSp)
        rig.tap("Save the current look")
        rig.tap("Save", checkNotNull(rig.dialog()))
        assertTrue("My theme 1" in rig.texts())
        rig.tap("Compact")
        assertEquals(15, look.fontSp)
        rig.tap("My theme 1")
        assertEquals(23, look.fontSp)
        rig.tapIcon("Delete My theme 1")
        assertFalse("My theme 1" in rig.texts())
        assertEquals("the look itself stays", 23, look.fontSp)
    }

    @Test
    fun fetchesAllTextsFromTheSettings(): Unit = ScreenRig().use { rig ->
        rig.lorecue.read.all().forEach { rig.lorecue.read.drop(it.key) }
        rig.open { SettingsScreen(it) }
        rig.waitFor("The row") { "Download all book texts" in rig.texts() }
        rig.tap("Download all book texts")
        rig.waitFor("The end") { "All book texts are on this phone" in rig.texts() }
        assertTrue(rig.lorecue.read.cached(DemoText.KEY))
        assertTrue(rig.lorecue.read.cached("frankenstein"))
        rig.lorecue.setLoreServer("")
        rig.open { SettingsScreen(it) }
        assertTrue("Storage" in rig.texts())
        assertTrue("without a server there is nothing to fetch", rig.texts().none { it in setOf("Download all book texts", "All book texts are on this phone") })
    }
}
