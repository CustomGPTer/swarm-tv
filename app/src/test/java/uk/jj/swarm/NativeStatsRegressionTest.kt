package uk.jj.swarm

import android.app.Application
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.AlertListener
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NativeStatsRegressionTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }

    @Test fun wildcardAlertsDoNotReceiveSessionStats() {
        val wildcard = AtomicInteger()
        val explicit = CountDownLatch(1)
        val session = SessionManager(false)
        session.addListener(object : AlertListener {
            override fun types(): IntArray? = null
            override fun alert(alert: Alert<*>) {
                if (alert.type() == AlertType.SESSION_STATS) wildcard.incrementAndGet()
            }
        })
        session.addListener(object : AlertListener {
            override fun types() = intArrayOf(AlertType.SESSION_STATS.swig())
            override fun alert(alert: Alert<*>) { explicit.countDown() }
        })
        val settings = SettingsPack().listenInterfaces("")
        settings.setEnableDht(false)
        settings.setEnableLsd(false)
        try {
            session.start(SessionParams(settings))
            repeat(3) { session.postSessionStats(); explicit.await(1, TimeUnit.SECONDS) }
            assertTrue("The explicit registration received session stats", explicit.await(2, TimeUnit.SECONDS))
            Thread.sleep(100)
            assertEquals("The app's wildcard listener form is filtered for stats", 0, wildcard.get())
        } finally { session.stop() }
    }
}
