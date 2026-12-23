package io.github.gittezla.lorecue

import android.widget.PopupMenu
import io.github.gittezla.lorecue.ui.LibraryScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowPopupMenu
import android.view.View

/** Taking a book out of "Continue" changes this list and nothing else. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContinueTest {
    /** The texts between the two headings of the library. */
    private fun ScreenRig.continued() = texts().let { all -> all.subList(all.indexOf("Continue") + 1, all.indexOfFirst { it.endsWith(" books") }) }

    private fun ScreenRig.menuOf(title: String): PopupMenu {
        var v: View? = labels(shell).first { it.isShown && it.text.toString() == title }
        while (v != null && !v.isLongClickable) v = v.parent as? View
        checkNotNull(v).performLongClick()
        settle()
        return checkNotNull(ShadowPopupMenu.getLatestPopupMenu())
    }

    private fun ScreenRig.take(menu: PopupMenu, entry: String) {
        val item = (0 until menu.menu.size()).map { menu.menu.getItem(it) }.first { it.title == entry }
        checkNotNull(shadowOf(menu).onMenuItemClickListener).onMenuItemClick(item)
        settle()
    }

    @Test
    fun aBookLeavesTheListAndKeepsItsPosition(): Unit = ScreenRig().use { rig ->
        rig.use()
        rig.open { LibraryScreen(it) }
        assertTrue("Dracula" in rig.continued())
        val before = rig.lorecue.db.progress("dracula")
        rig.server.requests.clear()
        rig.take(rig.menuOf("Dracula"), "Remove from Continue")
        rig.waitFor("The new list") { "Dracula" !in rig.continued() }
        assertEquals(before, rig.lorecue.db.progress("dracula"))
        assertTrue("the server is not told", rig.server.requests.none { it.first.startsWith("PATCH") || it.first.startsWith("POST") })

        // An e-book has no other entry in this menu
        val menu = rig.menuOf("Frankenstein")
        assertEquals(1, menu.menu.size())
        rig.take(menu, "Remove from Continue")
        rig.waitFor("The new list") { "Frankenstein" !in rig.continued() }
        assertEquals(DemoFrankenstein.start(5), rig.lorecue.read.position(DemoFrankenstein.KEY)?.sentence)

        rig.lorecue.db.record("dracula", 20_000.0, 58_000.0, System.currentTimeMillis() + 1000, null)
        rig.open { LibraryScreen(it) }
        rig.waitFor("The return") { "Dracula" in rig.continued() }
        assertFalse("Frankenstein" in rig.continued())
    }
}
