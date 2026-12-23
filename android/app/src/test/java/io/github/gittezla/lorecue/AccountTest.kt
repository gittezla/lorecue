package io.github.gittezla.lorecue

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import io.github.gittezla.lorecue.data.TokenVault
import io.github.gittezla.lorecue.ui.BookScreen
import io.github.gittezla.lorecue.ui.LibraryScreen
import io.github.gittezla.lorecue.ui.PlayerScreen
import io.github.gittezla.lorecue.ui.SettingsScreen
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Setting the app up, using it with and without a Lorecue server, and signing out. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
class AccountTest {
    private fun fields(v: View): List<EditText> = when (v) {
        is EditText -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { fields(v.getChildAt(it)) }
        else -> emptyList()
    }

    private fun ScreenRig.text(id: Int) = shell.resources.getString(id)
    private fun ScreenRig.shows(id: Int) = text(id) in texts()

    private fun ScreenRig.signIn(password: String, address: String = server.url) {
        val (server, user, secret) = fields(shell)
        server.setText(address)
        user.setText("sam")
        secret.setText(password)
        tap(text(R.string.sign_in))
    }

    @Test
    fun setsUpWithoutALorecueServer() = ScreenRig(signedIn = false).use { rig ->
        assertFalse(rig.shows(R.string.not_encrypted))
        rig.signIn("wrong")
        rig.waitFor("The refusal") { rig.shows(R.string.sign_in_wrong) }
        assertTrue("said before the password leaves", rig.shows(R.string.not_encrypted))
        assertFalse(rig.lorecue.hasAccount)

        rig.signIn("demo")
        rig.waitFor("The second step") { rig.shows(R.string.lore_server_title) }
        assertTrue(rig.lorecue.hasAccount)
        rig.tap(rig.text(R.string.lore_server_skip))
        rig.waitFor("The library") { "Dracula" in rig.texts() }
        assertEquals("", rig.lorecue.prefs.loreUrl)
        assertTrue(rig.lorecue.prefs.setupDone)
        assertTrue("nothing asks a server that was not added", rig.server.requests.none { it.first.contains("/v1/") })
        // The password only went to the sign-in, and it is not on the phone
        assertEquals(setOf("POST /login"), rig.server.requests.filter { "demo" in it.second }.map { it.first }.toSet())
        assertFalse("demo" in java.io.File(rig.shell.context.applicationInfo.dataDir, "shared_prefs").listFiles().orEmpty().joinToString { it.readText() })
    }

    @Test
    fun addsTheLorecueServerInTheSecondStep() = ScreenRig(signedIn = false).use { rig ->
        rig.signIn("demo")
        rig.waitFor("The second step") { rig.shows(R.string.lore_server_title) }
        val field = fields(rig.shell).last()
        field.setText("my server")
        rig.tap(rig.text(R.string.lore_server_add))
        assertTrue(rig.texts().toString(), rig.shows(R.string.server_bad_address))
        assertTrue("who gets the token", rig.shows(R.string.lore_server_token))
        assertFalse(rig.shows(R.string.not_encrypted))
        field.setText("https://lorecue.example.com")
        assertFalse(rig.shows(R.string.not_encrypted))
        field.setText(rig.server.url)
        assertTrue("http is named before anything goes there", rig.shows(R.string.not_encrypted))
        rig.tap(rig.text(R.string.lore_server_add))
        rig.waitFor("The library") { "Dracula" in rig.texts() }
        assertEquals(rig.server.url, rig.lorecue.prefs.loreUrl)
        rig.waitFor("The list of texts") { rig.lorecue.read.entry(DemoText.KEY) != null }
        assertTrue(rig.lorecue.prefs.canAsk)
    }

    /** Without a Lorecue server the app is an audiobook player and does not mention reading or knowledge. */
    @Test
    fun withoutALorecueServerItIsAPlayer() = ScreenRig(lore = false).use { rig ->
        rig.open { BookScreen(it, "dracula") }
        assertTrue(rig.shows(R.string.listen))
        for (id in listOf(R.string.story_so_far, R.string.characters, R.string.ask, R.string.read)) assertFalse(rig.text(id), rig.shows(id))
        rig.open { PlayerScreen(it, "dracula") }
        for (id in listOf(R.string.characters, R.string.ask)) assertFalse(rig.text(id), rig.shows(id))
    }

    /** The server no longer accepts the sign-in. Library and books stay open, with a note. */
    @Test
    fun anExpiredSignInKeepsTheLibraryOpen() = ScreenRig().use { rig ->
        TokenVault(rig.shell.context).save(null)
        rig.lorecue.api.logout()
        assertTrue(!rig.lorecue.api.loggedIn && rig.lorecue.hasAccount)
        rig.open { LibraryScreen(it) }
        assertTrue(rig.texts().toString(), rig.texts().any { it.contains("sign in again", ignoreCase = true) })
        assertTrue("Dracula" in rig.texts())
    }

    /** Bookmarks that are only on the phone. Signing out says so first, and only then everything is gone. */
    @Test
    fun signingOutSaysWhatWouldBeLost() = ScreenRig(lore = false).use { rig ->
        rig.lorecue.read.toggleBookmark("k", 5)
        rig.open { SettingsScreen(it) }
        rig.tap(rig.text(R.string.sign_out))
        val dialog = checkNotNull(rig.dialog())
        assertTrue(rig.texts(dialog).toString(), rig.texts(dialog).any { rig.text(R.string.sign_out_reading) in it })
        rig.tap(rig.text(R.string.cancel), dialog)
        assertTrue(rig.lorecue.hasAccount && rig.lorecue.read.bookmarks("k").size == 1)
        rig.tap(rig.text(R.string.sign_out))
        rig.tap(rig.text(R.string.sign_out), checkNotNull(rig.dialog()))
        rig.waitFor("Signing out") { !rig.lorecue.hasAccount }
        rig.waitFor("Deleting") { rig.lorecue.read.bookmarks("k").isEmpty() }
        assertTrue(rig.server.requests.any { it.first == "POST /logout" })
        assertFalse(rig.lorecue.api.loggedIn)
    }

    /** Android hands over "Play Dracula on Lorecue" as an intent, and only one app activity takes it. */
    @Test
    fun voiceRequestsReachTheApp() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val intent = android.content.Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(app.packageName).addCategory(android.content.Intent.CATEGORY_DEFAULT)
        assertEquals(listOf(MainActivity::class.java.name), app.packageManager.queryIntentActivities(intent, 0).map { it.activityInfo.name })
    }

    @Test
    fun theQuestionBodyIsPlainJson() {
        val o = JSONObject(io.github.gittezla.lorecue.data.BookChat.request("Who?", 3, emptyList(), "v1"))
        assertEquals(setOf("question", "until", "history", "version"), o.keys().asSequence().toSet())
    }
}
