package uk.jj.swarm

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HandoffLifetimeTest {
    @Test fun dismissingAReceiverClosesAnAcceptedConnection() {
        runReceiver(lifetime = 5_000, dismiss = true)
    }

    @Test fun expiryInterruptsAnAcceptedConnectionAndRejectsLateInput() {
        runReceiver(lifetime = 600, dismiss = false)
    }

    private fun runReceiver(lifetime: Long, dismiss: Boolean) {
        val loopback = InetAddress.getLoopbackAddress()
        val reader = Executors.newSingleThreadExecutor()
        try {
            LocalReceiver(loopback, lifetime).use { receiver ->
                val accepted = CountDownLatch(1)
                val result = reader.submit<String?> {
                    receiver.receive { socket ->
                        accepted.countDown()
                        try { socket.getInputStream().read() } catch (_: IOException) { }
                        "A response arriving after cancellation"
                    }
                }
                Socket(loopback, receiver.port).use { client ->
                    client.soTimeout = 2_000
                    assertTrue(accepted.await(1, TimeUnit.SECONDS))
                    if (dismiss) receiver.close()
                    assertNull(result.get(2, TimeUnit.SECONDS))
                    assertFalse(receiver.open)
                    assertEquals(-1, client.getInputStream().read())
                }
            }
        } finally { reader.shutdownNow() }
    }
}
