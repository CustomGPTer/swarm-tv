package uk.jj.swarm.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import uk.jj.swarm.Prefs
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Swarm TV 1.0.5: spots an Android VPN that doesn't hide your IP address. Ad blockers, firewalls and traffic
 * monitors use Android's VPN slot too, but traffic still leaves from your own address. Swarm TV notes the internet
 * provider it sees without a VPN (one look-up at ipinfo.io when the network changes) and, when another app's VPN
 * connects, looks once more through it. If the address or provider is the same, that VPN doesn't count as protection.
 * The built-in WireGuard is never checked this way.
 */
object VpnCheck {
    /** 0 not checked yet, 1 hides your address, 2 doesn't hide it, 3 couldn't tell. */
    @Volatile var state = 0; internal set
    val leaky: Boolean get() = state == 2
    val notice = MutableStateFlow(false)
    @Volatile private var lastKey: String? = null
    @Volatile private var ctx: Context? = null
    private const val ID = 7702

    private val plain: OkHttpClient by lazy { OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).proxy(Proxy.NO_PROXY).build() }

    fun attach(c: Context) { ctx = c.applicationContext }

    /**
     * Called by [Net] on every network change. [externalVpn] is true when another app's VPN is the default network;
     * [physical] is a network that isn't a VPN, for the look-up without one.
     */
    fun seen(cm: ConnectivityManager, externalVpn: Boolean, n: Network?, physical: Network?, connected: Boolean) {
        val key = if (!connected) "none" else if (externalVpn) "vpn/$n" else "plain/$physical"
        if (key == lastKey) return
        lastKey = key
        if (!externalVpn) { state = 0; notice.value = false; cancel() }
        if (!connected) return
        val target = if (externalVpn) n else physical
        if (target == null) return
        if (externalVpn) state = 0
        thread(name = "swarmtv-vpn-check", isDaemon = true) {
            try { if (externalVpn) checkVpn(cm, target, physical) else baseline(cm, target) } catch (e: Throwable) { if (externalVpn) state = 3 }
        }
    }

    private class Seen(val ip: String, val org: String)

    private fun lookUp(n: Network): Seen? {
        val c = plain.newBuilder().socketFactory(n.socketFactory).dns(object : okhttp3.Dns { override fun lookup(hostname: String) = n.getAllByName(hostname).toList() }).build()
        val body = c.newCall(Request.Builder().url("https://ipinfo.io/json").build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return null
        val o = JSONObject(body)
        val ip = o.optString("ip"); if (ip.isBlank()) return null
        return Seen(ip, o.optString("org").trim().substringBefore(' ').uppercase())
    }

    private fun kind(cm: ConnectivityManager, n: Network?): String? {
        val caps = n?.let { cm.getNetworkCapabilities(it) } ?: return null
        return when { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"; caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"; else -> null }
    }

    private fun baseline(cm: ConnectivityManager, n: Network) {
        val k = kind(cm, n) ?: return
        val s = lookUp(n) ?: return
        Prefs.setQuiet("ipSeen_$k", "${s.ip}|${s.org}|${System.currentTimeMillis()}")
    }

    private fun checkVpn(cm: ConnectivityManager, vpnNet: Network, physical: Network?) {
        val k = kind(cm, physical)
        val before = k?.let { Prefs.getS("ipSeen_$it", "") }?.split('|')?.takeIf { it.size == 3 && (it[2].toLongOrNull() ?: 0) > System.currentTimeMillis() - 30L * 86400000 }
        val now = lookUp(vpnNet)
        state = when {
            now == null || before == null -> 3
            now.ip == before[0] || (now.org.isNotBlank() && now.org == before[1]) -> 2
            else -> 1
        }
        notice.value = state == 2
        Net.refresh()
        if (state == 2) ctx?.let { Notify.alert(it, ID, "Your VPN app isn't hiding your IP address",
            "It may be an ad blocker, firewall or traffic monitor rather than a VPN. Other people in a swarm would still see your own address, so Swarm TV keeps torrent traffic paused. Use a real VPN or the built-in WireGuard.", Notify.CH_VPN) }
    }

    private fun cancel() { try { ctx?.getSystemService(android.app.NotificationManager::class.java)?.cancel(ID) } catch (e: Exception) { } }
}
