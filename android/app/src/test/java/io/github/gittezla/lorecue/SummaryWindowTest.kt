package io.github.gittezla.lorecue

import android.content.ClipboardManager
import android.widget.EditText
import io.github.gittezla.lorecue.core.Summaries
import io.github.gittezla.lorecue.core.SummaryAccess
import io.github.gittezla.lorecue.data.ReadJson
import io.github.gittezla.lorecue.ui.AiScreen
import io.github.gittezla.lorecue.ui.BookScreen
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/** A book without summaries. The app says so and helps to get them, and it starts nothing without a tap on the button. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SummaryWindowTest {
    private fun state(state: String, done: Int = 0, message: String = "", job: String = "") =
        JSONObject().put("state", state).put("done", done).put("chapters", 10).put("message", message).put("job", job)

    private fun rig(state: JSONObject, access: String) = ScreenRig().also {
        it.server.summaries = state
        it.server.summaryAccess = access
        it.lorecue.read.refreshList()
        it.open { shell -> BookScreen(shell, DemoText.ITEM) }
    }

    private fun ScreenRig.window() = texts(checkNotNull(dialog()))
    private fun ScreenRig.orders() = server.requests.filter { it.first == "POST /v1/jobs" }.map { JSONObject(it.second) }

    @Test
    fun readsWhatTheServerSays() {
        fun entry(more: String) = ReadJson.entries("""{"books":[{"key":"k"$more}]}""").single().summaries
        assertEquals(Summaries(Summaries.State.RUNNING, 4, 10, "", "j"), entry(""","summaries":{"state":"running","done":4,"chapters":10,"message":"","job":"j"}"""))
        for (more in listOf("", ""","summaries":null""", ""","summaries":{"state":"new"}""")) assertNull(entry(more))
        assertEquals(SummaryAccess.START, ReadJson.features("""{"features":{"summaries":"start"}}""").summaries)
        assertEquals(SummaryAccess.NONE, ReadJson.features("""{"features":{"summaries":"later"}}""").summaries)
        val e = ReadJson.estimate("""{"usd":null,"inputTokens":90,"outputTokens":10,"model":"m","providerName":"P","chapters":3,"leftOut":[],"limit":300}""")
        assertNull(e.usd)
        assertEquals(300.0, e.limit, 0.0)
        val old = ReadJson.estimate("""{"usd":0.1,"inputTokens":90,"outputTokens":10,"model":"m","providerName":"P","chapters":3,"leftOut":[]}""")
        assertEquals("an older server names no limit", 0.5, old.limit, 0.0)
    }

    @Test
    fun anAdminSeesThePriceAndTheLimit(): Unit = rig(state("none"), "start").use { rig ->
        assertFalse("Story so far" in rig.texts())
        rig.tap("Create summaries and characters")
        rig.waitFor("The estimate") { "about $0.82" in rig.texts() }
        assertTrue(rig.texts().any { "press and hold a name" in it.lowercase() })
        assertTrue("A rough guess for 10 chapters. It stops by itself at $1.64." in rig.texts())
        assertTrue("Runs on your Lorecue server" in rig.texts() && rig.texts().any { "close the app or restart the phone" in it })
        assertTrue("nothing was started", rig.orders().isEmpty())
        rig.tap("Create now")
        rig.waitFor("The start") { "Summaries are being made" in rig.texts() }
        assertEquals(1.64, rig.orders().single().getDouble("budget"), 0.0)
        assertTrue("Waiting for its turn" in rig.texts())
    }

    @Test
    fun aRefusedKeyIsNamed(): Unit = rig(state("none"), "start").use { rig ->
        rig.server.estimate = null
        rig.tap("Create summaries and characters")
        rig.waitFor("The problem") { "The provider refused the key." in rig.texts() }
        assertFalse("Create now" in rig.texts())
    }

    @Test
    fun aCodingAgentGetsInstructionsWithoutTheToken(): Unit = rig(state("none"), "setup").use { rig ->
        rig.tap("Create summaries and characters")
        rig.tap("Copy")
        val text = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
        assertTrue(text, text.startsWith("Read the book \"${DemoText.TITLE}\" by Robert Louis Stevenson for my Lorecue server at ${rig.server.url}."))
        assertTrue(text, "read-book skill" in text && "Do not ask for the token" in text)
    }

    @Test
    fun withoutAKeyAProviderIsChosenInTheApp(): Unit = rig(state("none"), "setup").use { rig ->
        rig.server.keys.clear()
        rig.server.provider = ""
        rig.tap("Create summaries and characters")
        rig.tap("Choose a provider")
        rig.waitFor("The providers") { "OpenAI" in rig.texts() }
        rig.tap("OpenAI")
        val field = rig.labels(checkNotNull(rig.dialog())).filterIsInstance<EditText>().single()
        field.setText("wrong")
        rig.tap("Save", checkNotNull(rig.dialog()))
        rig.waitFor("The refusal") { "OpenAI does not accept this key." in rig.window() }
        field.setText("right")
        rig.tap("Save", checkNotNull(rig.dialog()))
        rig.waitFor("The new provider") { rig.dialog() == null && "In use" in rig.texts() }
        assertEquals("openai", rig.server.provider)
        rig.tap("Custom address")
        assertEquals("${rig.server.url}/setup#ai", shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity.dataString)
    }

    @Test
    fun providerAndModelCanBeSwitched(): Unit = rig(state("none"), "start").use { rig ->
        rig.server.keys += "openai"
        rig.open { AiScreen(it, DemoText.KEY) }
        rig.waitFor("The providers") { "OpenAI" in rig.texts() }
        rig.tap("Model for summaries")
        rig.waitFor("The models") { "anthropic/claude-opus-5.6" in rig.texts() }
        assertTrue(rig.texts().containsAll(listOf("about $1.63", "about $0.06", "Price unknown")))
        rig.labels(rig.shell).filterIsInstance<EditText>().single().setText("opus")
        assertFalse("anthropic/claude-haiku-5.5" in rig.texts())
        rig.tap("anthropic/claude-opus-5.6")
        rig.waitFor("The way back") { "Model for questions" in rig.texts() && "anthropic/claude-opus-5.6" in rig.texts() }
        assertEquals("anthropic/claude-haiku-5.5", rig.server.askModel)
        rig.tap("OpenAI")
        rig.waitFor("The switch") { rig.server.provider == "openai" }
    }

    @Test
    fun othersLearnWhomToAsk(): Unit = rig(state("none"), "").use { rig ->
        assertFalse("Create summaries and characters" in rig.texts())
        assertTrue(rig.texts().any { "Whoever runs the Lorecue server can have them made" in it })
    }

    @Test
    fun progressIsShownAndCanBeStopped(): Unit = rig(state("running", 4, job = "job-1"), "start").use { rig ->
        assertTrue("4 of 10 chapters done" in rig.texts())
        assertTrue(rig.texts().any { "nothing gets lost" in it })
        assertTrue("What is there can be used", "Story so far" in rig.texts())
        rig.tap("Stop")
        rig.tap("Stop", checkNotNull(rig.dialog()))
        rig.waitFor("The end") { "Continue with the summaries" in rig.texts() }
    }

    @Test
    fun theReasonForAStopIsShown(): Unit = rig(state("failed", message = "The account has no credit left."), "start").use { rig ->
        assertTrue("The account has no credit left." in rig.texts())
        rig.server.summaries = state("budget", 4)
        rig.lorecue.read.refreshList()
        rig.open { BookScreen(it, DemoText.ITEM) }
        assertTrue("It stopped at the limit, 4 of 10 chapters are done" in rig.texts())
    }
}
