package io.github.gittezla.lorecue

import io.github.gittezla.lorecue.ui.LoreServerScreen
import io.github.gittezla.lorecue.ui.SettingsScreen
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The two ways from the app to the project page. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
class ProjectLinkTest {
    private fun opened() = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity?.dataString

    @Test
    fun theSettingsAndTheServerPageLeadToTheProject() = ScreenRig().use { rig ->
        rig.open { SettingsScreen(it) }
        rig.tap("Lorecue on GitHub")
        assertEquals("https://github.com/gittezla/lorecue", opened())
        rig.open { LoreServerScreen(it) }
        rig.tap("How to set one up")
        assertEquals("https://github.com/gittezla/lorecue#3-start-the-lorecue-server", opened())
    }
}
