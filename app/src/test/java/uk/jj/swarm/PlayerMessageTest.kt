package uk.jj.swarm

import android.app.AlertDialog
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import uk.jj.swarm.play.PlayerActivity
import java.io.File

/** What the player's screen says about a file it can't show. The test device has no decoders at all. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerMessageTest {
    private val app = RuntimeEnvironment.getApplication()

    /** Opens [name] in the player and waits for its message. */
    private fun message(name: String, bytes: ByteArray, use: (AlertDialog, PlayerActivity) -> Unit) {
        Prefs.init(app); ShadowAlertDialog.reset()
        val f = File(app.cacheDir, name).apply { writeBytes(bytes) }
        val c = Robolectric.buildActivity(PlayerActivity::class.java, Intent(app, PlayerActivity::class.java).putExtra("path", f.absolutePath).putExtra("title", name)).setup()
        val end = System.nanoTime() + 20_000_000_000L
        while (ShadowAlertDialog.getLatestAlertDialog() == null && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50)); Thread.sleep(20) }
        try { use(checkNotNull(ShadowAlertDialog.getLatestAlertDialog()) { "no message for $name" }, c.get()) } finally { c.pause().stop().destroy(); f.delete() }
    }
    private fun title(d: AlertDialog) = shadowOf(d).title.toString()
    private fun body(d: AlertDialog) = d.findViewById<TextView>(android.R.id.message).text.toString()
    private fun tiny() = checkNotNull(javaClass.classLoader!!.getResourceAsStream("tiny.mp4")).use { it.readBytes() }

    @Test fun aPictureThatCantBeShownSaysSo() = message("film.mp4", tiny()) { d, a ->
        assertEquals("Can't show the picture", title(d))
        assertTrue(body(d), body(d).startsWith("This player can't show this video.") && body(d).contains("Another player app"))
        assertEquals("Open with…", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals("no sound to offer here", View.GONE, d.getButton(AlertDialog.BUTTON_NEUTRAL).visibility)
        assertFalse(a.isFinishing)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Close closes the player", a.isFinishing)
    }

    @Test fun aDamagedFileSaysSoAtOnce() {
        // A part of the picture's description with no size, which the player used to read for ever.
        val b = tiny(); val text = String(b, Charsets.ISO_8859_1); val moov = text.lastIndexOf("moov")
        fun at(t: String) = text.indexOf(t, moov) - 4
        fun int(i: Int) = java.nio.ByteBuffer.wrap(b).getInt(i)
        val extra = java.nio.ByteBuffer.allocate(56).putInt(56).put("sinf".toByteArray()).putInt(0).put("free".toByteArray()).array()
        val end = at("avc1") + int(at("avc1"))
        val bad = b.copyOfRange(0, end) + extra + b.copyOfRange(end, b.size)
        for (t in listOf("moov", "trak", "mdia", "minf", "stbl", "stsd", "avc1")) java.nio.ByteBuffer.wrap(bad).putInt(at(t), int(at(t)) + extra.size)
        message("bad.mp4", bad) { d, _ -> assertEquals("Can't play this video", title(d)); assertTrue(body(d), body(d).startsWith("This file looks damaged")) }
    }

    @Test fun aFileThatIsntAVideoSaysSo() = message("film.mkv", ByteArray(4096) { 7 }) { d, _ ->
        assertEquals("Can't play this video", title(d)); assertTrue(body(d), body(d).startsWith("This player can't open this kind of file"))
    }

    @Test fun theMessageGoesWithTheScreen() {
        var shown: AlertDialog? = null
        message("film.mp4", tiny()) { d, _ -> shown = d; assertTrue(d.isShowing) }
        assertFalse(shown!!.isShowing)
    }
}
