package uk.jj.swarm

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.WindowManager
import androidx.media3.exoplayer.ExoPlayer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import uk.jj.swarm.play.PlayerActivity
import java.io.File

/** The player used to keep the screen on for as long as it was open, playing or not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerScreenTest {
    @Test fun theScreenMayGoOffOnceAVideoIsPaused() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        val film = File(ctx.cacheDir, "film.mkv").apply { writeBytes(ByteArray(2048)) }
        val c = Robolectric.buildActivity(PlayerActivity::class.java, Intent(ctx, PlayerActivity::class.java).putExtra("path", film.absolutePath).putExtra("title", "film")).setup()
        val a = c.get()
        val p = PlayerActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(a) as ExoPlayer
        try {
            fun flag() = a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
            fun view(v: android.view.View): Boolean = v.keepScreenOn || (v is android.view.ViewGroup && (0 until v.childCount).any { view(v.getChildAt(it)) })
            assertTrue("on while it opens", flag())
            p.playWhenReady = true; shadowOf(Looper.getMainLooper()).idle()
            p.playWhenReady = false; shadowOf(Looper.getMainLooper()).idle()
            assertFalse("may go off once paused", flag() || view(a.window.decorView))
        } finally { c.pause().stop().destroy() }
    }
}
