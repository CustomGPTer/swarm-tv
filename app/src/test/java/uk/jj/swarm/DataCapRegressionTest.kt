package uk.jj.swarm

import android.app.Application
import android.net.NetworkCapabilities
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.DataCap
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.Net

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DataCapRegressionTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }

    @Test fun meetingTheCellularCapBlocksNetworkWork() {
        val ctx = RuntimeEnvironment.getApplication()
        LoopbackVpn.connect(ctx, NetworkCapabilities.TRANSPORT_CELLULAR)
        Prefs.setB("wifiOnly", false)
        Prefs.setI("dataCapMb", 1)
        DataCap.reset()
        try {
            Engine.start(ctx)
            val timeout = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
            while (!Engine.ready.value && Engine.events.value.isNullOrBlank() && System.nanoTime() < timeout) Thread.sleep(25)
            assertTrue(Engine.events.value.orEmpty().ifBlank { "The native engine did not start within 30 seconds." }, Engine.ready.value)
            // The native session also samples its counters. Keep the simulated sequence on one counter stream.
            synchronized(Engine) {
                assertTrue(Engine.networkAllowed())
                Engine.recordPayload(700_000, 100_000, Net.Transport.CELLULAR)
                Engine.recordPayload(700_000, 100_000, Net.Transport.CELLULAR)
                assertEquals(800_000L, DataCap.used())
                assertEquals(800_000L, DataCap.usedBytes.value)
                assertTrue(Engine.networkAllowed())
                Engine.recordPayload(900_000, 200_000, Net.Transport.CELLULAR)
                assertEquals(1_100_000L, DataCap.used())
                assertEquals(1_100_000L, DataCap.usedBytes.value)
                assertFalse(Engine.networkAllowed())
                assertEquals("Mobile data limit reached for this month", Engine.blocked.value)
                assertEquals(1_100_000L, Prefs.getL("capUsed", 0))
                DataCap.reset()
                assertEquals(0L, DataCap.usedBytes.value)
            }
        } finally { Engine.stopSession() }
    }
}
