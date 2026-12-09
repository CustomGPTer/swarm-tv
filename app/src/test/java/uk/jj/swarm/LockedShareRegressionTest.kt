package uk.jj.swarm

import android.app.Application
import android.content.Intent
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LockedShareRegressionTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun androidShareWaitsForThePinBeforeEnteringTheQueue() {
        val ctx = RuntimeEnvironment.getApplication()
        val hash = "a8".repeat(20)
        Prefs.init(ctx)
        Prefs.setB("onboarded", true)
        Prefs.setB("lockBio", false)
        TvTransferPolicy.choose("")
        AppLock.turnOn("1234")
        AppLock.init()
        val intent = Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_SEND)
            .setType("text/plain").putExtra(Intent.EXTRA_TEXT, Magnet.build(hash, "Locked share fixture"))
        try {
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                rule.waitUntil(10_000) { Engine.ready.value }
                rule.onNodeWithText("Swarm TV is locked").assertExists()
                assertFalse(Engine.has(hash))
                scenario.recreate()
                rule.onNodeWithText("Swarm TV is locked").assertExists()
                assertFalse(Engine.has(hash))
                for (digit in "1234") rule.onNodeWithContentDescription(digit.toString()).performClick()
                rule.onNodeWithText("Swarm TV is locked").assertDoesNotExist()
                rule.waitUntil(30_000) { Engine.accepted(hash) }
                scenario.onActivity { assertTrue(it.window.attributes.flags and FLAG_SECURE != 0) }
                rule.runOnIdle { AppLock.turnOff() }
                scenario.onActivity { assertTrue(it.window.attributes.flags and FLAG_SECURE == 0) }
                rule.runOnIdle { AppLock.turnOn("1234") }
                scenario.onActivity { assertTrue(it.window.attributes.flags and FLAG_SECURE != 0) }
            }
        } finally {
            AppLock.turnOff()
            Engine.stopSession()
        }
    }
}
