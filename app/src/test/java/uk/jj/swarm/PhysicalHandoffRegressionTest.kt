package uk.jj.swarm

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhysicalHandoffRegressionTest {
    @Suppress("DEPRECATION")
    @Test fun aVpnAdvertisingWifiCannotBeAdvertisedAsTheLanAddress() {
        val ctx = RuntimeEnvironment.getApplication()
        val manager = ctx.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(manager)
        shadow.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true))
        val vpn = requireNotNull(manager.activeNetwork)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(capabilities).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadow.setNetworkCapabilities(vpn, capabilities)
        shadow.setLinkProperties(vpn, addresses("10.8.0.2"))
        assertThrows(java.io.IOException::class.java) { localLink(ctx) }

        val lan: Network = ShadowNetwork.newInstance(102)
        shadow.addNetwork(lan, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true))
        val physical = ShadowNetworkCapabilities.newInstance()
        shadowOf(physical).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(physical).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadow.setNetworkCapabilities(lan, physical)
        shadow.setLinkProperties(lan, addresses("192.168.0.5"))
        val chosen = localLink(ctx)
        assertEquals(lan, chosen.network)
        assertEquals("192.168.0.5", chosen.address.hostAddress)
    }

    private fun addresses(address: String) = LinkProperties().apply {
        val link = LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
            .newInstance(InetAddress.getByName(address), 24)
        LinkProperties::class.java.getMethod("addLinkAddress", LinkAddress::class.java).invoke(this, link)
    }
}
