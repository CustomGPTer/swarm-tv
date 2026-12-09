package uk.jj.swarm

import android.content.Context
import android.net.VpnService
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uk.jj.swarm.engine.Net
import java.io.File
import java.io.StringReader
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object WireGuard {
    data class Profile(val id: String, val name: String, val endpoint: String)
    data class Status(val active: Profile? = null, val working: Boolean = false, val handshake: Long = 0, val error: String? = null)
    private data class Saved(val profile: Profile, val config: String)
    val profiles = MutableStateFlow<List<Profile>>(emptyList())
    val status = MutableStateFlow(Status())
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private const val KEY_ALIAS = "swarmtv.wireguard.profiles.v1"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private lateinit var app: Context
    private var backend: GoBackend? = null
    private var tunnel: Tunnel? = null

    fun init(context: Context) {
        app = context.applicationContext
        worker.launch {
            synchronized(lock) { runCatching { publish(read()) }.onFailure { status.value = Status(error = "Saved VPN profiles could not be opened.") } }
            while (true) {
                val newest = synchronized(lock) {
                    val running = tunnel
                    val owner = backend
                    if (running == null || owner == null || owner.getState(running) != Tunnel.State.UP) 0L
                    else runCatching {
                        val stats = owner.getStatistics(running)
                        stats.peers().maxOfOrNull { stats.peer(it)?.latestHandshakeEpochMillis() ?: 0L } ?: 0L
                    }.getOrDefault(0L)
                }
                if (!status.value.working && status.value.handshake != newest) status.value = status.value.copy(handshake = newest)
                Net.reportHandshake(newest)
                delay(1_500)
            }
        }
    }

    fun save(name: String, text: String): String? = synchronized(lock) {
        if (name.isBlank() || name.length > 48 || text.length > 131_072) return "Enter a profile name of up to 48 characters and a valid config."
        val config = try { parse(text) } catch (error: com.wireguard.config.BadConfigException) {
            return when (error.location.name) {
                "ADDRESS" -> "Check the VPN addresses and their CIDR prefix lengths."
                "DNS" -> "Enter valid VPN DNS addresses."
                "PRIVATE_KEY" -> "Check the private key from your WireGuard provider."
                "PUBLIC_KEY" -> "Check the server public key."
                "PRE_SHARED_KEY" -> "Check the preshared key."
                "ENDPOINT" -> "Enter a valid server host and port."
                "ALLOWED_IPS" -> "Check the VPN route prefixes."
                else -> "Check the WireGuard profile format."
            }
        } catch (error: IllegalArgumentException) {
            return error.message?.takeIf { it in profileRequirements } ?: "Check the WireGuard profile."
        } catch (_: Exception) { return "Could not read the WireGuard profile." }
        val list = try { read() } catch (_: Exception) { return "Could not open your saved VPN profiles." }
        if (list.size >= 24) return "Delete an unused profile before adding another."
        if (list.any { it.profile.name.equals(name.trim(), true) }) return "That name is already in use."
        val profile = Profile(UUID.randomUUID().toString(), name.trim(), config.peers.single().endpoint.get().toString())
        runCatching { write(list + Saved(profile, config.toWgQuickString())) }
            .fold(onSuccess = { null }, onFailure = { "Could not save your VPN profile." })
    }

    fun delete(profile: Profile) = synchronized(lock) {
        if (status.value.active?.id == profile.id) return@synchronized false
        runCatching { write(read().filter { it.profile.id != profile.id }) }.isSuccess
    }

    fun connect(profile: Profile) {
        if (status.value.working) return
        status.value = status.value.copy(working = true, error = null)
        worker.launch {
            synchronized(lock) {
                if (VpnService.prepare(app) != null) {
                    status.value = status.value.copy(working = false, error = "Android VPN permission is required. Check Always-on VPN in Android settings.")
                    return@synchronized
                }
                Net.beginSwitch()
                var internal = false
                try {
                    val config = parse(read().first { it.profile.id == profile.id }.config)
                    val owner = backend ?: GoBackend(app).also { backend = it }
                    val next = object : Tunnel {
                        override fun getName() = "SwarmTV"
                        override fun onStateChange(newState: Tunnel.State) {
                            if (newState == Tunnel.State.DOWN && tunnel === this && !status.value.working) {
                                tunnel = null
                                status.value = Status()
                                Net.finishSwitch(false)
                            }
                        }
                    }
                    val routed = Config.Builder().setInterface(forApp(config)).addPeers(config.peers).build()
                    check(owner.setState(next, Tunnel.State.UP, routed) == Tunnel.State.UP)
                    tunnel = next
                    internal = true
                    status.value = Status(active = profile)
                } catch (_: Exception) {
                    internal = tunnel?.let { backend?.getState(it) == Tunnel.State.UP } ?: false
                    status.value = Status(active = status.value.active.takeIf { internal },
                        error = "Could not start WireGuard. Check the endpoint, VPN settings and network connection.")
                } catch (_: LinkageError) {
                    status.value = Status(error = "WireGuard is unavailable on this device.")
                } finally {
                    Net.finishSwitch(internal)
                }
            }
        }
    }

    fun disconnect() {
        if (status.value.working || status.value.active == null) return
        status.value = status.value.copy(working = true)
        worker.launch {
            synchronized(lock) {
                Net.beginSwitch()
                val running = tunnel
                val stopped = runCatching {
                    if (running != null) backend?.setState(running, Tunnel.State.DOWN, null)
                    tunnel = null
                }.isSuccess
                status.value = if (stopped) Status() else status.value.copy(working = false, error = "Use Android VPN settings to disconnect.")
                Net.finishSwitch(!stopped)
            }
        }
    }

    private val profileRequirements = listOf(
        "Use exactly one WireGuard peer.",
        "Enter at least one VPN address.",
        "Enter VPN DNS addresses.",
        "Enter a server host and port.",
        "Include a full IPv4 route.",
        "Include a full IPv6 route when using an IPv6 address.",
    )

    private fun parse(text: String): Config {
        // Ignore wg-quick platform scripts and app inclusion rules. Android's scope is set below.
        val ignore = setOf("includedapplications", "excludedapplications", "preup", "postup", "predown", "postdown", "table", "saveconfig")
        val content = text.lineSequence().filterNot { it.substringBefore('=').trim().lowercase() in ignore }.joinToString("\n")
        val input = Config.parse(StringReader(content).buffered())
        require(input.peers.size == 1) { profileRequirements[0] }
        val peer = input.peers.single()
        require(input.`interface`.addresses.isNotEmpty()) { profileRequirements[1] }
        require(input.`interface`.dnsServers.isNotEmpty()) { profileRequirements[2] }
        require(peer.endpoint.isPresent) { profileRequirements[3] }
        val allowed = peer.allowedIps.map { it.toString() }.toSet()
        require("0.0.0.0/0" in allowed || setOf("0.0.0.0/1", "128.0.0.0/1").all(allowed::contains)) { profileRequirements[4] }
        if (input.`interface`.addresses.any { it.address is java.net.Inet6Address }) {
            require(peer.allowedIps.any { it.address is java.net.Inet6Address && it.mask == 0 }) { profileRequirements[5] }
        }
        val configured = Peer.Builder().setPublicKey(peer.publicKey).setEndpoint(peer.endpoint.get())
            .setPersistentKeepalive(25)
        peer.preSharedKey.ifPresent { configured.setPreSharedKey(it) }
        peer.allowedIps.forEach { configured.addAllowedIp(it) }
        return Config.Builder().setInterface(input.`interface`).addPeer(configured.build()).build()
    }

    private fun forApp(config: Config): Interface {
        val original = config.`interface`
        val builder = Interface.Builder().setKeyPair(original.keyPair).addAddresses(original.addresses)
            .addDnsServers(original.dnsServers).addDnsSearchDomains(original.dnsSearchDomains).includeApplication(app.packageName)
        original.mtu.ifPresent { builder.setMtu(it) }
        original.listenPort.ifPresent { builder.setListenPort(it) }
        return builder.build()
    }

    private fun file() = AtomicFile(File(app.noBackupFilesDir, "vpn-profiles.bin"))
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(KEY_ALIAS, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    private fun read(): List<Saved> {
        val bytes = try { file().readFully() } catch (_: java.io.FileNotFoundException) { return emptyList() }
        require(bytes.size in 29..3_500_000 && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        val rows = JSONArray(cipher.doFinal(bytes, 13, bytes.size - 13).decodeToString())
        return List(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            Saved(Profile(row.getString("id"), row.getString("name"), row.getString("endpoint")), row.getString("config"))
        }
    }

    private fun publish(list: List<Saved>) { profiles.value = list.map { it.profile } }
    private fun write(list: List<Saved>) {
        val rows = JSONArray()
        list.forEach { (profile, config) ->
            rows.put(JSONObject().put("id", profile.id).put("name", profile.name).put("endpoint", profile.endpoint).put("config", config))
        }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        val destination = file()
        val out = destination.startWrite()
        try {
            out.write(1)
            out.write(cipher.iv)
            out.write(cipher.doFinal(rows.toString().encodeToByteArray()))
            destination.finishWrite(out)
        } catch (e: Exception) {
            destination.failWrite(out)
            throw e
        }
        publish(list)
    }
}
