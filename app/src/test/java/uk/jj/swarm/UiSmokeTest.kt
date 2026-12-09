package uk.jj.swarm

import android.app.Application
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uk.jj.swarm.engine.Engine

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiSmokeTest {
    companion object {
        @BeforeClass @JvmStatic fun native() {
            NativeLib.load()
            MainActivity.openingOff = true
        }
    }

    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun see(text: String) {
        rule.waitUntil(15_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun phoneShellAndSettingsOpenWithNetworkPaused() {
        try {
            see("Welcome to Swarm TV")
            rule.onNodeWithText("Continue").performClick()
            see("Your transfer queue is empty")
            see("VPN required")

            Ui.tab.value = 1
            see("Latest from your sources")
            Ui.tab.value = 3
            see("In Gallery")
            Ui.tab.value = 4
            see("Include device music")
            see("No music here yet")
            Ui.tab.value = 5
            see("Settings and preferences")

            val pages = listOf("vpn" to "Built-in WireGuard", "settings" to "Bandwidth", "dht" to "DHT index",
                "sources" to "Check sources", "rss" to "No feeds yet", "watch" to "Nothing on your watchlist",
                "create" to "Create", "stats" to "Last 12 months", "browser" to "Browser", "help" to "How to use Swarm TV",
                "about" to "Developed by Jonathan Jackson ©")
            for ((route, expected) in pages) {
                Ui.go.value = route
                see(expected)
                Ui.go.value = "back"
                see("Settings and preferences")
            }
        } finally {
            Engine.stopSession()
        }
    }
}
