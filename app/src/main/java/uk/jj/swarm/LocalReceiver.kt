package uk.jj.swarm

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Owns the listener and current connection for the entire lifetime of a one-use QR handoff. */
internal class LocalReceiver(address: InetAddress, lifetimeMs: Long = 120_000L) : AutoCloseable {
    private val listener = ServerSocket().apply { bind(InetSocketAddress(address, 0), 2) }
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lifetimeMs)
    private var active: Socket? = null
    private var expiry: ScheduledFuture<*>? = null
    val port = listener.localPort
    val open get() = !listener.isClosed && System.nanoTime() < deadline

    init {
        synchronized(this) { expiry = clock.schedule(::close, lifetimeMs, TimeUnit.MILLISECONDS) }
    }

    fun <T> receive(read: (Socket) -> T?): T? {
        while (open) {
            val client = try { listener.accept() } catch (_: SocketException) { return null }
            synchronized(this) {
                if (!open) { client.close(); return null }
                active = client
            }
            val result = try { client.use(read) } finally {
                synchronized(this) { if (active === client) active = null }
            }
            if (result != null && open) return result
        }
        return null
    }

    @Synchronized override fun close() {
        expiry?.cancel(false)
        expiry = null
        runCatching { listener.close() }
        runCatching { active?.close() }
        active = null
    }

    private companion object {
        val clock = ScheduledThreadPoolExecutor(1) { work -> Thread(work, "Swarm TV handoff expiry").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }
}

/** Disposes a receiver even when its creation races closing the Compose dialog. */
internal class HandoffOwner<T : AutoCloseable> : AutoCloseable {
    private var resource: T? = null
    private var closed = false

    @Synchronized fun own(next: T): T {
        if (closed) next.close() else resource = next
        return next
    }

    @Synchronized override fun close() {
        closed = true
        resource?.close()
        resource = null
    }
}
