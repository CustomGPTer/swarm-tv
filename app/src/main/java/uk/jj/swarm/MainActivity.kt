@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.launch
import androidx.core.os.BundleCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import uk.jj.swarm.engine.Crawler
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.play.Music
import uk.jj.swarm.ui.*

class MainActivity : androidx.fragment.app.FragmentActivity() {
    companion object {
        @JvmStatic var openingOff = false
        @Volatile var current: MainActivity? = null
        @Volatile var visible = false
        private const val INCOMING_STATE = "swarm.incoming"
        private const val MAX_INCOMING = 32
        private const val MAX_INCOMING_CHARS = 65_536
    }
    private val incoming = MutableStateFlow<List<Intent>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        Engine.start(this)
        val firstStart = savedInstanceState == null && !openingOff && intent?.action == Intent.ACTION_MAIN
        applyScreenProtection()
        if (savedInstanceState == null) receive(intent)
        else incoming.value = BundleCompat.getParcelableArrayList(savedInstanceState, INCOMING_STATE, Intent::class.java).orEmpty()
        lifecycleScope.launch { Prefs.tick.collect { applyScreenProtection() } }
        lifecycleScope.launch {
            while (true) {
                val request = incoming.first { it.isNotEmpty() }.first()
                lifecycle.currentStateFlow.combine(AppLock.locked) { state, _ ->
                    if (!state.isAtLeast(Lifecycle.State.RESUMED)) false
                    else {
                        AppLock.checkReturn()
                        !AppLock.locked.value
                    }
                }.first { it }
                try {
                    handle(request)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Ui.say("Could not open the incoming item.")
                }
                incoming.value = incoming.value.drop(1)
            }
        }
        setContent {
            SwarmTheme {
                var opening by remember { mutableStateOf(firstStart) }
                val locked by AppLock.locked.collectAsState()
                val screenState = rememberSaveableStateHolder()
                Box(Modifier.fillMaxSize()) {
                    if (opening) OpeningScreen("Swarm TV", "Privacy by design", androidx.compose.ui.graphics.Color(0xFF071221),
                        androidx.compose.ui.graphics.Color(0xFFE9F4FF), androidx.compose.ui.graphics.Color(0xFF71BBFF),
                        androidx.compose.ui.graphics.Color(0xFF091D37), onFinished = { opening = false })
                    else if (locked) LockScreen()
                    else screenState.SaveableStateProvider("main") { Root() }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AppLock.checkReturn()
        // Back from "Install unknown apps": carry on with the update if it's now allowed.
        if (UpdateFlow.waitingForPermission && SelfUpdate.allowed(this)) { UpdateFlow.waitingForPermission = false; UpdateFlow.start(this) }
        applyScreenProtection()
    }

    private fun applyScreenProtection() {
        val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
        if (Prefs.lockOn) window.addFlags(secure) else window.clearFlags(secure)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelableArrayList(INCOMING_STATE, ArrayList(incoming.value))
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); receive(intent) }

    private fun receive(i: Intent?) {
        i ?: return
        // Keep only the fields this activity handles. The original task supplies any granted URI access.
        val request = runCatching {
            val hash = i.getStringExtra("openHash")
            when {
                hash != null -> Intent().putExtra("openHash", hash)
                i.action == Intent.ACTION_VIEW && i.data != null -> Intent(Intent.ACTION_VIEW, i.data)
                i.action == Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)?.let {
                    Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, it)
                }
                else -> null
            }
        }.getOrNull() ?: return
        val pending = incoming.value
        if (pending.size >= MAX_INCOMING || pending.sumOf(::incomingLength) + incomingLength(request) > MAX_INCOMING_CHARS) {
            Ui.say("The incoming item is too large or the queue is full. Try again after pending items are processed.")
            return
        }
        incoming.value = pending + request
    }

    private fun incomingLength(intent: Intent): Int =
        intent.dataString?.length ?: intent.getStringExtra(Intent.EXTRA_TEXT)?.length ?: intent.getStringExtra("openHash").orEmpty().length

    private suspend fun handle(i: Intent) {
        i.getStringExtra("openHash")?.let { Ui.openHash.value = it; return }
        when (i.action) {
            Intent.ACTION_VIEW -> {
                val d = i.data ?: return
                val msg = if (d.scheme == "magnet" || d.scheme == "http" || d.scheme == "https") Actions.addAny(this, d.toString(), "Link") else Actions.addUri(this, d)
                Ui.tab.value = 0
                Ui.say(msg)
            }
            Intent.ACTION_SEND -> {
                val t = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
                val msg = Actions.addAny(this, t, "Shared")
                Ui.tab.value = 0
                Ui.say(msg)
            }
        }
    }

    override fun onStart() {
        super.onStart(); current = this; visible = true
        Crawler.want("ui", true); if (Prefs.crawlMode == 3) Crawler.want("always", true)
        UpdateFlow.onAppOpened(this)
    }
    override fun onStop() { super.onStop(); visible = false; Crawler.want("ui", false) }
    override fun onDestroy() { if (current === this) current = null; super.onDestroy() }
}

@Composable
fun Root() {
    val nav = rememberNavController()
    val context = LocalContext.current
    val file by Ui.fileToAdd.collectAsState()
    LaunchedEffect(file) {
        file?.let { uri ->
            Ui.say(Actions.addUri(context, uri))
            Ui.fileToAdd.value = null
        }
    }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(snack) {
        for (msg in Ui.messages) {
            val result = snack.showSnackbar(
                msg.text, actionLabel = if (msg.opens != null) "View" else null,
                withDismissAction = msg.opens != null,
                duration = if (msg.opens != null) SnackbarDuration.Long else SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed && msg.opens != null) Ui.openHash.value = msg.opens
        }
    }
    val open by Ui.openHash.collectAsState()
    LaunchedEffect(open) { open?.let { Ui.openHash.value = null; nav.navigate("detail/$it") } }
    val go by Ui.go.collectAsState()
    LaunchedEffect(go) { go?.let { Ui.go.value = null; if (it == "back") nav.popBackStack() else nav.navigate(it) } }
    val engineMsg by Engine.events.collectAsState()
    LaunchedEffect(engineMsg) { engineMsg?.let { Engine.events.value = null; Ui.say(it) } }
    var onboarded by remember { mutableStateOf(Prefs.onboarded) }
    val storageRequested by TvTransferPolicy.chooseRequested.collectAsState()

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        NavHost(nav, startDestination = "home") {
            composable("home") { Home(nav, onboarded && !storageRequested) }
            composable("vpn") { VpnScreen(nav) }
            composable("dht") { DhtScreen(nav) { nav.popBackStack() } }
            composable("detail/{hash}") { e -> DetailScreen(e.arguments?.getString("hash") ?: "", nav) }
            composable("result") { ResultScreen(nav) }
            composable("settings") { SettingsScreen(nav) }
            composable("sources") { SourcesScreen(nav) }
            composable("rss") { RssScreen(nav) }
            composable("watch") { WatchScreen(nav) }
            composable("create") { CreateScreen(nav) }
            composable("about") { AboutScreen(nav) }
            composable("stats") { uk.jj.swarm.ui.StatsScreen(nav) }
            composable("browser") { BrowserScreen(nav) }
            composable("help") { uk.jj.swarm.ui.HelpScreen(nav) }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 86.dp))
    }
    if (storageRequested) StorageDialog()
    val route = nav.currentBackStackEntryAsState().value?.destination?.route
    UpdatePopupHost(onboarded && !storageRequested && route == "home")
    if (!onboarded) Onboarding(
        onSetup = { Prefs.setB("onboarded", true); onboarded = true; nav.navigate("vpn") },
        onDone = { Prefs.setB("onboarded", true); onboarded = true },
    )
}

private data class TabDef(val id: Int, val label: String, val icon: ImageVector)

private val TABS = listOf(
    TabDef(0, "Transfers", Icons.Filled.CloudDownload),
    TabDef(1, "Search", Icons.Filled.Search),
    TabDef(3, "Library", Icons.Filled.VideoLibrary),
    TabDef(5, "Settings", Icons.Filled.Settings),
)

@Composable
fun Home(nav: NavHostController, canRequestFocus: Boolean) {
    val ctx = LocalContext.current
    val tab by Ui.tab.collectAsState()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var exit by remember { mutableStateOf(false) }
    val firstFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val rememberedHash by Ui.focusHash.collectAsState()
    var fallbackFocus by remember { mutableStateOf(rememberedHash == null) }
    var transfersPositioned by remember { mutableStateOf(false) }
    val television = ctx.isTelevision()
    LaunchedEffect(television, canRequestFocus, transfersPositioned, fallbackFocus) {
        if (television && canRequestFocus && transfersPositioned && fallbackFocus) {
            androidx.compose.runtime.withFrameNanos { }
            runCatching { firstFocus.requestFocus() }
            fallbackFocus = false
        }
    }
    val openMenu: () -> Unit = { scope.launch { drawer.open() } }
    val music by Music.state.collectAsState()

    BackHandler(enabled = true) {
        when {
            drawer.isOpen -> scope.launch { drawer.close() }
            tab != 0 -> Ui.tab.value = 0
            else -> exit = true
        }
    }

    ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = drawer.isOpen, drawerContent = {
        ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.surface) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(Modifier.padding(start = 24.dp, top = 28.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Honeycomb(Modifier.size(64.dp, 50.dp))
                    Spacer(Modifier.width(10.dp))
                    Column { Text("Swarm TV", fontSize = 24.sp, fontWeight = FontWeight.Bold); Text("Version ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                @Composable fun item(icon: ImageVector, label: String, route: String) = NavigationDrawerItem(
                    icon = { Icon(icon, null) }, label = { Text(label) }, selected = false,
                    onClick = { scope.launch { drawer.close() }; nav.navigate(route) }, modifier = Modifier.padding(horizontal = 12.dp).tvFocus())
                item(Icons.Filled.Settings, "Settings", "settings")
                item(Icons.Filled.VpnLock, "VPN", "vpn")
                item(Icons.Filled.Hub, "DHT index", "dht")
                item(Icons.Filled.Dns, "Search sources", "sources")
                item(Icons.Filled.RssFeed, "RSS feeds", "rss")
                item(Icons.Filled.NotificationsActive, "Watchlist", "watch")
                item(Icons.Filled.AddBox, "Create a torrent", "create")
                item(Icons.Filled.BarChart, "Stats", "stats")
                item(Icons.Filled.Public, "Browser", "browser")
                item(Icons.Filled.Info, "About and backup", "about")
                item(Icons.AutoMirrored.Filled.HelpOutline, "Help", "help")
                HorizontalDivider(Modifier.padding(vertical = 8.dp, horizontal = 24.dp))
                NavigationDrawerItem(icon = { Icon(Icons.AutoMirrored.Filled.ExitToApp, null) }, label = { Text("Exit") }, selected = false,
                    onClick = { scope.launch { drawer.close() }; exit = true }, modifier = Modifier.padding(horizontal = 12.dp).tvFocus())
            }
        }
    }) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                Column {
                    if (music.active) MiniPlayer(music)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)
                        .navigationBarsPadding().height(if (television) 68.dp else 61.dp)) {
                        TABS.forEach { t ->
                            val active = tab == t.id || (t.id == 3 && tab == 4)
                            val color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            Column(
                                Modifier.weight(1f).fillMaxHeight()
                                    .then(if (t.id == 0 && television) Modifier.focusRequester(firstFocus)
                                        .onGloballyPositioned { transfersPositioned = it.isAttached } else Modifier)
                                    .tvFocus().clickable(role = Role.Tab) { Ui.tab.value = t.id }
                                    .semantics { selected = active },
                                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(t.icon, null, Modifier.size(22.dp), tint = color)
                                Text(t.label, fontSize = if (television) 14.sp else 12.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium, color = color)
                                Spacer(Modifier.height(3.dp))
                                Box(Modifier.size(28.dp, 2.dp).background(if (active) color else androidx.compose.ui.graphics.Color.Transparent))
                            }
                        }
                    }
                }
            },
        ) { pad ->
            Box(Modifier.fillMaxSize().padding(bottom = pad.calculateBottomPadding())) {
                when (tab) {
                    0 -> TorrentsScreen(nav, openMenu, onFocusUnavailable = { fallbackFocus = true })
                    1 -> SearchScreen(nav, openMenu)
                    2 -> DhtScreen(nav, openMenu)
                    3, 4 -> Column {
                        SubTabs(listOf("Video", "Music"), if (tab == 4) 1 else 0) { Ui.tab.value = if (it == 0) 3 else 4 }
                        Box(Modifier.weight(1f)) { if (tab == 3) VideoScreen(openMenu) else MusicScreen(openMenu) }
                    }
                    else -> Page("Settings", Icons.Filled.Menu, openMenu) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                            VpnBanner(onSetup = { nav.navigate("vpn") })
                            ValueRow("Settings and preferences", "", "Network, bandwidth, downloads, playback and privacy") { nav.navigate("settings") }
                            ValueRow("Download storage", "", "Device storage and removable USB drives") { TvTransferPolicy.ask() }
                            ValueRow("Search sources", "", "Internet Archive, Linux Tracker and your own sources") { nav.navigate("sources") }
                            ValueRow("RSS and watchlist", "", "Manage saved feeds") { nav.navigate("rss") }
                            ValueRow("About and backup", "", "Version, developer, links and licences") { nav.navigate("about") }
                            ValueRow("Help", "", "Controls and features") { nav.navigate("help") }
                        }
                    }
                }
            }
        }
    }

    if (exit) ChoiceDialog("Are you sure you want to exit?", "No", "Yes", onNo = { exit = false }, onYes = {
        exit = false
        (ctx as? ComponentActivity)?.finishAffinity()
    }) { Text("Active transfers continue in the background while VPN protection is available.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
}

@Composable
private fun MiniPlayer(s: uk.jj.swarm.play.MusicState) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.MusicNote, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp).clickable { Ui.tab.value = 4 }) {
                Text(s.title.ifBlank { "Playing" }, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                if (s.artist.isNotBlank()) Text(s.artist, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { Music.prev() }) { Icon(Icons.Filled.SkipPrevious, "Previous") }
            IconButton(onClick = { Music.toggle() }) { Icon(if (s.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play or pause") }
            IconButton(onClick = { Music.next() }) { Icon(Icons.Filled.SkipNext, "Next") }
            IconButton(onClick = { Music.stop() }) { Icon(Icons.Filled.Close, "Stop") }
        }
    }
}

@Composable
fun Onboarding(onSetup: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    BasicAlertDialog(onDismissRequest = onDone) {
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 20.dp)) {
                Text("Welcome to Swarm TV", modifier = Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                VpnBanner(onSetup = onSetup, expanded = true)
                Text("You can browse your local files and settings while you set up a VPN.",
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.align(Alignment.End).padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (Build.VERSION.SDK_INT >= 33) TextButton(
                        onClick = { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }, modifier = Modifier.tvFocus()
                    ) { Text("Enable alerts") }
                    TextButton(onClick = onDone, modifier = Modifier.tvFocus()) { Text("Continue") }
                }
            }
        }
    }
}
