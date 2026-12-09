package uk.jj.swarm

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uk.jj.swarm.search.Http
import uk.jj.swarm.ui.isTelevision
import uk.jj.swarm.ui.tvFocus
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Swarm TV: app lock. A PIN (4 to 8 digits, kept only as a salted hash) and the phone's fingerprint or face unlock.
 * Swarm TV locks whenever it has been out of sight for more than five seconds. Downloads carry on while locked.
 */
object AppLock {
    val locked = MutableStateFlow(false)
    @Volatile private var leftAt = 0L
    @Volatile private var watching = false

    fun init() {
        if (watching) return
        watching = true
        if (Prefs.lockOn) locked.value = true
        try {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) { leftAt = SystemClock.elapsedRealtime() }
                override fun onStart(owner: LifecycleOwner) = checkReturn()
            })
        } catch (e: Exception) { }
    }

    internal fun checkReturn() {
        val backgroundedAt = leftAt
        leftAt = 0L
        if (Prefs.lockOn && backgroundedAt > 0 && SystemClock.elapsedRealtime() - backgroundedAt > 5_000) {
            locked.value = true
        }
    }

    private fun hash(pin: String, salt: String): String =
        MessageDigest.getInstance("SHA-256").digest((salt + ":" + pin).toByteArray()).joinToString("") { "%02x".format(it) }

    fun setPin(pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        Prefs.setS("lockSalt", salt); Prefs.setS("lockHash", hash(pin, salt))
    }

    fun check(pin: String): Boolean {
        val salt = Prefs.getS("lockSalt", ""); val h = Prefs.getS("lockHash", "")
        return salt.isNotEmpty() && h.isNotEmpty() && MessageDigest.isEqual(hash(pin, salt).toByteArray(), h.toByteArray())
    }

    fun turnOn(pin: String) { setPin(pin); Prefs.setB("lockOn", true) }
    fun turnOff() { Prefs.setB("lockOn", false); Prefs.setS("lockHash", ""); Prefs.setS("lockSalt", ""); locked.value = false }

    fun canUseBiometric(ctx: Context): Boolean = try {
        BiometricManager.from(ctx).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS
    } catch (e: Exception) { false }

    fun askBiometric(act: FragmentActivity, onOk: () -> Unit) {
        try {
            val prompt = BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { onOk() }
            })
            prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("Unlock Swarm TV").setNegativeButtonText("Use PIN")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK).build())
        } catch (e: Exception) { }
    }
}

/** The lock screen: the PIN pad, and a fingerprint button when the phone has one. */
@Composable
fun LockScreen() {
    val ctx = LocalContext.current
    val television = ctx.isTelevision()
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableIntStateOf(0) }
    var waitUntil by remember { mutableLongStateOf(0L) }
    val bio = remember { Prefs.lockBio && AppLock.canUseBiometric(ctx) }
    val act = ctx as? FragmentActivity
    val firstKey = remember { FocusRequester() }
    var keyPlaced by remember { mutableStateOf(false) }
    LaunchedEffect(keyPlaced) { if (keyPlaced) runCatching { firstKey.requestFocus() } }
    LaunchedEffect(Unit) { if (bio && act != null) AppLock.askBiometric(act) { AppLock.locked.value = false } }
    androidx.activity.compose.BackHandler { (ctx as? android.app.Activity)?.moveTaskToBack(true) }
    fun tryPin(p: String) {
        if (p.length < Prefs.getI("lockLen", 4)) return
        if (AppLock.check(p)) { AppLock.locked.value = false; pin = ""; wrong = 0 }
        else { wrong++; pin = ""; if (wrong % 5 == 0) waitUntil = SystemClock.elapsedRealtime() + 30_000 }
    }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(waitUntil) { while (SystemClock.elapsedRealtime() < waitUntil) { now = SystemClock.elapsedRealtime(); kotlinx.coroutines.delay(500) }; now = SystemClock.elapsedRealtime() }
    val waiting = now < waitUntil
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.safeDrawingPadding().fillMaxSize()) {
            val compact = maxHeight < 650.dp
            val keySize = if (compact) 56.dp else 72.dp
            val margin = if (compact) 12.dp else 24.dp
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(margin),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(if (compact) 28.dp else 40.dp))
                Text("Swarm TV is locked", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
                Text(when { waiting -> "Too many tries. Wait ${((waitUntil - now) / 1000) + 1} seconds."; wrong > 0 -> "That PIN isn't right. Try again."; else -> "Enter your PIN" },
                    fontSize = 14.sp, color = if (wrong > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                Row(Modifier.padding(vertical = margin), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    repeat(maxOf(Prefs.getI("lockLen", 4), pin.length)) { i -> Box(Modifier.size(14.dp).clip(CircleShape).background(if (i < pin.length) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) }
                }
                val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "bio", "0", "del")
                keys.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.padding(vertical = if (compact) 4.dp else 8.dp)) {
                        row.forEach { k ->
                            Box(Modifier.size(keySize).clip(CircleShape).background(if (k == "bio" && !bio) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surfaceVariant)
                                .then(if (television && k == "1") Modifier.focusRequester(firstKey)
                                    .onGloballyPositioned { keyPlaced = it.isAttached } else Modifier)
                                .tvFocus()
                                .clickable(enabled = !waiting && !(k == "bio" && !bio)) {
                                    when (k) {
                                        "del" -> pin = pin.dropLast(1)
                                        "bio" -> if (act != null) AppLock.askBiometric(act) { AppLock.locked.value = false }
                                        else -> if (pin.length < 8) { pin += k; tryPin(pin) }
                                    }
                                }.semantics { contentDescription = when (k) { "del" -> "Delete"; "bio" -> "Use fingerprint"; else -> k } },
                                contentAlignment = Alignment.Center) {
                                when (k) {
                                    "del" -> Icon(Icons.AutoMirrored.Filled.Backspace, null)
                                    "bio" -> if (bio) Icon(Icons.Filled.Fingerprint, null, modifier = Modifier.size(30.dp))
                                    else -> Text(k, fontSize = 26.sp, fontWeight = FontWeight.Medium)
                                }
                            }
                        }
                    }
                }
                Text("Downloads carry on while Swarm TV is locked.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp))
            }
        }
    }
}

/** Setting a new PIN: typed twice. */
@Composable
fun SetPinDialog(onDone: (String) -> Unit, onCancel: () -> Unit) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onCancel, title = { Text("Choose a PIN") }, text = {
        Column {
            Text("4 to 8 numbers. There's no way to get it back if you forget it, only clearing Swarm TV's data in Android Settings, so pick one you'll remember.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(first, { if (it.length <= 8 && it.all(Char::isDigit)) first = it; err = "" }, label = { Text("PIN") }, singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
            OutlinedTextField(second, { if (it.length <= 8 && it.all(Char::isDigit)) second = it; err = "" }, label = { Text("Same PIN again") }, singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (err.isNotEmpty()) Text(err, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }, confirmButton = {
        TextButton(onClick = {
            err = when { first.length < 4 -> "Use at least 4 numbers"; first != second -> "The two PINs don't match"; else -> "" }
            if (err.isEmpty()) { Prefs.setI("lockLen", first.length); onDone(first) }
        }) { Text("Save") }
    }, dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } })
}

