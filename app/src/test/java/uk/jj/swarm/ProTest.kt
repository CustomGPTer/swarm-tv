package uk.jj.swarm

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.Net
import uk.jj.swarm.engine.VpnGuard
import uk.jj.swarm.search.Hit
import uk.jj.swarm.search.Provider
import uk.jj.swarm.search.SourceHealth

/** Swarm Pro's own features. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun sourceHealth() = runBlocking {
        Prefs.init(ctx)
        val good = object : Provider { override val name = "Good"; override fun search(q: String) = listOf(Hit("Good", "ubuntu 26.04", null, null, null, 1, 5, 1, 0, null)) }
        val c = SourceHealth.checkOne(ctx, good)
        assertEquals(SourceHealth.Health.GOOD, c.health); assertEquals(1, c.results)
        assertEquals("name:Good", SourceHealth.keyOf(good))
        val r = SourceRow(1, "site", "Linux Tracker", "https://linuxtracker.org/torrents/?q={query}", "", true)
        assertEquals(SourceHealth.keyOfBuiltIn("Linux Tracker"), SourceHealth.keyOf(r))
    }

    @Test fun sourceCheckHasAHardTimeLimit() = runBlocking {
        Prefs.init(ctx)
        val old = SourceHealth.limitMs
        SourceHealth.limitMs = 1500
        try {
            val stuck = object : Provider { override val name = "Stuck"; override fun search(q: String): List<Hit> { Thread.sleep(20_000); return emptyList() } }
            val t0 = System.currentTimeMillis()
            val c = SourceHealth.checkOne(ctx, stuck)
            assertTrue("gave up on time: ${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 5000)
            assertEquals(SourceHealth.Health.DEAD, c.health)
        } finally { SourceHealth.limitMs = old }
    }

    @Test fun appLockPin() {
        Prefs.init(ctx)
        AppLock.turnOn("4821")
        assertTrue(Prefs.lockOn)
        assertTrue(AppLock.check("4821")); assertFalse(AppLock.check("4822")); assertFalse(AppLock.check(""))
        assertFalse("only a salted hash is kept", Prefs.all().values.any { it == "4821" })
        AppLock.setPin("99887766"); assertTrue(AppLock.check("99887766")); assertFalse(AppLock.check("4821"))
        AppLock.turnOff(); assertFalse(Prefs.lockOn); assertFalse(AppLock.check("99887766"))
    }

    @Test fun secondSpeedLimits() {
        Prefs.init(ctx)
        val A = uk.jj.swarm.engine.AltSpeed
        Prefs.setB("altOn", false); assertFalse(A.active())
        Prefs.setB("altOn", true); Prefs.setB("altNow", false); Prefs.setB("altSched", false); assertFalse(A.active())
        Prefs.setB("altNow", true); assertTrue(A.active())
        Prefs.setB("altNow", false); Prefs.setB("altSched", true); Prefs.setI("altStart", 7); Prefs.setI("altEnd", 23)
        assertTrue("inside the hours", A.active(12)); assertFalse("outside the hours", A.active(2))
        Prefs.setI("altStart", 22); Prefs.setI("altEnd", 6); assertTrue("overnight window", A.active(23)); assertTrue(A.active(3)); assertFalse(A.active(12))
        Prefs.setB("altOn", false); Prefs.setB("altSched", false)
    }

    @Test fun historyAndStats() {
        Prefs.init(ctx)
        val dir = java.io.File(ctx.filesDir, "hist-test").apply { deleteRecursively(); mkdirs() }
        Engine.History.init(dir)
        val h = "0123456789abcdef0123456789abcdef01234567"
        assertNull(Engine.History.get(h))
        Engine.History.add(h, "Big Buck Bunny")
        assertEquals("Big Buck Bunny", Engine.History.get(h)!!.first)
        Stats.reset()
        Stats.add(1000, 500); Stats.add(2000, 0); Stats.save()
        assertEquals(3000L, Stats.allDown()); assertEquals(500L, Stats.allUp())
        assertEquals(3000L, Stats.months(12).last().down)
        assertEquals(12, Stats.months(12).size)
    }

    @Test fun historySurvivesRestart() {
        val dir = java.io.File(ctx.filesDir, "hist-file").apply { deleteRecursively(); mkdirs() }
        java.io.File(dir, "downloaded.txt").writeText("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\t1700000000000\tSintel (2010) 4K\n")
        // a fresh History reading the same file, as after Swarm Pro is reopened
        val cls = Class.forName("uk.jj.swarm.engine.Engine\$History")
        val h = cls.getDeclaredField("INSTANCE").get(null)
        cls.getDeclaredField("file").apply { isAccessible = true }.set(h, null)
        Engine.History.init(dir)
        assertEquals("Sintel (2010) 4K", Engine.History.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")!!.first)
        assertEquals(1700000000000L, Engine.History.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")!!.second)
    }

    @Test fun noVpnBlocksPeersTrackersAndHttp() {
        Prefs.init(ctx)
        Net.init(ctx)
        assertTrue(VpnGuard.blocking())
        assertNull(Net.current())
        assertTrue(uk.jj.swarm.engine.Scrape.scrape(listOf("a".repeat(40)), listOf("udp://127.0.0.1:1/announce")).isEmpty())
        assertNull(uk.jj.swarm.search.Http.text("http://127.0.0.1:1"))
        assertFalse(Prefs.getB("keepSearchHistory", false))
        assertEquals(0, Prefs.crawlMode)
    }
}
