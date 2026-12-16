package uk.jj.swarm.ui

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.VpnService
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.swarm.Fmt
import uk.jj.swarm.LocalConfigHandoff
import uk.jj.swarm.TvTransferPolicy
import uk.jj.swarm.Ui
import uk.jj.swarm.WireGuard
import uk.jj.swarm.engine.Net
import java.text.DateFormat
import java.util.Date

fun Context.isTelevision(): Boolean =
    getSystemService(UiModeManager::class.java).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION

fun Modifier.tvFocus(): Modifier = composed {
    if (!LocalContext.current.isTelevision()) return@composed this
    var focused by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    onFocusChanged { focused = it.isFocused }.drawWithContent {
        drawContent()
        val inset = 4.dp.toPx()
        if (focused && size.minDimension > inset * 2) {
            val origin = Offset(inset, inset)
            val bounds = Size(size.width - inset * 2, size.height - inset * 2)
            val corner = CornerRadius(10.dp.toPx())
            drawRoundRect(scheme.primary.copy(alpha = 0.09f), origin, bounds, corner)
            drawRoundRect(scheme.surface, origin, bounds, corner, style = Stroke(6.dp.toPx()))
            drawRoundRect(scheme.onSurface, origin, bounds, corner, style = Stroke(3.dp.toPx()))
        }
    }
}

private const val VPN_COPY = "Torrent peers can see the public IP address you connect from. A VPN routes transfers through its server so peers see the VPN server’s address. Swarm TV pauses its network activity when it loses protection."

@Composable
fun VpnBanner(onSetup: () -> Unit, expanded: Boolean = false) {
    val tv = LocalContext.current.isTelevision()
    val protection by Net.protection.collectAsState()
    var explanation by remember { mutableStateOf(false) }
    val secure = protection == Net.Protection.EXTERNAL || protection == Net.Protection.WIREGUARD
    val scheme = MaterialTheme.colorScheme
    val accent = if (secure) scheme.primary else Color(0xFFFFC983)
    val panel = if (secure) (if (isDark()) Color(0xFF122540) else Color(0xFFE7F2FF)) else Color(0xFF34261B)
    val ink = if (secure) scheme.onSurfaceVariant else Color(0xFFFFE6CC)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 7.dp),
        color = panel, border = BorderStroke(1.dp, accent.copy(alpha = .50f)), shape = RoundedCornerShape(14.dp),
    ) {
        Column(Modifier.padding(horizontal = 15.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(if (secure) Icons.Filled.VerifiedUser else Icons.Filled.GppMaybe, null, tint = accent)
                Column(Modifier.weight(1f)) {
                    Text(if (secure) "VPN protected" else "VPN required", fontWeight = FontWeight.Bold,
                        fontSize = if (tv) 20.sp else 17.sp, color = if (secure) scheme.onSurface else accent)
                    Text(when (protection) {
                        Net.Protection.EXTERNAL -> "Using your existing Android VPN"
                        Net.Protection.WIREGUARD -> "WireGuard is connected"
                        Net.Protection.VERIFYING -> if (uk.jj.swarm.engine.VpnCheck.leaky) "Your VPN app isn't hiding your IP address. It may be an ad blocker, firewall or traffic monitor rather than a VPN, so torrent traffic stays paused. Use a real VPN or the built-in WireGuard."
                            else "Waiting for a VPN route that covers Swarm TV."
                        else -> "Torrent traffic is paused."
                    }, color = ink, fontSize = if (tv) 15.sp else 12.sp, lineHeight = if (tv) 20.sp else 16.sp)
                }
                FilledTonalButton(onClick = onSetup, modifier = Modifier.tvFocus()) {
                    Text(if (secure) "Manage VPN" else "Set up VPN", fontSize = if (tv) 16.sp else 14.sp)
                }
            }
            if (expanded) Text(VPN_COPY, color = ink, fontSize = if (tv) 16.sp else 14.sp,
                lineHeight = if (tv) 23.sp else 20.sp, modifier = Modifier.padding(vertical = 8.dp))
            else if (!secure) TextButton(onClick = { explanation = true }, modifier = Modifier.tvFocus().heightIn(min = if (tv) 44.dp else 36.dp)) {
                Text("Why it’s required", color = accent, fontSize = if (tv) 15.sp else 14.sp)
            }
        }
    }
    if (explanation) AlertDialog(
        onDismissRequest = { explanation = false },
        icon = { Icon(Icons.Filled.Shield, null) },
        title = { Text("Why Swarm TV requires a VPN") },
        text = { Text(VPN_COPY) },
        confirmButton = { Button(onClick = { explanation = false; onSetup() }, modifier = Modifier.tvFocus()) { Text("Set up VPN") } },
        dismissButton = { TextButton(onClick = { explanation = false }, modifier = Modifier.tvFocus()) { Text("Close") } },
    )
}

@Composable
fun VpnScreen(nav: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val profiles by WireGuard.profiles.collectAsState()
    val status by WireGuard.status.collectAsState()
    val protection by Net.protection.collectAsState()
    var toConnect by remember { mutableStateOf<WireGuard.Profile?>(null) }
    var switching by remember { mutableStateOf<WireGuard.Profile?>(null) }
    var removing by remember { mutableStateOf<WireGuard.Profile?>(null) }
    var receiveFromPhone by remember { mutableStateOf(false) }
    var sendTicket by remember { mutableStateOf<String?>(null) }
    var sendConfirm by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<ProfileInput?>(null) }
    var editorError by remember(editor) { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val profile = toConnect
        toConnect = null
        if (profile != null && VpnService.prepare(context) == null) WireGuard.connect(profile)
        else message = "VPN permission was not granted. Check Android’s Always-on VPN setting if you want to switch providers."
    }
    fun connect(profile: WireGuard.Profile) {
        try {
            val request = VpnService.prepare(context)
            if (request == null) WireGuard.connect(profile)
            else { toConnect = profile; permission.launch(request) }
        } catch (_: Exception) {
            toConnect = null
            message = "Open Android VPN settings and check whether an Always-on VPN is active."
        }
    }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ticket = sendTicket
        sendTicket = null
        if (uri != null) {
            working = true
            scope.launch {
                val data = withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openInputStream(uri)?.buffered()?.use { input ->
                        val bytes = ByteArray(131_073)
                        var used = 0
                        while (used < bytes.size) {
                            val count = input.read(bytes, used, bytes.size - used)
                            if (count < 0) break
                            used += count
                        }
                        require(used < bytes.size)
                        bytes.copyOf(used).also { bytes.fill(0) }
                    } }.getOrNull()
                }
                if (data == null || data.isEmpty()) message = "Could not read the WireGuard config. Choose a .conf file under 128 KB."
                else if (ticket != null) {
                    val sent = withContext(Dispatchers.IO) { runCatching { LocalConfigHandoff.send(context, ticket, data) }.isSuccess }
                        message = if (sent) "Config sent. Name and save it on your TV." else "Could not send the config. Connect both devices to the same Wi-Fi or Ethernet network and open a new code."
                } else {
                    editor = ProfileInput(data.decodeToString())
                    data.fill(0)
                }
                working = false
            }
        }
    }
    fun openPicker() {
        runCatching { importFile.launch(arrayOf("*/*")) }
            .onFailure { sendTicket = null; message = "This device has no file picker. Receive the profile from a phone or add it manually." }
    }
    val scanTicket = rememberLauncherForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
        val value = result.contents
        if (value != null && value.startsWith("swarmtv://vpn-handoff?")) {
            sendTicket = value
            sendConfirm = true
        } else if (value != null) message = "Scan the VPN handoff code shown in Swarm TV."
    }

    BackPage("VPN", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            VpnBanner(onSetup = { openVpnSettings(context) }, expanded = true)
            SectionTitle(Icons.Filled.VpnLock, "Use your existing VPN")
            ValueRow("Android VPN settings", "", "Use a P2P-capable server. If split tunnelling is on, add Swarm TV to the protected apps.") { openVpnSettings(context) }
            if (protection == Net.Protection.VERIFYING && status.active == null) {
                Text("A compatible VPN needs a full internet route and VPN DNS for this app. If protection stays unverified, check the VPN’s split-tunnel settings.",
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SectionTitle(Icons.Filled.AdminPanelSettings, "Built-in WireGuard")
            Text("Use a profile from a P2P-capable VPN provider or your own server. WireGuard protects Swarm TV traffic on this device.",
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 5.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.padding(horizontal = 22.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = ::openPicker, enabled = !working && !status.working, modifier = Modifier.tvFocus()) {
                    Icon(Icons.Filled.FileOpen, null, Modifier.size(19.dp)); Spacer(Modifier.width(6.dp)); Text("Import .conf")
                }
                OutlinedButton(onClick = { editor = ProfileInput() }, enabled = !working && !status.working, modifier = Modifier.tvFocus()) { Text("Add manually") }
            }
            if (context.isTelevision()) ValueRow("Receive config from phone", "", "Send an encrypted .conf from Swarm TV on your phone.") { receiveFromPhone = true }
            else if (context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)) {
                ValueRow("Send a config to TV", "", "Scan the receiving TV’s code, then choose a WireGuard .conf file.") {
                    scanTicket.launch(com.journeyapps.barcodescanner.ScanOptions().setBeepEnabled(false).setPrompt("Scan Swarm TV’s VPN code"))
                }
            }
            if (working || status.working) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 22.dp))
            val error = message.ifBlank { status.error.orEmpty() }
            if (error.isNotBlank()) Text(error, modifier = Modifier.padding(horizontal = 22.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error)
            profiles.forEach { profile ->
                val active = profile.id == status.active?.id
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 6.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(12.dp),
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text(profile.name, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(profile.endpoint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (active) Text(
                            if (status.handshake > 0) "Last handshake · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(status.handshake))}"
                            else "Waiting for the VPN server’s first handshake",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (active) {
                                TextButton(onClick = WireGuard::disconnect, enabled = !status.working, modifier = Modifier.tvFocus()) { Text("Disconnect") }
                            } else {
                                TextButton(onClick = {
                                    message = ""
                                    switching = profile
                                }, enabled = !status.working, modifier = Modifier.tvFocus()) { Text("Connect") }
                                TextButton(onClick = { removing = profile }, enabled = !status.working, modifier = Modifier.tvFocus()) { Text("Delete") }
                            }
                        }
                    }
                }
            }
        }
    }
    if (receiveFromPhone) ReceiveConfigDialog({ receiveFromPhone = false }) { received ->
        receiveFromPhone = false
        editor = ProfileInput(received)
    }
    if (sendConfirm) AlertDialog(
        onDismissRequest = { sendConfirm = false; sendTicket = null },
        title = { Text("Send an encrypted VPN config?") },
        text = { Text("The file contains a private key. Continue only if you scanned the code on the TV you want to send it to.") },
        confirmButton = { Button(onClick = { sendConfirm = false; openPicker() }) { Text("Choose .conf file") } },
        dismissButton = { TextButton(onClick = { sendConfirm = false; sendTicket = null }) { Text("Cancel") } },
    )
    switching?.let { profile ->
        AlertDialog(onDismissRequest = { switching = null }, title = { Text("Switch VPN?") },
            text = { Text("Android runs one VPN per profile. Connecting ${profile.name} can disconnect your current VPN and change protection for other apps.") },
            confirmButton = { Button(onClick = { switching = null; connect(profile) }, modifier = Modifier.tvFocus()) { Text("Switch VPN") } },
            dismissButton = { TextButton(onClick = { switching = null }, modifier = Modifier.tvFocus()) { Text("Keep current VPN") } })
    }
    removing?.let { profile ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("Delete ${profile.name}?") },
            text = { Text("You’ll need the original config or keys to add this profile again.") },
            confirmButton = { Button(onClick = { removing = null; scope.launch { if (!withContext(Dispatchers.IO) { WireGuard.delete(profile) }) message = "Could not delete the profile." } }, modifier = Modifier.tvFocus()) { Text("Delete profile") } },
            dismissButton = { TextButton(onClick = { removing = null }, modifier = Modifier.tvFocus()) { Text("Cancel") } })
    }
    editor?.let { input ->
        EditProfile(input, working, editorError, { if (!working) editor = null }) { name, config ->
            working = true
            editorError = null
            scope.launch {
                val error = withContext(Dispatchers.IO) { WireGuard.save(name, config) }
                working = false
                if (error == null) editor = null else editorError = error
            }
        }
    }
}

private data class ProfileInput(val imported: String? = null, val name: String = "")

@Composable
private fun EditProfile(input: ProfileInput, working: Boolean, error: String?, close: () -> Unit, save: (String, String) -> Unit) {
    var name by remember { mutableStateOf(input.name) }
    var cfg by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var dns by remember { mutableStateOf("") }
    var publicKey by remember { mutableStateOf("") }
    var sharedKey by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("") }
    var ipv6 by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (input.imported == null) "New WireGuard profile" else "Name the imported profile") },
        properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
                OutlinedTextField(name, { name = it.take(48) }, label = { Text("Profile name") }, singleLine = true)
                if (input.imported == null) {
                    OutlinedTextField(address, { address = it }, label = { Text("VPN addresses (CIDR)") }, singleLine = true)
                    OutlinedTextField(dns, { dns = it }, label = { Text("VPN DNS addresses") }, singleLine = true)
                    OutlinedTextField(cfg, { cfg = it }, label = { Text("Private key") }, singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
                    OutlinedTextField(publicKey, { publicKey = it }, label = { Text("Server public key") }, singleLine = true)
                    OutlinedTextField(sharedKey, { sharedKey = it }, label = { Text("Preshared key (optional)") }, singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
                    OutlinedTextField(endpoint, { endpoint = it }, label = { Text("Server host:port") }, singleLine = true)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(ipv6, { ipv6 = it }); Text("Route IPv6 through VPN")
                    }
                }
            }
        },
        confirmButton = { Button(enabled = !working && name.isNotBlank() && (input.imported != null ||
            listOf(address, dns, cfg, publicKey, endpoint).all { it.isNotBlank() }),
            onClick = {
                save(name, input.imported ?: buildString {
                    appendLine("[Interface]")
                    appendLine("Address = ${address.trim()}")
                    appendLine("DNS = ${dns.trim()}")
                    appendLine("PrivateKey = ${cfg.trim()}")
                    appendLine("[Peer]")
                    appendLine("PublicKey = ${publicKey.trim()}")
                    if (sharedKey.isNotBlank()) appendLine("PresharedKey = ${sharedKey.trim()}")
                    appendLine("Endpoint = ${endpoint.trim()}")
                    appendLine("AllowedIPs = 0.0.0.0/0" + if (ipv6) ", ::/0" else "")
                })
            }, modifier = Modifier.tvFocus()) { Text("Save profile") } },
        dismissButton = { TextButton(onClick = close, enabled = !working, modifier = Modifier.tvFocus()) { Text("Cancel") } },
    )
}

private fun openVpnSettings(context: Context) {
    val opened = runCatching { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }.isSuccess
    if (!opened) Ui.say("Open the VPN app from your device’s launcher, then return to Swarm TV.")
}

@Composable
fun StorageDialog() {
    val context = LocalContext.current
    var destinations by remember { mutableStateOf(TvTransferPolicy.destinations(context)) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(900)
            destinations = withContext(Dispatchers.IO) { TvTransferPolicy.destinations(context) }
        }
    }
    AlertDialog(
        onDismissRequest = { TvTransferPolicy.choose(null) }, title = { Text("Choose download storage") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("New transfers use this location. You can change it later in Settings.")
                if (destinations.size == 1) Text("Plug in compatible USB storage to see it here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                destinations.forEach { destination ->
                    TextButton(onClick = { TvTransferPolicy.choose(destination.path) }, modifier = Modifier.fillMaxWidth().tvFocus()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(destination.label, fontWeight = FontWeight.Bold)
                            Text("${Fmt.size(destination.availableBytes)} available", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { TvTransferPolicy.choose(null) }, modifier = Modifier.tvFocus()) { Text("Cancel") } },
    )
}

@Composable
private fun ReceiveConfigDialog(close: () -> Unit, accept: (String) -> Unit) {
    val context = LocalContext.current
    var handoff by remember { mutableStateOf<LocalConfigHandoff?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val owner = remember { uk.jj.swarm.HandoffOwner<LocalConfigHandoff>() }
    DisposableEffect(owner) { onDispose { owner.close() } }
    LaunchedEffect(Unit) {
        try {
            val receiver = withContext(Dispatchers.IO) { owner.own(LocalConfigHandoff(context)) }
            handoff = receiver
            val data = withContext(Dispatchers.IO) { receiver.use { it.receive() } }
            if (data == null) problem = "The code expired. Reopen this screen for a new code."
            else accept(data)
        } catch (_: java.io.IOException) { problem = "Connect the TV and phone to the same local Wi-Fi or Ethernet network. Your VPN may need to allow local access." }
    }
    AlertDialog(
        onDismissRequest = close, title = { Text("Receive a WireGuard config") },
        properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
        text = {
            Column {
                val receiver = handoff
                val error = problem
                when {
                    error != null -> Text(error)
                    receiver == null -> CircularProgressIndicator(Modifier.size(28.dp))
                    else -> {
                        Text("Open VPN settings in Swarm TV on your phone and choose Send a config to TV. This code expires in two minutes.")
                        qrBitmap(receiver.qr)?.let { image ->
                            Image(image.asImageBitmap(), "Scan the VPN setup code with Swarm TV", Modifier.padding(top = 12.dp).size(186.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close, modifier = Modifier.tvFocus()) { Text("Close") } },
    )
}
