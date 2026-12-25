package io.github.gittezla.lorecue

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import io.github.gittezla.lorecue.core.ReadJump
import io.github.gittezla.lorecue.ui.LibraryScreen
import io.github.gittezla.lorecue.ui.PageView
import io.github.gittezla.lorecue.ui.ReaderScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** Whoever only reads sees the page and nothing else. A tap in the middle brings the controls and takes them away. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderBarsTest {
    private fun ScreenRig.find(test: (View) -> Boolean, v: View = shell): View? =
        if (test(v)) v else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(test, g.getChildAt(it)) } }

    /** Touches the page at a share of its width. */
    private fun ScreenRig.touch(x: Float) {
        val page = checkNotNull(find({ it is PageView }))
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(now, now + 40, action, page.width * x, page.height * 0.5f, 0)
            page.dispatchTouchEvent(e)
            e.recycle()
        }
        settle()
    }

    private fun ScreenRig.controls() = find({ it.isShown && it.contentDescription == "Position in the book" }) != null
    private fun ScreenRig.topBar() = find({ it.isShown && it.contentDescription == "Text and page settings" }) != null

    @Test
    fun theControlsHideWhileReading(): Unit = ScreenRig().use { rig ->
        rig.open { ReaderScreen(it, "frankenstein", null) }
        rig.waitFor("The page") { rig.texts().none { it == "Loading" } }
        assertFalse(rig.controls())
        assertFalse(rig.topBar())
        val first = rig.lorecue.read.position("frankenstein")?.sentence ?: 0

        rig.touch(0.5f)
        assertTrue(rig.controls())
        assertTrue(rig.topBar())
        rig.touch(0.5f)
        assertFalse(rig.controls())

        // Turning a page takes them away as well, and at the sides a tap turns the page without bringing them
        rig.touch(0.9f)
        assertTrue((rig.lorecue.read.position("frankenstein")?.sentence ?: 0) > first)
        assertFalse(rig.controls())
    }

    @Test
    fun theyStayForWhoeverWantsThat(): Unit = ScreenRig().use { rig ->
        rig.lorecue.read.look.fullPage = false
        rig.open { ReaderScreen(it, "frankenstein", null) }
        rig.waitFor("The page") { rig.texts().none { it == "Loading" } }
        assertTrue(rig.controls())
        rig.touch(0.9f)
        assertTrue(rig.controls())
        assertTrue(rig.topBar())
    }

    /** Turning back is no reading on. The way back and the limit for the book knowledge stay. */
    @Test
    fun turningBackKeepsTheLimitOfAJump(): Unit = ScreenRig().use { rig ->
        val read = rig.lorecue.read
        val from = DemoFrankenstein.start(1)
        read.setPosition("frankenstein", DemoFrankenstein.start(5))
        read.setJump("frankenstein", ReadJump(from, from))
        rig.open { ReaderScreen(it, "frankenstein", null) }
        rig.waitFor("The page") { rig.texts().none { it == "Loading" } }
        repeat(ReadJump.TURNS + 2) { rig.touch(0.1f) }
        assertEquals(ReadJump(from, from), read.jump("frankenstein"))
        rig.touch(0.9f)
        assertEquals(1, read.jump("frankenstein").turns)
    }

    /** Turning the phone makes a new activity. The reader of the old one no longer holds on to the text. */
    @Test
    fun aClosedActivityLetsGoOfTheText(): Unit = ScreenRig().use { rig ->
        val read = rig.lorecue.read
        rig.open { ReaderScreen(it, "frankenstein", null) }
        rig.waitFor("The page") { rig.texts().none { it == "Loading" } }
        read.drop("frankenstein")
        assertTrue("open in a reader", read.cached("frankenstein"))
        rig.shell.onDestroy()
        read.drop("frankenstein")
        assertFalse(read.cached("frankenstein"))
    }

    /** The account changed while the last page was open. Closing it must not note the book as read for the next account. */
    @Test
    fun theLastPageCountsOnlyForItsAccount(): Unit = ScreenRig().use { rig ->
        val read = rig.lorecue.read
        fun lastPage() {
            read.prefetch("frankenstein")
            read.setPosition("frankenstein", DemoFrankenstein.start(25) - 1)
            val reader = rig.open { ReaderScreen(it, "frankenstein", null) }
            fun call(name: String, vararg args: Int): Any? =
                ReaderScreen::class.java.getDeclaredMethod(name, *Array(args.size) { Int::class.java }).apply { isAccessible = true }.invoke(reader, *args.toTypedArray())
            // The last sentence can begin on the page before
            rig.waitFor("The last page") { call("lastPage") == true || call("turn", 1) == null && call("lastPage") == true }
            assertEquals("not read before it is left", DemoFrankenstein.start(25) - 1, read.position("frankenstein")!!.sentence)
        }
        lastPage()
        rig.open { LibraryScreen(it) }
        val end = read.position("frankenstein")!!.sentence
        assertTrue("$end", end >= DemoFrankenstein.start(25))

        lastPage()
        read.clear()
        read.refreshList()
        rig.open { LibraryScreen(it) }
        assertEquals(null, read.position("frankenstein"))
    }
}
