package uk.jj.swarm

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertEquals
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uk.jj.swarm.engine.Engine

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TvTestApplication::class, qualifiers = "w960dp-h540dp-television")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvPinLayoutTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun enlargedLayoutKeepsTheBottomRowAndFooterUsable() {
        val ctx = RuntimeEnvironment.getApplication()
        RuntimeEnvironment.setFontScale(1.50f)
        MainActivity.openingOff = true
        Prefs.init(ctx)
        Prefs.setB("onboarded", true)
        Prefs.setB("lockBio", false)
        AppLock.turnOn("1204")
        AppLock.init()
        try {
            ActivityScenario.launch<MainActivity>(Intent(ctx, MainActivity::class.java)).use { scenario ->
                scenario.onActivity { assertEquals(1.50f, it.resources.configuration.fontScale, 0.01f) }
                fun key(label: String) = rule.onNodeWithContentDescription(label).assertIsDisplayed()
                for (label in listOf("0", "Delete")) {
                    assertEquals(56f, key(label).fetchSemanticsNode().boundsInRoot.height, 0.01f)
                }
                rule.onNodeWithText("Downloads carry on while Swarm TV is locked.").assertIsDisplayed()
                key("1").performClick()
                key("9").performClick()
                key("Delete").performClick()
                for (digit in "204") key(digit.toString()).performClick()
                rule.onNodeWithText("Swarm TV is locked").assertDoesNotExist()
            }
        } finally {
            AppLock.turnOff()
            RuntimeEnvironment.setFontScale(1.0f)
            Engine.stopSession()
        }
    }
}
