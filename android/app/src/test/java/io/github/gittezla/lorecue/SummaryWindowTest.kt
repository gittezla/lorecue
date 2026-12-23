package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.core.Summaries
import io.github.gittezla.lorecue.core.SummaryAccess
import io.github.gittezla.lorecue.data.ReadJson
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

/** A book without summaries. The app says so and helps to get them, and it spends nothing without a budget. */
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
        val e = ReadJson.estimate("""{"usd":null,"inputTokens":90,"outputTokens":10,"model":"m","providerName":"P","chapters":3,"leftOut":[]}""")
        assertNull(e.usd)
        assertEquals(150.0, e.budget, 0.0)
        assertEquals("never too little for a chapter", 0.5, e.copy(usd = 0.1).budget, 0.0)
    }

    @Test
    fun anAdminStartsWithABudget(): Unit = rig(state("none"), "start").use { rig ->
        assertFalse("Story so far" in rig.texts())
        rig.tap("Create summaries and characters")
        rig.waitFor("The estimate") { rig.window().any { "About $0.84 for 10 chapters" in it } }
        assertTrue(rig.window().any { "sends the book to OpenRouter" in it })
        assertTrue("1.26" in rig.window())
        val budget = rig.labels(checkNotNull(rig.dialog())).first { it.text.toString() == "1.26" }
        budget.text = "0"
        rig.tap("Start", checkNotNull(rig.dialog()))
        assertTrue("Enter an amount above zero." in rig.window())
        assertTrue("nothing was started", rig.orders().isEmpty())
        budget.text = "2,5"
        rig.tap("Start", checkNotNull(rig.dialog()))
        rig.waitFor("The start") { "Summaries are being made" in rig.texts() }
        assertNull(rig.dialog())
        assertEquals(2.5, rig.orders().single().getDouble("budget"), 0.0)
        assertTrue("Waiting for its turn" in rig.texts())
    }

    @Test
    fun aRefusedKeyIsNamed(): Unit = rig(state("none"), "start").use { rig ->
        rig.server.estimate = null
        rig.tap("Create summaries and characters")
        rig.waitFor("The problem") { "The provider refused the key." in rig.window() }
        assertTrue(rig.orders().isEmpty())
    }

    @Test
    fun withoutAnAiTheAppLeadsToTheSetupPage(): Unit = rig(state("none"), "setup").use { rig ->
        rig.tap("Create summaries and characters")
        assertTrue(rig.window().any { "needs an AI for this" in it })
        rig.tap("Open the setup page", checkNotNull(rig.dialog()))
        assertEquals("${rig.server.url}/setup#ai", shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity.dataString)
    }

    @Test
    fun othersLearnWhomToAsk(): Unit = rig(state("none"), "").use { rig ->
        assertFalse("Create summaries and characters" in rig.texts())
        assertTrue(rig.texts().any { "Whoever runs the Lorecue server can have them made" in it })
    }

    @Test
    fun progressIsShownAndCanBeStopped(): Unit = rig(state("running", 4, job = "job-1"), "start").use { rig ->
        assertTrue("4 of 10 chapters done" in rig.texts())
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
        assertTrue("The budget is used up, 4 of 10 chapters are done" in rig.texts())
    }
}
