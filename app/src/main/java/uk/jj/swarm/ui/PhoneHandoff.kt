package uk.jj.swarm.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.jj.swarm.Magnet
import java.io.BufferedInputStream
import java.net.URLDecoder
import java.security.SecureRandom

internal class PhoneHandoff(context: Context) : AutoCloseable {
    private val address = uk.jj.swarm.localLink(context).address
    private val receiver = uk.jj.swarm.LocalReceiver(address)
    private val token = ByteArray(16).apply { SecureRandom().nextBytes(this) }.joinToString("") { "%02x".format(it) }
    val link = "http://${address.hostAddress}:${receiver.port}/$token"

    fun receive(): String? = receiver.receive read@{ connection ->
    connection.soTimeout = 1_500
    try {
        val input = BufferedInputStream(connection.getInputStream())
        val request = input.line(512).split(' ')
        var length = 0
        repeat(36) {
            val h = input.line(1024)
            if (h.isEmpty()) {
                var result: String? = null
                val body = when {
                    request.getOrNull(1) != "/$token" -> "This link has expired."
                    request.firstOrNull() == "GET" -> PAGE.replace("TOKEN", token)
                    request.firstOrNull() == "POST" && length in 1..16_384 -> {
                        val bytes = ByteArray(length)
                        java.io.DataInputStream(input).readFully(bytes)
                        val candidate = URLDecoder.decode(bytes.decodeToString().substringAfter("magnet=", ""), "UTF-8").trim()
                        if (receiver.open && candidate.length <= 8_192 && Magnet.isLink(candidate)) {
                            result = candidate
                            "Link received. Confirm it on your TV."
                        } else "That magnet link is invalid. Go back and try again."
                    }
                    else -> "Only a magnet link can be sent."
                }.encodeToByteArray()
                connection.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
                        "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n" +
                        "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'\r\nConnection: close\r\n\r\n").encodeToByteArray())
                    write(body)
                    flush()
                }
                return@read result
            }
            if (h.startsWith("Content-Length:", true)) length = h.substringAfter(':').trim().toIntOrNull() ?: 0
        }
        null
    } catch (_: Exception) { null }
    }

    override fun close() = receiver.close()

    private fun BufferedInputStream.line(max: Int): String {
        val bytes = java.io.ByteArrayOutputStream()
        repeat(max) {
            val byte = read()
            if (byte == -1) throw java.io.EOFException()
            if (byte == 10) return bytes.toString("UTF-8").trimEnd('\r')
            bytes.write(byte)
        }
        throw java.io.IOException("HTTP header too large")
    }

    companion object {
        private const val PAGE = """<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Send to Swarm TV</title><style>body{background:#0b1422;color:#edf5ff;font:18px system-ui;margin:32px auto;padding:0 20px;max-width:480px}textarea,button{box-sizing:border-box;width:100%;padding:14px;font:inherit;border-radius:10px}textarea{background:#152844;color:white;border:1px solid #7694be}button{background:#9cd0ff;color:#092341;font-weight:700;margin-top:12px;border:0}</style>
<h1>Send to Swarm TV</h1><p>Paste a magnet link, then confirm it on your TV.</p><form action="/TOKEN" method="post"><label for="magnet">Magnet link</label><textarea rows="4" name="magnet" id="magnet" maxlength="8192" required></textarea><button>Send link</button></form></html>"""
    }
}

@Composable
fun PhoneHandoffDialog(close: () -> Unit, accept: (String) -> Unit) {
    val context = LocalContext.current
    var handoff by remember { mutableStateOf<PhoneHandoff?>(null) }
    var received by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val owner = remember { uk.jj.swarm.HandoffOwner<PhoneHandoff>() }
    DisposableEffect(owner) { onDispose { owner.close() } }
    LaunchedEffect(Unit) {
        try {
            val server = withContext(Dispatchers.IO) { owner.own(PhoneHandoff(context)) }
            handoff = server
            received = withContext(Dispatchers.IO) { server.use { it.receive() } }
            if (received == null) problem = "Link expired. Open this screen again to create a new code."
        } catch (_: java.io.IOException) {
            problem = "Connect the TV and phone to the same local Wi-Fi or Ethernet network. Your VPN may need to allow local access."
        }
    }
    AlertDialog(
        onDismissRequest = close, title = { Text("Send from phone") },
        text = {
            Column {
                val magnet = received
                val error = problem
                val current = handoff
                when {
                    magnet != null -> {
                        Text("Confirm torrent", fontWeight = FontWeight.Bold)
                        Text(Magnet.hash(magnet).orEmpty(), modifier = Modifier.padding(top = 8.dp))
                    }
                    error != null -> Text(error)
                    current != null -> {
                        Text("Scan the QR code on a phone on this local network. The link expires in two minutes.")
                        qrBitmap(current.link)?.let { image ->
                            Image(image.asImageBitmap(), "Scan to send a magnet link", Modifier.padding(top = 12.dp).size(186.dp))
                        }
                    }
                    else -> CircularProgressIndicator(Modifier.size(28.dp))
                }
            }
        },
        confirmButton = {
            if (received != null) Button(onClick = { received?.let(accept) }, modifier = Modifier.tvFocus()) { Text("Add torrent") }
            else TextButton(onClick = close, modifier = Modifier.tvFocus()) { Text("Close") }
        },
        dismissButton = { if (received != null) TextButton(onClick = close, modifier = Modifier.tvFocus()) { Text("Reject") } }
    )
}
