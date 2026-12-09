@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.swarm.Db
import uk.jj.swarm.Fmt
import uk.jj.swarm.Prefs
import uk.jj.swarm.TranslationPacks
import uk.jj.swarm.Translator
import uk.jj.swarm.engine.DataCap
import uk.jj.dhtcrawler.NativeTranslator
import java.util.concurrent.atomic.AtomicBoolean
import uk.jj.swarm.Ui
import uk.jj.swarm.engine.Blocklist
import uk.jj.swarm.engine.Crawler

@Composable
private fun WatchFolderRow() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by uk.jj.swarm.WatchFolder.status.collectAsState()
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) scope.launch {
            val saved = withContext(Dispatchers.IO) { uk.jj.swarm.WatchFolder.select(context, uri) }
            if (!saved) Ui.say("Android did not grant lasting access to that folder.")
        }
    }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { uk.jj.swarm.WatchFolder.updateStatus(context) } }
    ValueRow("Choose watch folder", state.folder.orEmpty(), state.detail) { uk.jj.swarm.Actions.launchPicker(picker, null) }
}

@Composable
fun SwitchRow(label: String, key: String, default: Boolean, sub: String? = null, onChange: (Boolean) -> Unit = {}) {
    var v by remember { mutableStateOf(Prefs.getB(key, default)) }
    Row(Modifier.fillMaxWidth().tvFocus().clickable { v = !v; Prefs.setB(key, v); onChange(v) }.padding(horizontal = 22.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface)
            if (sub != null) Text(sub, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(v, { v = it; Prefs.setB(key, it); onChange(it) })
    }
}

@Composable
fun ValueRow(label: String, value: String, sub: String? = null, onClick: () -> Unit) {
    val tv = LocalContext.current.isTelevision()
    Row(Modifier.fillMaxWidth().tvFocus().clickable(onClick = onClick).padding(horizontal = 22.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, fontSize = if (tv) 18.sp else 16.sp)
            if (sub != null) Text(sub, fontSize = if (tv) 15.sp else 12.sp,
                lineHeight = if (tv) 21.sp else 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(value, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
        Spacer(Modifier.width(6.dp)); Icon(Icons.Filled.ChevronRight, null)
    }
}

/** A row that opens a list of choices. Each choice has a short label and a plain-English explanation. */
@Composable
fun ChoiceRow(label: String, key: String, default: Int, options: List<Triple<Int, String, String>>, sub: String? = null, onChange: (Int) -> Unit = {}) {
    var v by remember { mutableIntStateOf(Prefs.getI(key, default)) }
    OptionRow(label, v, options, sub) { v = it; Prefs.setI(key, it); onChange(it) }
}

@Composable
private fun <T> OptionRow(label: String, selected: T, options: List<Triple<T, String, String>>, sub: String? = null, onChange: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ValueRow(label, options.firstOrNull { it.first == selected }?.second ?: selected.toString(), sub) { open = true }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            options.forEach { (value, name, help) ->
                Row(Modifier.fillMaxWidth().tvFocus().clickable { onChange(value); open = false }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected == value, null)
                    Column(Modifier.padding(start = 10.dp)) { Text(name, fontSize = 15.sp); if (help.isNotBlank()) Text(help, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    })
}

@Composable
fun NumberRow(label: String, key: String, default: Int, unit: String, zeroLabel: String, help: String, max: Int = Int.MAX_VALUE) {
    var v by remember { mutableIntStateOf(Prefs.getI(key, default)) }
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    ValueRow(label, if (unit.startsWith(":")) "$v$unit" else if (v <= 0) zeroLabel else "$v $unit".trim()) { text = if (v > 0) v.toString() else ""; open = true }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, text = {
        Column { Text(help, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant); OutlinedTextField(text, { text = it.filter(Char::isDigit).take(7) }, singleLine = true, suffix = { Text(unit) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.padding(top = 10.dp)) }
    }, confirmButton = { TextButton(onClick = { v = (text.toIntOrNull() ?: 0).coerceIn(0, max); Prefs.setI(key, v); open = false }) { Text("Save") } }, dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } })
}

/** How a speed step reads on screen: 500 KB/s, 2 MB/s, No limit. */
fun speedLabel(kb: Int): String = when {
    kb <= 0 -> "No limit"
    kb < 1024 -> "$kb KB/s"
    kb % 1024 == 0 -> "${kb / 1024} MB/s"
    else -> "%.1f MB/s".format(kb / 1024f)
}

/** A speed limit on a sliding scale. Small steps at the slow end, bigger ones at the fast end, then No limit. */
@Composable
fun SpeedSlider(label: String, key: String, help: String) {
    val steps = Prefs.speedSteps
    var pos by remember { mutableFloatStateOf(Prefs.speedStepOf(Prefs.getI(key, 0)).toFloat()) }
    val kb = steps[pos.toInt().coerceIn(0, steps.size - 1)]
    Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 16.sp, modifier = Modifier.weight(1f))
            Text(speedLabel(kb), fontSize = 15.sp, color = MaterialTheme.colorScheme.primary)
        }
        Text(help, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(value = pos, onValueChange = { pos = Math.round(it).toFloat() }, valueRange = 0f..(steps.size - 1).toFloat(), steps = steps.size - 2,
            onValueChangeFinished = { Prefs.setI(key, steps[pos.toInt().coerceIn(0, steps.size - 1)]) })
        Row { Text("Slower", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f)); Text("No limit", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** How many DHT nodes the crawler works with, on a sliding scale. */
@Composable
fun DhtSlider() {
    val levels = uk.jj.swarm.Dht.levels
    var pos by remember { mutableFloatStateOf(Prefs.dhtLevel.toFloat()) }
    val l = levels[pos.toInt().coerceIn(0, levels.size - 1)]
    Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("DHT nodes", fontSize = 16.sp, modifier = Modifier.weight(1f))
            Text("${l.name} · up to ${"%,d".format(l.nodes)}", fontSize = 15.sp, color = MaterialTheme.colorScheme.primary)
        }
        Text("More nodes finds torrents for the DHT tab faster. It uses more data and battery, and the phone works harder. Normal is the setting Swarm TV has always used.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(value = pos, onValueChange = { pos = Math.round(it).toFloat() }, valueRange = 0f..(levels.size - 1).toFloat(), steps = levels.size - 2,
            onValueChangeFinished = { Prefs.setI("dhtLevel", pos.toInt().coerceIn(0, levels.size - 1)) })
        Row { Text("Fewer", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f)); Text("More", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Text("About ${l.perSecond} nodes asked each second, ${l.fetchers} torrents looked up at once. Both drop while you download or watch.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun TextRow(label: String, key: String, default: String, help: String, lines: Int = 1, display: (String) -> String = { it }, onSaved: (String) -> Unit = {}) {
    var v by remember { mutableStateOf(Prefs.getS(key, default)) }
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    ValueRow(label, display(v).take(22)) { text = v; open = true }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, text = {
        Column { Text(help, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant); OutlinedTextField(text, { text = it }, singleLine = lines == 1, minLines = lines, maxLines = maxOf(lines, 8), modifier = Modifier.padding(top = 10.dp).fillMaxWidth()) }
    }, confirmButton = { TextButton(onClick = { v = text.trim(); Prefs.setS(key, v); onSaved(v); open = false }) { Text("Save") } },
        dismissButton = { Row { TextButton(onClick = { v = default; Prefs.setS(key, default); onSaved(default); open = false }) { Text("Reset") }; TextButton(onClick = { open = false }) { Text("Cancel") } } })
}

@Composable
fun SettingsScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val theme by Prefs.theme.collectAsState()
    var rules by remember { mutableIntStateOf(Blocklist.rules) }
    var indexCount by remember { mutableLongStateOf(-1) }
    var clearIndex by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { indexCount = withContext(Dispatchers.IO) { Db.get(ctx).dhtCount() } }

    BackPage("Settings", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 30.dp)) {
            VpnBanner(onSetup = { nav.navigate("vpn") })
            HelpLink(nav, "Help", "How to use Swarm TV, what each thing does, and how to add sources. In plain words.")
            SectionTitle(Icons.Filled.Palette, "Theme")
            listOf(0 to "Light", 1 to "Dark", 2 to "Use system default").forEach { (v, l) ->
                Row(Modifier.fillMaxWidth().tvFocus().clickable { Prefs.setI("theme", v) }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(l, fontSize = 16.sp, color = if (theme == v) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    if (theme == v) Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.primary)
                }
            }

            SectionTitle(Icons.Filled.Speed, "Bandwidth")
            var wifiOnly by remember { mutableStateOf(Prefs.wifiOnly) }
            val used by DataCap.usedBytes.collectAsState()
            LaunchedEffect(Unit) { DataCap.used() }
            SwitchRow("Wifi Networks Only", "wifiOnly", true, "Transfers require confirmed Wi-Fi or Ethernet") { wifiOnly = it }
            if (!wifiOnly) {
                ChoiceRow("Mobile data limit", "dataCapMb", 0, listOf(
                    Triple(0, "Off", "No monthly limit on mobile data."),
                    Triple(500, "500 MB", "Stop at 500 MB a month."), Triple(1024, "1 GB", "Stop at 1 GB a month."), Triple(2048, "2 GB", "Stop at 2 GB a month."),
                    Triple(5120, "5 GB", "Stop at 5 GB a month."), Triple(10240, "10 GB", "Stop at 10 GB a month."), Triple(20480, "20 GB", "Stop at 20 GB a month.")),
                    "Used on mobile data this month: ${Fmt.size(used)}. Torrent payload only, without protocol or VPN overhead. Unconfirmed routes count towards the limit.")
                if (used > 0) ValueRow("Reset this month's count", Fmt.size(used), "Start counting again from zero, for example if your allowance renews mid-month") { DataCap.reset() }
            }
            SpeedSlider("Download speed", "dlLimitKb", "The fastest Swarm TV may download, for all torrents together. Slide right to the end for no limit.")
            SpeedSlider("Upload speed", "ulLimitKb", "The fastest Swarm TV may upload, for all torrents together. Slide right to the end for no limit.")
            // Swarm TV: a second set of limits
            var alt by remember { mutableStateOf(Prefs.altOn) }
            SwitchRow("Second speed limits", "altOn", false, "Optional. A second, slower set of limits, used at set hours or when you tap the speed button on the Torrents tab. For example, slow in the day and full speed overnight.") { alt = it; if (!it) Prefs.setB("altNow", false) }
            if (alt) {
                SpeedSlider("Second download speed", "altDlKb", "The download limit while the second limits are in use.")
                SpeedSlider("Second upload speed", "altUlKb", "The upload limit while the second limits are in use.")
                var altSched by remember { mutableStateOf(Prefs.altSched) }
                SwitchRow("Use them at set hours", "altSched", false, "Switch to the second limits between the two times below, by themselves") { altSched = it }
                if (altSched) {
                    NumberRow("Second limits start", "altStart", 7, ":00", "0 :00", "Hour of the day the second limits start (0 to 23).", 23)
                    NumberRow("Second limits end", "altEnd", 23, ":00", "0 :00", "Hour of the day they end and the normal limits come back (0 to 23).", 23)
                }
            }
            NumberRow("Active Torrent Limit", "activeLimit", 0, "", "Off", "How many torrents download at once. The rest wait in a queue. Leave empty for no limit.", 50)
            NumberRow("Connection limit", "maxConnections", 200, "", "200", "The most peers Swarm TV connects to in total. Lower it if your Wi-Fi struggles.", 2000)

            SectionTitle(Icons.Filled.Folder, "Others")
            ValueRow("Download storage", "", "Choose device storage or a removable drive for new transfers.") { uk.jj.swarm.TvTransferPolicy.ask() }
            SwitchRow("Sort into folders", "autoSort", true, "Downloads go into Movies, TV, Music, Books, Pictures, Software, Games, Archives or Other inside the download folder")
            NumberRow("Incoming Port", "port", 0, "", "0", "The port other peers connect to. 0 lets Swarm TV pick one. Use 1024 to 65535.", 65535)

            SectionTitle(Icons.Filled.OndemandVideo, "Video")
            SwitchRow("Play video while in background", "bgVideo", false)
            if (ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                SwitchRow("Picture-in-picture on exit", "autoPip", false, "Opens a small video window when background playback is enabled.")
            }
            SwitchRow("Resume music queue after video", "resumeMusic", true)

            SectionTitle(Icons.Filled.BatteryChargingFull, "Pro Setting")
            SwitchRow("Auto-Shutdown", "autoShutdown", false, "Closes Swarm TV when every download has finished")
            ChoiceRow("Battery Saver", "batterySaver", 0, listOf(Triple(0, "Off", "Never pause for low battery"), Triple(15, "15%", "Pause below 15% unless charging"), Triple(25, "25%", "Pause below 25% unless charging"), Triple(40, "40%", "Pause below 40% unless charging")))
            SwitchRow("Only while charging", "chargingOnly", false, "Downloads wait until the phone is plugged in")
            SwitchRow("Scheduled hours", "schedOn", false, "Only download between the two times below")
            NumberRow("Schedule starts", "schedStart", 1, ":00", "0 :00", "Hour of the day downloads may start (0 to 23).", 23)
            NumberRow("Schedule ends", "schedEnd", 7, ":00", "0 :00", "Hour of the day downloads stop (0 to 23).", 23)

            ChoiceRow("Storage guard", "minFreeMb", 1024, listOf(
                Triple(0, "Off", "Never pause for storage."),
                Triple(500, "500 MB", "Pause downloads when less than 500 MB is free."),
                Triple(1024, "1 GB", "Pause downloads when less than 1 GB is free."),
                Triple(2048, "2 GB", "Pause downloads when less than 2 GB is free."),
                Triple(5120, "5 GB", "Pause downloads when less than 5 GB is free.")), "Stops the phone filling up. Downloads carry on when space is freed.")

            SectionTitle(Icons.Filled.Download, "Downloads")
            var watch by remember { mutableStateOf(Prefs.watchOn) }
            SwitchRow("Watch folder", "watchOn", false, "Imports completed .torrent files from a folder you choose.") { watch = it }
            if (watch) WatchFolderRow()

            SwitchRow("Download in order", "sequentialDefault", false, "New torrents download start to finish so video can play sooner. Slightly slower overall.")
            SwitchRow("Add public trackers", "addTrackers", true, "Adds well-known open trackers to each torrent so it finds peers faster")
            TextRow("Tracker list", "trackers", Prefs.DEFAULT_TRACKERS, "One tracker address per line. Also used to look up seeders and leechers.", lines = 5, display = { "${it.lines().count { l -> l.isNotBlank() }} trackers" })

            SectionTitle(Icons.Filled.Upload, "Seeding")
            ChoiceRow("After a download finishes", "seedMode", 1, listOf(
                Triple(0, "Stop", "Stop straight away. Nothing is uploaded after it completes."),
                Triple(1, "Seed to ratio", "Upload until you have given back as much as you took, then stop."),
                Triple(2, "Keep seeding", "Keep uploading until you pause it yourself.")))
            val settingsRevision by Prefs.tick.collectAsState()
            val seedRatio = remember(settingsRevision) { Prefs.seedRatio }
            OptionRow("Ratio to seed to", seedRatio, listOf(
                Triple(0.5f, "0.5", "Give back half"),
                Triple(1.0f, "1.0", "Give back the same amount"),
                Triple(2.0f, "2.0", "Give back twice as much"),
                Triple(3.0f, "3.0", "Give back three times as much"),
            )) { Prefs.setF("seedRatio", it) }
            ChoiceRow("Stop seeding after", "seedHours", 0, listOf(
                Triple(0, "No time limit", "Only the choice above decides when seeding stops."),
                Triple(1, "1 hour", "Stop once a torrent has seeded for an hour, even if the ratio isn't reached."),
                Triple(6, "6 hours", "Stop after 6 hours of seeding."), Triple(12, "12 hours", "Stop after 12 hours of seeding."),
                Triple(24, "1 day", "Stop after a day of seeding."), Triple(72, "3 days", "Stop after 3 days of seeding."), Triple(168, "1 week", "Stop after a week of seeding.")),
                "A time limit as well as the ratio. Whichever comes first stops it. Doesn't apply when set to Stop.")
            SwitchRow("Upload on Wi-Fi only", "seedWifiOnly", true, "Finished torrents seed only on confirmed Wi-Fi or Ethernet")
            SwitchRow("Remove when finished seeding", "autoRemove", false, "Optional. Takes a torrent off the list once it has finished seeding. The downloaded files are kept.")

            SectionTitle(Icons.Filled.Security, "Privacy and safety")
            ValueRow("VPN profiles and protection", "", "Set up WireGuard, check tunnel status or use your existing VPN.") { nav.navigate("vpn") }
            SwitchRow("Keep search history", "keepSearchHistory", false, "Saved only on this device. Off by default.")
            ValueRow("Clear search history", "", "Remove saved keywords from this device.") {
                scope.launch(Dispatchers.IO) { Db.get(ctx).clearHistory(); Ui.say("Search history cleared.") }
            }
            ChoiceRow("Encryption", "encryption", 1, listOf(
                Triple(0, "Off", "Plain connections only."),
                Triple(1, "Prefer (recommended)", "Uses encrypted connections whenever the other peer supports them, and plain ones when it doesn't. You get every peer."),
                Triple(2, "Require (optional)", "Only connects to peers that use encryption. Your internet provider finds it harder to see what the traffic is, but there are fewer peers to download from, so some downloads may be slower. Entirely up to you.")),
                "Scrambles torrent traffic so simple network filters don't recognise it. It doesn't hide your IP address; a VPN does that.")
            ProPrivacySettings()
            SwitchRow("Safety checks", "safety", true, "Warn about likely fakes and refuse to open program files (.exe, .apk and similar)")
            TextRow("IP blocklist", "blocklistUrl", "", "Web address of a blocklist in P2P or DAT format (plain or .gz). Leave empty for none.", display = { if (it.isBlank()) "None" else "$rules ranges" }) { url ->
                scope.launch(Dispatchers.IO) {
                    if (url.isBlank()) { Blocklist.clear(ctx); rules = 0; Ui.say("Blocklist removed") }
                    else { Ui.say("Downloading blocklist…"); val n = Blocklist.download(ctx, url); rules = maxOf(0, n); Ui.say(if (n >= 0) "Blocklist loaded: $n ranges" else "Could not load that blocklist") }
                }
            }

            TranslationSection()

            SectionTitle(Icons.Filled.Hub, "DHT index")
            ChoiceRow("Crawler runs", "crawlMode", 0, listOf(
                Triple(0, "Off", "The index stops growing."),
                Triple(1, "Charging and open", "While Swarm TV is open, and in the background while charging on Wi-Fi. Recommended."),
                Triple(2, "Only while open", "Only while you have Swarm TV on screen. Slowest growth."),
                Triple(3, "Always", "Whenever Swarm TV is running. Fastest growth, noticeable battery use."))) { Crawler.want("always", it == 3); Crawler.update() }
            DhtSlider()
            SwitchRow("Hide adult content", "adultFilter", true, "Torrents with adult names are left out of the index")
            NumberRow("Index size limit", "indexMax", 300000, "torrents", "300000 torrents", "When the index passes this many, the oldest entries are dropped.", 5_000_000)
            ValueRow("Clear the index", if (indexCount >= 0) "%,d".format(indexCount) else "", "Deletes everything the crawler has found") { clearIndex = true }
        }
    }
    if (clearIndex) ChoiceDialog("Clear the DHT index?", "Keep it", "Clear", { clearIndex = false }, {
        clearIndex = false
        scope.launch(Dispatchers.IO) { Db.get(ctx).dhtClear(); indexCount = 0; Ui.say("DHT index cleared") }
    }) { Text("The crawler will start again from empty.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
}


/** Settings > Translation: switch it on, download or remove each language pack, and see what it is doing. */
@Composable
fun TranslationSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(Prefs.translate) }
    var installed by remember { mutableStateOf(TranslationPacks.installedLangs(ctx).toSet()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    val cancel = remember { AtomicBoolean(false) }
    var redo by remember { mutableStateOf(false) }
    var done by remember { mutableLongStateOf(-1) }
    val status by Translator.status.collectAsState()
    val tick by Translator.indexTick.collectAsState()
    LaunchedEffect(on, tick) { if (on) done = withContext(Dispatchers.IO) { Db.get(ctx).dhtTranslatedCount() } }

    SectionTitle(Icons.Filled.Translate, "Translation")
    if (!NativeTranslator.supported) {
        Text("Translation needs a 64-bit ARM phone, which this one isn't.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp))
        return
    }
    Row(Modifier.fillMaxWidth().tvFocus().clickable { on = !on; Prefs.setB("translate", on); if (on) Translator.kickIndex(ctx) }.padding(horizontal = 22.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Show foreign titles in English", fontSize = 16.sp)
            Text("Russian, Chinese and Japanese names get an English line underneath, in Search and the DHT tab, and English words find them in the DHT tab.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(on, { on = it; Prefs.setB("translate", it); if (it) Translator.kickIndex(ctx) })
    }
    if (!on) return
    Text("Translating happens on your phone with Mozilla's open-source Firefox translation engine, so titles are never sent anywhere. Each language pack downloads once from Mozilla and is checked before it is used.",
        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
    TranslationPacks.packs.forEach { p ->
        val have = p.lang in installed
        Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.label + " to English", fontSize = 16.sp)
                Text(when { have -> "Downloaded · ${Fmt.size(p.bytes)}"; busy == p.lang -> "Downloading… ${(progress * 100).toInt()}% of ${Fmt.size(p.bytes)}"; else -> "Not downloaded · ${Fmt.size(p.bytes)}" },
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (busy == p.lang) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp, end = 12.dp))
            }
            when {
                have -> OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { TranslationPacks.remove(ctx, p.lang); installed = installed - p.lang; Ui.say("${p.label} pack removed") } }) { Text("Remove") }
                busy == p.lang -> TextButton(onClick = { cancel.set(true) }) { Text("Cancel") }
                else -> Button(onClick = {
                    if (busy != null) return@Button
                    busy = p.lang; progress = 0f; cancel.set(false)
                    scope.launch(Dispatchers.IO) {
                        try {
                            TranslationPacks.download(ctx, p.lang, cancel) { d, t -> progress = if (t > 0) d.toFloat() / t else 0f }
                            installed = installed + p.lang
                            Ui.say("${p.label} pack ready. Titles are being translated.")
                            Translator.kickIndex(ctx)
                        } catch (e: java.util.concurrent.CancellationException) { Ui.say("Download cancelled")
                        } catch (e: Exception) { Ui.say(e.message?.takeIf { it.endsWith(".") } ?: "Could not download the ${p.label} pack. Check your connection and try again.") }
                        busy = null
                    }
                }, enabled = busy == null) { Text("Download") }
            }
        }
    }
    if (installed.isEmpty()) Text("Download at least one language pack to start.", fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
    if (status.isNotBlank()) Text(status, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
    else if (installed.isNotEmpty() && done >= 0) Text("%,d titles in your DHT index translated so far.".format(done), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
    if (installed.isNotEmpty()) ValueRow("Translate everything again", "", "Clears the English titles and translates them again") { redo = true }
    if (redo) ChoiceDialog("Translate everything again?", "Cancel", "Start", { redo = false }, {
        redo = false
        scope.launch(Dispatchers.IO) { Db.get(ctx).dhtClearEnglish(); Translator.kickIndex(ctx); Ui.say("Translating again in the background") }
    }) { Text("This can take a while for a big index. It pauses during Battery Saver unless the phone is charging.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
}

/** Swarm TV's privacy settings: lock to the VPN, leak check, SOCKS5 proxy, app lock and the disguised icon. All optional. */
@Composable
private fun ProPrivacySettings() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var proxy by remember { mutableStateOf(Prefs.proxyOn) }
    SwitchRow("SOCKS5 proxy", "proxyOn", false, "Optional. Sends torrent traffic through a SOCKS5 proxy, for VPN services that give you a proxy address rather than an app.") { proxy = it }
    if (proxy) {
        TextRow("Proxy address", "proxyHost", "", "The proxy's address, for example proxy.example.com or 10.64.0.1", display = { it.ifBlank { "Not set" } })
        TextRow("Proxy port", "proxyPort", "1080", "The proxy's port, usually 1080", display = { it })
        TextRow("Proxy username", "proxyUser", "", "Leave empty if your proxy has no username", display = { it.ifBlank { "None" } })
        TextRow("Proxy password", "proxyPass", "", "Leave empty if your proxy has no password", display = { if (it.isBlank()) "None" else "••••••" })
    }

    var lock by remember { mutableStateOf(Prefs.lockOn) }
    var setPin by remember { mutableStateOf<Boolean?>(null) }   // true: turning on, false: changing
    Row(Modifier.fillMaxWidth().tvFocus().clickable { if (lock) { uk.jj.swarm.AppLock.turnOff(); lock = false; Ui.say("App lock is off") } else setPin = true }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("App lock", fontSize = 16.sp)
            Text("Optional. Asks for your PIN or fingerprint to open Swarm TV, and hides it from the recent-apps preview. Downloads carry on while it's locked.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(lock, { on -> if (on) setPin = true else { uk.jj.swarm.AppLock.turnOff(); lock = false; Ui.say("App lock is off") } })
    }
    if (lock) {
        if (uk.jj.swarm.AppLock.canUseBiometric(ctx)) SwitchRow("Unlock with fingerprint", "lockBio", true, "Use your fingerprint or face unlock as well as the PIN")
        ValueRow("Change PIN", "", null) { setPin = false }
    }
    setPin?.let { turningOn ->
        uk.jj.swarm.SetPinDialog({ p -> if (turningOn) { uk.jj.swarm.AppLock.turnOn(p); lock = true; Ui.say("App lock is on") } else { uk.jj.swarm.AppLock.setPin(p); Ui.say("PIN changed") }; setPin = null }, { setPin = null })
    }

}
