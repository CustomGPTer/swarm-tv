package uk.jj.swarm.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.Inet4Address
import java.net.Inet6Address

/** Only the default network assigned to this app can satisfy the protection gate. */
object Net {
    data class Route(val network: Network, val device: String, val ipv6: Boolean)
    enum class Protection { REQUIRED, VERIFYING, EXTERNAL, WIREGUARD }

    val protection = MutableStateFlow(Protection.REQUIRED)
    @Volatile var connected = false
        private set
    internal enum class Transport { LOCAL, CELLULAR, UNKNOWN }
    @Volatile internal var transport = Transport.UNKNOWN
        private set
    private val physical = mutableMapOf<Network, NetworkCapabilities>()
    @Volatile var vpnDetected = false
        private set
    @Volatile private var route: Route? = null
    @Volatile private var manager: ConnectivityManager? = null
    @Volatile private var switching = false
    @Volatile private var wireGuard = false
    @Volatile private var handshake = 0L
    @Volatile private var boundNetwork: Network? = null
    @Volatile private var lastBind = 0L

    @Synchronized fun init(context: Context) {
        if (manager != null) return
        val cm = context.getSystemService(ConnectivityManager::class.java)
        manager = cm
        VpnCheck.attach(context)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) {
                if (route?.network == network) setRoute(null)
                refresh()
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
            override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) = refresh()
        })
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    synchronized(this@Net) { physical[network] = caps; refresh() }
                }

                override fun onLost(network: Network) {
                    synchronized(this@Net) { physical.remove(network); refresh() }
                }
            },
        )
        refresh()
    }

    /** Clearing the process binding is reserved for explicit WireGuard setup. */
    @Synchronized fun beginSwitch() {
        switching = true
        setRoute(null)
        manager?.bindProcessToNetwork(null)
        boundNetwork = null
        protection.value = Protection.VERIFYING
    }

    @Synchronized fun finishSwitch(internal: Boolean) {
        wireGuard = internal
        handshake = 0
        switching = false
        refresh()
    }

    @Synchronized fun reportHandshake(epochMillis: Long) {
        if (handshake != epochMillis) {
            handshake = epochMillis
            refresh()
        }
    }

    fun current(): Route? {
        val candidate = route ?: return null
        val cm = manager ?: return null
        return try {
            candidate.takeIf { cm.activeNetwork == candidate.network && (!wireGuard || handshakeIsCurrent()) }
        } catch (_: RuntimeException) { null }
    }

    private fun handshakeIsCurrent() = handshake > 0L && System.currentTimeMillis() - handshake in 0..180_000L

    @Synchronized fun refresh() {
        val cm = manager ?: return
        val network = cm.activeNetwork
        val capabilities = network?.let(cm::getNetworkCapabilities)
        connected = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        vpnDetected = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val before = transport
        transport = classifyTransport(capabilities).let { detected ->
            if (detected != Transport.UNKNOWN || !vpnDetected || !wireGuard) detected
            else physical.values.map(::classifyTransport).distinct().singleOrNull() ?: Transport.UNKNOWN
        }
        val properties = if (vpnDetected && !switching) network?.let(cm::getLinkProperties) else null
        val candidate = properties?.let { links ->
            val device = links.interfaceName
            val v6 = covers(links, true)
            val requiresV6 = links.linkAddresses.any { it.address is Inet6Address && !it.address.isLinkLocalAddress } ||
                links.dnsServers.any { it is Inet6Address } ||
                (Build.VERSION.SDK_INT >= 33 && links.routes.any { it.destination.address is Inet6Address && it.type == RouteInfo.RTN_THROW })
            if (network == null || device.isNullOrBlank() || links.dnsServers.isEmpty() ||
                !covers(links, false) || (requiresV6 && !v6)) null
            else Route(network, device, v6)
        }
        // 1.0.5: another app's VPN that doesn't hide your address (an ad blocker, firewall or monitor) isn't protection.
        VpnCheck.seen(cm, vpnDetected && !wireGuard && !switching, network, physical.keys.firstOrNull(), connected)
        val fresh = candidate?.takeIf { !wireGuard || handshakeIsCurrent() }?.takeIf { wireGuard || !VpnCheck.leaky }
        val now = SystemClock.elapsedRealtime()
        val routed = if (fresh == null) null else if (boundNetwork == fresh.network) fresh
            else if (lastBind == 0L || now - lastBind >= 150) {
                lastBind = now
                if (cm.bindProcessToNetwork(fresh.network)) {
                    boundNetwork = fresh.network
                    fresh
                } else null
            } else null
        setRoute(routed)
        if (before != transport && routed != null) Engine.onTransportChanged()
        protection.value = when {
            routed != null && wireGuard -> Protection.WIREGUARD
            routed != null -> Protection.EXTERNAL
            vpnDetected || switching || wireGuard -> Protection.VERIFYING
            else -> Protection.REQUIRED
        }
    }

    @Synchronized private fun setRoute(next: Route?) {
        val previous = route
        if (previous == next) return
        route = next
        uk.jj.swarm.Prefs.tick.value++
        if (previous != null) Engine.onVpnLost()
    }

    internal fun classifyTransport(capabilities: NetworkCapabilities?): Transport = when {
        capabilities == null -> Transport.UNKNOWN
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Transport.CELLULAR
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Transport.LOCAL
        else -> Transport.UNKNOWN
    }

    // Reject route exceptions even when a default route covers the same address range.
    internal fun covers(links: LinkProperties, ipv6: Boolean): Boolean {
        val routes = links.routes.filter {
            if (ipv6) it.destination.address is Inet6Address else it.destination.address is Inet4Address
        }
        if (routes.any { (Build.VERSION.SDK_INT >= 33 && it.type != RouteInfo.RTN_UNICAST) || it.`interface` != links.interfaceName }) return false
        val prefixes = routes.map { it.destination }
        return prefixes.any { it.prefixLength == 0 } ||
            (prefixes.any { it.prefixLength == 1 && it.address.address[0].toInt() >= 0 } &&
             prefixes.any { it.prefixLength == 1 && it.address.address[0].toInt() < 0 })
    }

}

object VpnGuard {
    private var wasProtected = false
    private const val ALERT_ID = 7701
    fun blocking(): Boolean = Net.current() == null

    @Synchronized fun update(context: Context) {
        val protected = !blocking()
        if (wasProtected && !protected) Notify.alert(
            context, ALERT_ID, "VPN disconnected",
            "Swarm TV paused torrent traffic. Active transfers resume when VPN protection is restored.", Notify.CH_VPN
        )
        wasProtected = protected
    }
}
