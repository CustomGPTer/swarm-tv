package uk.jj.swarm

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Base64
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class LocalLink(val network: Network, val address: Inet4Address)

@Suppress("DEPRECATION")
internal fun localLink(context: Context): LocalLink {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    cm.allNetworks.forEach { network ->
        val caps = cm.getNetworkCapabilities(network) ?: return@forEach
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@forEach
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@forEach
        val address = cm.getLinkProperties(network)?.linkAddresses?.map { it.address }
            ?.filterIsInstance<Inet4Address>()?.firstOrNull { it.isSiteLocalAddress }
        if (address != null) return LocalLink(network, address)
    }
    throw java.io.IOException("Connect to a local Wi-Fi or Ethernet network with IPv4 to use phone handoff.")
}

/** A one-use AES-GCM key is carried only by the QR displayed on the receiving device. */
internal class LocalConfigHandoff(context: Context) : AutoCloseable {
    private val net = localLink(context)
    private val key = random(32)
    private val tag = random(16)
    private val receiver = LocalReceiver(net.address)
    val qr = Uri.Builder().scheme("swarmtv").authority("vpn-handoff")
        .appendQueryParameter("host", net.address.hostAddress)
        .appendQueryParameter("port", receiver.port.toString())
        .appendQueryParameter("tag", encode(tag))
        .appendQueryParameter("key", encode(key)).build().toString()

    fun receive(): String? = receiver.receive { client ->
        client.soTimeout = 2_000
        runCatching {
            val input = DataInputStream(client.getInputStream())
            val size = input.readInt()
            require(size in 17..131_088)
            val iv = ByteArray(12).also(input::readFully)
            val encrypted = ByteArray(size).also(input::readFully)
            val data = cipher(Cipher.DECRYPT_MODE, key, iv, tag).doFinal(encrypted)
            try {
                require(data.isNotEmpty() && receiver.open)
                val text = data.decodeToString(throwOnInvalidSequence = true)
                client.getOutputStream().write(1)
                text
            } finally { data.fill(0) }
        }.getOrNull()
    }

    override fun close() {
        receiver.close()
        key.fill(0)
    }

    companion object {
        private fun random(size: Int) = ByteArray(size).apply { SecureRandom().nextBytes(this) }
        private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
        private fun decode(text: String) = Base64.decode(text, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
        private fun cipher(mode: Int, key: ByteArray, iv: ByteArray, tag: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            updateAAD(tag)
        }

        fun send(context: Context, ticket: String, data: ByteArray) {
            val uri = Uri.parse(ticket)
            require(uri.scheme == "swarmtv" && uri.host == "vpn-handoff" && data.size in 1..131_072)
            val host = uri.getQueryParameter("host").orEmpty().split('.').map { it.toIntOrNull() }
            require(host.size == 4 && host.all { it != null && it in 0..255 })
            val ip = java.net.InetAddress.getByAddress(host.map { it!!.toByte() }.toByteArray())
            require(ip.isSiteLocalAddress)
            val port = uri.getQueryParameter("port")?.toIntOrNull() ?: error("Missing port")
            require(port in 1024..65535)
            val key = decode(uri.getQueryParameter("key").orEmpty())
            val tag = decode(uri.getQueryParameter("tag").orEmpty())
            require(key.size == 32 && tag.size == 16)
            val nonce = random(12)
            val encrypted = try { cipher(Cipher.ENCRYPT_MODE, key, nonce, tag).doFinal(data) } finally { key.fill(0); data.fill(0) }
            localLink(context).network.socketFactory.createSocket().use { socket ->
                socket.soTimeout = 3_000
                socket.connect(InetSocketAddress(ip, port), 3_000)
                val out = DataOutputStream(socket.getOutputStream())
                out.writeInt(encrypted.size)
                out.write(nonce)
                out.write(encrypted)
                out.flush()
                check(socket.getInputStream().read() == 1)
            }
        }
    }
}
