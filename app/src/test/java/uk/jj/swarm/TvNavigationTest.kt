package uk.jj.swarm

import android.app.Application
import android.app.UiModeManager
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uk.jj.swarm.engine.Engine

class TvTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        shadowOf(getSystemService(UiModeManager::class.java)).setCurrentModeType(Configuration.UI_MODE_TYPE_TELEVISION)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TvTestApplication::class, qualifiers = "w960dp-h540dp-television")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvNavigationTest {
    companion object {
        @BeforeClass @JvmStatic fun native() {
            NativeLib.load()
            MainActivity.openingOff = true
        }
    }

    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun see(text: String) {
        rule.waitUntil(12_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun key(code: Int) = rule.runOnUiThread {
        rule.activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        rule.activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    @Test fun startupSurvivesFirstFocusAndOffersVpnSetup() {
        try {
            see("Welcome to Swarm TV")
            rule.onNodeWithText("Continue").performClick()
            see("Your transfer queue is empty")
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            see("VPN required")
            rule.onNodeWithText("Why it’s required").performClick()
            see("Torrent peers can see the public IP address")
            rule.onNodeWithText("Close").performClick()
            rule.onNodeWithText("Set up VPN").performClick()
            see("Use your existing VPN")
            see("Built-in WireGuard")
        } finally {
            Engine.stopSession()
        }
    }
}
