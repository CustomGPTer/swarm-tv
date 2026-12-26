package uk.jj.swarm.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.swarm.SelfUpdate
import uk.jj.swarm.Ui

/**
 * Swarm TV updates itself from torusapps.com: a check when the app is opened (at most once an hour),
 * then the update box with "Update now" and "Later". Later (or Back) keeps the box away until the
 * app is next opened. Only torusapps.com's public, signed app list is read; nothing about you is sent.
 */
object UpdateFlow {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile var waitingForPermission = false
    /** The version the update box has been shown for since the app was last opened. */
    @Volatile var popupShownFor: String? = null
    /** Goes up each time the app comes to the front, so the box gets its fresh chance even if nothing else changed. */
    var opens by mutableIntStateOf(0)
    /** What the update box shows: the permission request, or the new version. */
    val ask = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private var lastCheck = 0L

    fun onAppOpened(ctx: Context) {
        popupShownFor = null
        opens++
        check(ctx)
    }

    /** Asks torusapps.com for a newer version (calls a few seconds apart count as one). */
    fun check(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastCheck < 10_000L) return
        lastCheck = now
        val app = ctx.applicationContext
        scope.launch { withContext(Dispatchers.IO) { runCatching { SelfUpdate.check(app, fetch = false) } } }
    }

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!SelfUpdate.allowed(app)) { ask.value = PERMISSION; return }
        scope.launch {
            if (SelfUpdate.state.value.phase != SelfUpdate.Phase.READY) {
                Ui.say("Downloading the update…")
                withContext(Dispatchers.IO) { runCatching { SelfUpdate.check(app, fetch = true) } }
            }
            val st = SelfUpdate.state.value
            when (st.phase) {
                SelfUpdate.Phase.READY -> {
                    Ui.say("Installing Swarm TV ${st.version}. It closes for a moment; transfers carry on when it opens again.")
                    if (!withContext(Dispatchers.IO) { SelfUpdate.install(app, quiet = false) }) SelfUpdate.state.value.message?.let { Ui.say(it) }
                }
                SelfUpdate.Phase.UP_TO_DATE -> Ui.say("Swarm TV is up to date")
                SelfUpdate.Phase.FAILED -> Ui.say(st.message ?: "The update didn't download. Try again later.")
                else -> {}
            }
        }
    }

    fun openPermission(ctx: Context) {
        val i = SelfUpdate.permissionIntent(ctx)
        if (i != null && runCatching { ctx.startActivity(i) }.isSuccess) waitingForPermission = true
        else Ui.say("Open the TV's Settings and look for Install unknown apps or Unknown sources")
    }

    const val PERMISSION = "permission"
}

/** Shows the update box on Home when a newer version is waiting, and the one-time permission box when it's needed. */
@Composable
fun UpdatePopupHost(ready: Boolean) {
    val ctx = LocalContext.current
    val st by SelfUpdate.state.collectAsState()
    val ask by UpdateFlow.ask.collectAsState()
    val ver = st.version
    val newer = ver != null && (st.phase == SelfUpdate.Phase.IDLE || st.phase == SelfUpdate.Phase.READY)
    // Left open on its home screen: look again every hour while the TV is showing it.
    val updLife = (androidx.compose.ui.platform.LocalContext.current as? androidx.lifecycle.LifecycleOwner)?.lifecycle
    androidx.compose.runtime.LaunchedEffect(ready) {
        if (!(ready)) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(3_600_000L)
            if (updLife?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) != false) UpdateFlow.check(ctx)
        }
    }
    LaunchedEffect(newer, ready, ver, ask, UpdateFlow.opens) {
        if (!newer || !ready || ask != null || UpdateFlow.popupShownFor == ver) return@LaunchedEffect
        delay(1500)
        if (UpdateFlow.ask.value != null || SelfUpdate.state.value.version != ver) return@LaunchedEffect
        UpdateFlow.popupShownFor = ver
        UpdateFlow.ask.value = ver
    }
    val a = ask ?: return
    if (a == UpdateFlow.PERMISSION) UpdateBox("Let Swarm TV update itself",
        "The TV needs your OK once. In its settings, find \u201cInstall unknown apps\u201d (on some TVs \u201cUnknown sources\u201d, under Security & restrictions) and switch Swarm TV on, then press Back.",
        "Not now", "Open settings", onNo = { UpdateFlow.ask.value = null }, onYes = { UpdateFlow.ask.value = null; UpdateFlow.openPermission(ctx) })
    else UpdateBox("Swarm TV $a is ready",
        "A new version is out on torusapps.com. It takes about a minute, and your transfers, sources and settings stay.",
        "Later", "Update now", onNo = { UpdateFlow.ask.value = null }, onYes = { UpdateFlow.ask.value = null; UpdateFlow.start(ctx) })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UpdateBox(title: String, body: String, no: String, yes: String, onNo: () -> Unit, onYes: () -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(title) { delay(80); runCatching { first.requestFocus() } }
    BasicAlertDialog(onDismissRequest = onNo) {
        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column {
                Column(Modifier.padding(horizontal = 22.dp, vertical = 22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(10.dp))
                    Text(body, fontSize = 14.sp, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(Modifier.height(IntrinsicSize.Min)) {
                    Box(Modifier.weight(1f).tvFocus().clickable(onClick = onNo).padding(vertical = 18.dp), contentAlignment = Alignment.Center) { Text(no.uppercase(), fontWeight = FontWeight.Bold) }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Box(Modifier.weight(1f).focusRequester(first).tvFocus().clickable(onClick = onYes).padding(vertical = 18.dp), contentAlignment = Alignment.Center) { Text(yes.uppercase(), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary) }
                }
            }
        }
    }
}
