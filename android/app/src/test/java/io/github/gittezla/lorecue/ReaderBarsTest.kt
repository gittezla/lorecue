package io.github.gittezla.lorecue

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import io.github.gittezla.lorecue.ui.PageView
import io.github.gittezla.lorecue.ui.ReaderScreen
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
}
