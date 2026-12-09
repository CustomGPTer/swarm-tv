package uk.jj.swarm

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.RouteInfo
import org.junit.Assert.assertNotNull
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.ShadowStatFs
import uk.jj.swarm.engine.Net
import java.net.InetAddress

/** Models Android VPN capabilities while restricting the native test session to loopback. */
internal object LoopbackVpn {
    fun connect(context: Context, transport: Int = NetworkCapabilities.TRANSPORT_WIFI) {
        Prefs.init(context)
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(manager)
        val info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true)
        shadow.setActiveNetworkInfo(info)
        val network = manager.activeNetwork!!
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).apply {
            addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            addTransportType(transport)
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        shadow.setNetworkCapabilities(network, capabilities)
        val links = LinkProperties()
        LinkProperties::class.java.getMethod("setInterfaceName", String::class.java).invoke(links, "lo")
        LinkProperties::class.java.getMethod("addDnsServer", InetAddress::class.java).invoke(links, InetAddress.getByName("127.0.0.1"))
        links.addRoute(route("0.0.0.0", 0, RouteInfo.RTN_UNICAST, "lo"))
        shadow.setLinkProperties(network, links)
        Net.init(context)
        Net.refresh()
        assertNotNull("The same route verification used in production must accept the simulated VPN", Net.current())
        TvTransferPolicy.choose("")
        ShadowStatFs.registerStats(Store.privateRoot(context).absolutePath, 1500000, 1000000, 1000000)
    }

    fun route(address: String, prefix: Int, type: Int, device: String? = null): RouteInfo =
        RouteInfo::class.java.getConstructor(IpPrefix::class.java, InetAddress::class.java, String::class.java,
            Int::class.javaPrimitiveType).newInstance(IpPrefix(InetAddress.getByName(address), prefix), null, device, type)
}
