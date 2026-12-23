package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.core.ReadAlong
import io.github.gittezla.lorecue.core.ReadAlong.State
import io.github.gittezla.lorecue.data.ReadJson
import io.github.gittezla.lorecue.ui.BookScreen
import io.github.gittezla.lorecue.ui.PlayerScreen
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** A book the server is still transcribing. The app says so, and how long it takes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FollowNoticeTest {
    private fun state(state: String, percent: Int = 0, left: Int = 0) = JSONObject().put("state", state).put("percent", percent).put("secondsLeft", left)

    private fun rig(state: JSONObject) = ScreenRig().also {
        it.server.readAlong = state
        it.lorecue.read.refreshList()
    }

    @Test
    fun readsWhatTheServerSays() {
        fun entry(more: String) = ReadJson.entries("""{"books":[{"key":"k","timed":false$more}]}""").single()
        assertEquals(ReadAlong(State.RUNNING, 72, 1136), entry(""","readAlong":{"state":"running","percent":72,"secondsLeft":1136}""").readAlong)
        assertTrue(entry(""","readAlong":{"state":"waiting"}""").followsLater)
        assertFalse(entry(""","readAlong":{"state":"off"}""").followsLater)
        // An older server, a book without audio and a state from the future
        for (more in listOf("", ""","readAlong":null""", ""","readAlong":{"state":"new"}""")) assertNull(entry(more).readAlong)
    }

    @Test
    fun theBookPageShowsProgressAndTheWindowExplainsIt(): Unit = rig(state("running", 72, 1136)).use { rig ->
        rig.open { BookScreen(it, DemoText.ITEM) }
        assertTrue("Reading along is being prepared" in rig.texts())
        assertTrue("72% done, about 18 min left" in rig.texts())
        rig.tap("Listen and read")
        val window = rig.texts(checkNotNull(rig.dialog()))
        assertTrue("Reading along is not ready yet" in window)
        assertTrue("72% done, about 18 min left" in window)
    }

    @Test
    fun theWindowOffersToStartWhenItIsReady(): Unit = rig(state("running", 99, 20)).use { rig ->
        rig.open { BookScreen(it, DemoText.ITEM) }
        // The server finishes just before the tap, the phone does not know that yet
        rig.server.readAlong = null
        rig.tap("Listen and read")
        rig.waitFor("The offer") { rig.dialog()?.let { "Reading along is ready" in rig.texts(it) } == true }
    }

    @Test
    fun thePlayerExplainsItToo(): Unit = rig(state("waiting")).use { rig ->
        rig.open { PlayerScreen(it, DemoText.ITEM) }
        rig.tap("Read along")
        assertTrue("Waiting for its turn" in rig.texts(checkNotNull(rig.dialog())))
    }

    @Test
    fun aServerThatIsGoneIsNamed(): Unit = rig(state("running", 40, 600)).use { rig ->
        rig.server.reachable = false
        rig.open { BookScreen(it, DemoText.ITEM) }
        rig.waitFor("The notice") { "The Lorecue server does not answer right now" in rig.texts() }
    }

    @Test
    fun withoutATranscriptionTheButtonIsNotThere(): Unit = rig(state("off")).use { rig ->
        rig.open { BookScreen(it, DemoText.ITEM) }
        assertFalse("Listen and read" in rig.texts())
        assertTrue(rig.texts().any { "can start that on its setup page" in it })
    }
}
