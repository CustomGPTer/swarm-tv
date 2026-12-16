@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigation.NavHostController
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.libtorrent4j.LibTorrent
import uk.jj.swarm.Actions
import uk.jj.swarm.BuildConfig
import uk.jj.swarm.Db
import uk.jj.swarm.Fmt
import uk.jj.swarm.Prefs
import uk.jj.swarm.RssRow
import uk.jj.swarm.SourceRow
import uk.jj.swarm.Ui
import uk.jj.swarm.WatchRow
import uk.jj.swarm.WatchWorker
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.search.Http
import uk.jj.swarm.search.Search
import uk.jj.swarm.search.SiteProvider
import uk.jj.swarm.search.SiteReader
import uk.jj.swarm.search.TorznabProvider
import java.io.File
import uk.jj.swarm.search.SourceHealth
import uk.jj.swarm.search.SourceHealth.Health as H

// ------------------------------------------------------------------------------------------- sources

@Composable
fun SourcesScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<SourceRow>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    var add by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<SourceRow?>(null) }
    LaunchedEffect(reload) { rows = withContext(Dispatchers.IO) { Db.get(ctx).sources() } }
    val checks by SourceHealth.checks.collectAsState()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { SourceHealth.init(ctx) } }

    BackPage("Search sources", { nav.popBackStack() }, actions = { IconButton(onClick = { add = true }) { Icon(Icons.Filled.Add, "Add a source") } }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Banner("Swarm TV comes with open catalogues only. Any source you add is your choice. Many sites list material that is not free to share, so only download what you have the right to.", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
            HelpLink(nav, "How to add a source", "Step by step: a website, or a Torznab / Jackett address", "website")
            HealthCard()
            SectionTitle(null, "Built in")
            Search.BUILT_IN.forEach { (name, desc) -> Row(verticalAlignment = Alignment.CenterVertically) { HealthDot(checks[SourceHealth.keyOfBuiltIn(name)], Modifier.padding(start = 22.dp)); Box(Modifier.weight(1f)) { SwitchRow(name, "src_$name", true, checks[SourceHealth.keyOfBuiltIn(name)].line(desc)) } } }
            SectionTitle(null, "Your sources")
            if (rows.isEmpty()) Text("None yet. Tap + to add a Jackett or Torznab address, or an ordinary website address.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp))
            rows.forEach { r ->
                Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    HealthDot(checks[SourceHealth.keyOf(r)], Modifier.padding(end = 12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(r.name, fontSize = 16.sp)
                        if (r.review) Text("Review the address and credentials", color = MaterialTheme.colorScheme.tertiary, fontSize = 12.sp)
                        Text(checks[SourceHealth.keyOf(r)].line((if (r.type == "torznab") "Torznab / Jackett · " else "Website · ") + r.url), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (uk.jj.swarm.engine.PlainHttp.risky(r.url)) Text("Not encrypted (http://): your VPN company or internet provider can see what you search for through it. Edit it to the https:// address if the site has one.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                    Switch(r.enabled, { on -> scope.launch(Dispatchers.IO) { Db.get(ctx).setSourceEnabled(r.id, on); reload++ } }, enabled = !r.review)
                    IconButton(onClick = { editing = r; add = true }, modifier = Modifier.tvFocus()) { Icon(Icons.Filled.Edit, "Edit source") }
                    IconButton(onClick = { scope.launch(Dispatchers.IO) { Db.get(ctx).deleteSource(r.id); SourceHealth.forget(r); reload++ } }) { Icon(Icons.Filled.Delete, "Remove") }
                }
            }
            Button(onClick = { add = true }, modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp), shape = RoundedCornerShape(24.dp)) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(6.dp)); Text("Add a source") }
        }
    }
    if (add) AddSourceDialog(editing, { add = false; editing = null }) { add = false; editing = null; reload++ }
}


/** Swarm TV: green, amber or red dot for a source's last health check. */
@Composable
private fun HealthDot(c: SourceHealth.Check?, modifier: Modifier = Modifier) {
    val col = when (c?.health) { H.GOOD -> androidx.compose.ui.graphics.Color(0xFF2E9E5B); H.SLOW -> androidx.compose.ui.graphics.Color(0xFFF59E0B); H.DEAD -> androidx.compose.ui.graphics.Color(0xFFD32F2F); else -> MaterialTheme.colorScheme.outline }
    Box(modifier.size(10.dp), contentAlignment = Alignment.Center) {
        if (c?.health == H.CHECKING) CircularProgressIndicator(Modifier.size(10.dp), strokeWidth = 2.dp)
        else Box(Modifier.size(10.dp).clip(CircleShape).background(col))
    }
}

private fun SourceHealth.Check?.line(otherwise: String): String = when (this?.health) {
    H.GOOD -> "Working · $note"
    H.SLOW -> "Slow or unreadable · $note"
    H.DEAD -> "Not working · $note. Left out of searches until it works again"
    H.CHECKING -> "Checking…"
    H.WAITING -> "Waiting to be checked"
    else -> otherwise
}

/** Swarm TV: when the sources were last checked, and the Check sources button. */
@Composable
private fun HealthCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val running by SourceHealth.running.collectAsState()
    val checks by SourceHealth.checks.collectAsState()
    val at = remember(running) { Prefs.getL("healthAt", 0) }
    val dead = checks.values.count { it.health == H.DEAD }
    val progress by SourceHealth.progress.collectAsState()
    Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(when { running -> "Checking sources: ${progress.first} of ${progress.second} done"; at == 0L -> "Not checked yet"; else -> "Checked ${Fmt.age(at)}" + if (dead > 0) " · $dead not working" else "" }, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text("Green: working. Amber: slow, or nothing readable came back. Red: no answer, so it's left out of searches until it works again. Run a check here when you need one. It checks up to eight sources at a time and carries on if you leave this screen.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            if (running) LinearProgressIndicator({ if (progress.second == 0) 0f else progress.first.toFloat() / progress.second }, Modifier.fillMaxWidth().padding(top = 8.dp))
            Button(enabled = !running, onClick = { scope.launch { Ui.say(SourceHealth.checkAll(ctx.applicationContext, force = true)) } }, shape = RoundedCornerShape(24.dp), modifier = Modifier.padding(top = 8.dp)) { Icon(Icons.Filled.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Check sources") }
        }
    }
}

@Composable
private fun AddSourceDialog(existing: SourceRow?, onClose: () -> Unit, onSaved: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var type by remember { mutableStateOf(existing?.type ?: "site") }
    var name by remember { mutableStateOf(existing?.name ?: "") }
    var url by remember { mutableStateOf(existing?.url ?: "") }
    var key by remember { mutableStateOf(existing?.apikey ?: "") }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    // 1.0.5: an http:// address outside the home network gets a warning first, with the https:// form offered if it works.
    var plainWarned by remember { mutableStateOf<String?>(null) }
    var httpsAlt by remember { mutableStateOf<String?>(null) }

    fun row(): SourceRow? {
        val u = url.trim()
        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) { status = "The address must start with http:// or https://"; return null }
        val finalUrl = if (type == "site") SiteReader.toTemplate(u) ?: run { status = "Search the site for the word test first, then paste the address of that results page. Swarm TV needs to see where the search word goes."; return null } else u
        val n = name.trim().ifBlank { try { Uri.parse(u).host ?: "Source" } catch (e: Exception) { "Source" } }
        return SourceRow(existing?.id ?: 0, type, n, finalUrl, key.trim(), existing?.let { it.enabled || it.review } ?: true)
    }

    AlertDialog(onDismissRequest = onClose, title = { Text(if (existing == null) "Add a source" else "Edit source") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(type == "site", { type = "site"; status = "" }, { Text("Website") })
                FilterChip(type == "torznab", { type = "torznab"; status = "" }, { Text("Torznab / Jackett") })
            }
            Text(if (type == "torznab") "Paste the Torznab feed address and API key from Jackett or Prowlarr, or a site's own Torznab address."
                else "Search the site in your browser for the word test, then paste the address of the results page here.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
            OutlinedTextField(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(url, { url = it; status = "" }, label = { Text(if (type == "torznab") "Torznab address" else "Results page address") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (type == "torznab") OutlinedTextField(key, { key = it }, label = { Text("API key") }, singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password), modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (status.isNotBlank()) Text(status, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
            if (plainWarned == url.trim() && uk.jj.swarm.engine.PlainHttp.risky(url)) {
                Text(uk.jj.swarm.engine.PlainHttp.WARNING + (if (httpsAlt != null) " This site works with https://." else " This site didn't answer on https://, so it may only have http://."),
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                if (httpsAlt != null) TextButton(onClick = { url = httpsAlt!!; httpsAlt = null; plainWarned = null }, modifier = Modifier.tvFocus()) { Text("Use https:// instead") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        }
    }, confirmButton = {
        val warned = plainWarned == url.trim() && uk.jj.swarm.engine.PlainHttp.risky(url)
        TextButton(enabled = !busy, onClick = {
            val r = row() ?: return@TextButton
            if (uk.jj.swarm.engine.PlainHttp.risky(url) && plainWarned != url.trim()) {
                val u = url.trim(); busy = true
                scope.launch { httpsAlt = withContext(Dispatchers.IO) { uk.jj.swarm.engine.PlainHttp.httpsWorks(u) }; plainWarned = u; busy = false }
                return@TextButton
            }
            busy = true
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        val db = Db.get(ctx)
                        if (existing == null) db.addSource(r.type, r.name, r.url, r.apikey)
                        else { db.updateSource(r); SourceHealth.forget(existing) }
                        SourceHealth.checkRow(ctx.applicationContext, r)
                    }.isSuccess
                }
                busy = false
                if (saved) onSaved() else status = "Could not save your source. Check the address and try again."
            }
        }, modifier = Modifier.tvFocus()) { Text(if (warned) "Keep http:// and save" else "Save") }
    }, dismissButton = {
        Row {
            TextButton(enabled = !busy, onClick = {
                val r = row() ?: return@TextButton
                busy = true; status = "Testing with the word \"ubuntu\"…"
                scope.launch {
                    status = withContext(Dispatchers.IO) {
                        val hold = uk.jj.swarm.search.Search.networkHold()
                        if (hold != null) hold.message else {
                            val provider = if (r.type == "torznab") TorznabProvider(r) else SiteProvider(r, ctx)
                            val outcome = runCatching { provider.query("ubuntu", fast = true) }.getOrNull()
                            val after = uk.jj.swarm.search.Search.networkHold()
                            if (after != null) after.message
                            else sourceTestMessage(outcome?.second ?: -1, outcome?.first?.size ?: 0)
                        }
                    }
                    busy = false
                }
            }) { Text("Test") }
            TextButton(onClick = onClose) { Text("Cancel") }
        }
    })
}

internal fun sourceTestMessage(status: Int, hits: Int): String = when {
    status == 401 || status == 403 -> "The source rejected access. Check the address, API key and permissions."
    status in 200..299 && hits == 0 -> "The source answered with no results for ubuntu."
    status in 200..299 -> "Working. The source returned $hits results."
    status > 0 -> "The source returned HTTP $status. Check the address and try again."
    else -> "Could not reach the source. Check the endpoint and try again."
}

// ------------------------------------------------------------------------------------------- rss + watchlist

@Composable
fun RssScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<RssRow>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    var add by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<RssRow?>(null) }
    LaunchedEffect(reload) { rows = withContext(Dispatchers.IO) { Db.get(ctx).feeds() } }
    BackPage("RSS feeds", { nav.popBackStack() }, actions = {
        IconButton(onClick = {
            val hold = uk.jj.swarm.search.Search.networkHold()
            if (hold != null) Ui.say(hold.message)
            else {
                WorkManager.getInstance(ctx).enqueueUniqueWork("manual-feed-check", androidx.work.ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<WatchWorker>().build())
                Ui.say("Feed and watchlist check queued")
            }
        }, modifier = Modifier.tvFocus()) { Icon(Icons.Filled.Refresh, "Check now") }
        IconButton(onClick = { add = true }) { Icon(Icons.Filled.Add, "Add a feed") }
    }) {
        Text("A feed is a list a site publishes of its newest torrents. Swarm TV checks each feed about once an hour. New items that match your filter are downloaded automatically, or just notified, as you choose.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp))
        if (rows.isEmpty()) EmptyState("No feeds yet.", "Tap + to add one.")
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            rows.forEach { r ->
                Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.name, fontSize = 16.sp)
                        if (r.review) Text("Review the feed address before use", color = MaterialTheme.colorScheme.tertiary, fontSize = 12.sp)
                        Text(r.url, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (uk.jj.swarm.engine.PlainHttp.risky(r.url)) Text("Not encrypted (http://): your VPN company or internet provider can see this feed. Use its https:// address if it has one.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        Text((if (r.filter.isBlank()) "Everything" else "Filter: ${r.filter}") + " · " + (if (r.auto) "downloads automatically" else "notifies only") + " · checked " + (if (r.lastCheck > 0) Fmt.age(r.lastCheck) else "never"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { editing = r; add = true }, modifier = Modifier.tvFocus()) { Icon(Icons.Filled.Edit, "Edit feed") }
                    IconButton(onClick = { scope.launch(Dispatchers.IO) { Db.get(ctx).deleteFeed(r.id); reload++ } }) { Icon(Icons.Filled.Delete, "Remove") }
                }
            }
        }
    }
    if (add) {
        val existing = editing
        var name by remember { mutableStateOf(existing?.name.orEmpty()) }
        var url by remember { mutableStateOf(existing?.url.orEmpty()) }
        var filter by remember { mutableStateOf(existing?.filter.orEmpty()) }
        var auto by remember { mutableStateOf(existing?.auto ?: false) }
        var plainWarned by remember { mutableStateOf<String?>(null) }; var httpsAlt by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }
        val warned = plainWarned == url.trim() && uk.jj.swarm.engine.PlainHttp.risky(url)
        fun close() { add = false; editing = null }
        AlertDialog(onDismissRequest = ::close, title = { Text(if (existing == null) "Add a feed" else "Edit feed") }, text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(url, { url = it }, label = { Text("Feed address") }, singleLine = true, modifier = Modifier.padding(top = 6.dp))
                OutlinedTextField(filter, { filter = it }, label = { Text("Filter (optional)") }, singleLine = true, modifier = Modifier.padding(top = 6.dp))
                Text("Words that must all appear in the title. Put - in front of a word to exclude it. Empty means everything.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) { Text("Download matches automatically", modifier = Modifier.weight(1f)); Switch(auto, { auto = it }) }
                Text("Items already in the feed when you add it are skipped. Only new ones count.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (warned) {
                    Text(uk.jj.swarm.engine.PlainHttp.WARNING + (if (httpsAlt != null) " This feed works with https://." else " This feed didn't answer on https://, so it may only have http://."),
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                    if (httpsAlt != null) TextButton(onClick = { url = httpsAlt!!; httpsAlt = null; plainWarned = null }, modifier = Modifier.tvFocus()) { Text("Use https:// instead") }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }, confirmButton = { TextButton(enabled = !busy, onClick = {
            val address = url.trim()
            val parsed = runCatching { java.net.URI(address) }.getOrNull()
            if (parsed?.scheme?.lowercase() !in setOf("http", "https") || parsed?.host.isNullOrBlank()) {
                Ui.say("Enter a valid HTTP or HTTPS feed address.")
            } else if (uk.jj.swarm.engine.PlainHttp.risky(address) && plainWarned != address) {
                busy = true
                scope.launch { httpsAlt = withContext(Dispatchers.IO) { uk.jj.swarm.engine.PlainHttp.httpsWorks(address) }; plainWarned = address; busy = false }
            } else scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        val db = Db.get(ctx)
                        val label = name.trim().ifBlank { "Feed" }
                        if (existing == null) db.addFeed(label, address, filter.trim(), auto)
                        else db.updateFeed(existing, label, address, filter.trim(), auto)
                    }.isSuccess
                }
                if (saved) { reload++; close() } else Ui.say("Could not save this feed.")
            }
        }, modifier = Modifier.tvFocus()) { Text(if (warned) "Keep http:// and save" else "Save") } },
            dismissButton = { TextButton(onClick = ::close, modifier = Modifier.tvFocus()) { Text("Cancel") } })
    }
}

@Composable
fun WatchScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<WatchRow>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    var add by remember { mutableStateOf(false) }
    LaunchedEffect(reload) { rows = withContext(Dispatchers.IO) { Db.get(ctx).watches() } }
    BackPage("Watchlist", { nav.popBackStack() }, actions = { IconButton(onClick = { add = true }) { Icon(Icons.Filled.Add, "Add") } }) {
        Text("Saved searches. About once an hour Swarm TV runs each one across your sources and your DHT index, with the filters it was saved with, and sends a notification when something new appears.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp))
        if (rows.isEmpty()) EmptyState("Nothing on your watchlist.", "Tap the bell on any search, in Search or the DHT tab, to add it.")
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            rows.forEach { r ->
                Row(Modifier.fillMaxWidth().tvFocus().clickable { SearchState.loadFilter(); SearchState.useFilter(r.filter); SearchState.run(ctx, r.query, includeDht = r.dht); Ui.tab.value = 1; nav.popBackStack() }.padding(start = 22.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.NotificationsActive, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(r.query.ifBlank { "Anything new" }, fontSize = 16.sp)
                        if (!r.filter.isEmpty) Text(r.filter.summary(), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        Text("Checked " + if (r.lastCheck > 0) Fmt.age(r.lastCheck) else "never", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { scope.launch(Dispatchers.IO) { Db.get(ctx).deleteWatch(r.id); reload++ } }) { Icon(Icons.Filled.Delete, "Remove") }
                }
            }
        }
    }
    if (add) {
        var q by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { add = false }, title = { Text("Watch a search") }, text = { OutlinedTextField(q, { q = it }, label = { Text("Search words") }, singleLine = true) },
            confirmButton = { TextButton(onClick = { if (q.isNotBlank()) scope.launch(Dispatchers.IO) { Db.get(ctx).addWatch(q.trim()); reload++ }; add = false }) { Text("Save") } }, dismissButton = { TextButton(onClick = { add = false }) { Text("Cancel") } })
    }
}

// ------------------------------------------------------------------------------------------- create

@Composable
fun CreateScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<Pair<Uri, Boolean>?>(null) }
    var trackers by remember { mutableStateOf(Prefs.trackers) }
    var comment by remember { mutableStateOf("") }
    var priv by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var magnet by remember { mutableStateOf<String?>(null) }
    var qr by remember { mutableStateOf(false) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) selected = uri to false }
    val pickDir = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) selected = uri to true }

    BackPage("Create a torrent", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 14.dp)) {
            Text("Select a file or folder you’re allowed to share. Swarm TV makes a private copy for seeding and gives you a magnet link.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { runCatching { pickFile.launch(arrayOf("*/*")) }.onFailure { Ui.say("No document picker is available on this device.") } }) { Icon(Icons.Filled.Description, null); Spacer(Modifier.width(6.dp)); Text("Pick a file") }
                OutlinedButton(onClick = { runCatching { pickDir.launch(null) }.onFailure { Ui.say("No folder picker is available on this device.") } }) { Icon(Icons.Filled.Folder, null); Spacer(Modifier.width(6.dp)); Text("Pick a folder") }
            }
            selected?.let { Text(if (it.second) "Folder selected" else "File selected", fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 10.dp)) }
            OutlinedTextField(trackers, { trackers = it }, label = { Text("Trackers, one per line") }, minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
            OutlinedTextField(comment, { comment = it }, label = { Text("Comment (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Private torrent"); Text("Peers are found only through the trackers above, not DHT", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Switch(priv, { priv = it })
            }
            Button(enabled = selected != null && !busy, onClick = {
                val choice = selected ?: return@Button
                val announce = trackers.lines().map(String::trim).filter(String::isNotBlank)
                val privateTorrent = priv
                val note = comment.trim()
                busy = true
                magnet = null
                scope.launch {
                    try {
                        val copied = uk.jj.swarm.SeedFiles.stage(ctx, choice.first, choice.second)
                        val result = copied?.let { file ->
                            withContext(Dispatchers.IO) { Engine.create(file, announce, privateTorrent, note) }
                                .also { if (it == null) file.parentFile?.deleteRecursively() }
                        }
                        magnet = result
                        Ui.say(if (result != null) "Torrent created and queued for seeding" else "Could not read the selection or create a torrent")
                    } finally { busy = false }
                }
            }, modifier = Modifier.fillMaxWidth().padding(top = 16.dp).tvFocus(), shape = RoundedCornerShape(24.dp)) { Text(if (busy) "Preparing the selected files…" else "Create and queue") }
            magnet?.let { m ->
                Text("Magnet link", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 18.dp))
                Text(m, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { Actions.copy(ctx, m, "Magnet link copied") }) { Text("Copy") }
                    FilledTonalButton(onClick = { Actions.share(ctx, m) }) { Text("Share") }
                    FilledTonalButton(onClick = { qr = true }) { Text("QR") }
                }
                Text("The .torrent file and source copy are stored inside Swarm TV.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
    if (qr && magnet != null) QrDialog(magnet!!) { qr = false }
}

// ------------------------------------------------------------------------------------------- about + backup

@Composable
fun AboutScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u ->
        if (u != null) scope.launch(Dispatchers.IO) { try { val backup = Actions.exportJson(ctx)
            requireNotNull(ctx.contentResolver.openOutputStream(u)).use { it.write(backup.encodeToByteArray()) }
            val missing = org.json.JSONObject(backup).optInt("unavailableTorrentLinks")
            Ui.say(if (missing == 0) "Backup file saved" else "Backup saved. $missing torrent links lacked verified metadata.") } catch (e: Exception) { Ui.say("Could not save the backup file") } }
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) scope.launch(Dispatchers.IO) { val t = try { ctx.contentResolver.openInputStream(u)?.use { val bytes = java.io.ByteArrayOutputStream()
            val block = ByteArray(16384)
            while (true) {
                val count = it.read(block)
                if (count < 0) break
                require(bytes.size() + count <= uk.jj.swarm.Backup.MAX_BYTES)
                bytes.write(block, 0, count)
            }
            bytes.toByteArray().decodeToString(throwOnInvalidSequence = true) } } catch (e: Exception) { null }; Ui.say(if (t == null) "Could not read that file" else Actions.importJson(ctx, t)) }
    }
    val engine = remember { try { LibTorrent.version() } catch (e: Throwable) { "?" } }

    BackPage("About and backup", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Row(Modifier.padding(22.dp), verticalAlignment = Alignment.CenterVertically) {
                Honeycomb(Modifier.size(84.dp, 64.dp)); Spacer(Modifier.width(12.dp))
                Column { Text("Swarm TV", fontSize = 24.sp, fontWeight = FontWeight.Bold); Text("Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · libtorrent $engine", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant); Text(uk.jj.swarm.TorusLinks.DEVELOPER, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            SectionTitle(Icons.Filled.Backup, "Backup")
            var backupNote by remember { mutableStateOf(false) }
            ValueRow("Save a backup file", "", "Portable settings, torrent links, sources and feeds. Credentials, private tracker links and device paths are excluded.") {
                backupNote = true
            }
            if (backupNote) AlertDialog(onDismissRequest = { backupNote = false }, title = { Text("Save a backup file") },
                text = { Text("This file isn't encrypted. It lists your torrent links, sources and feeds. Keep it somewhere private, and delete it once you've restored it.") },
                confirmButton = { TextButton(onClick = { backupNote = false; Actions.launchPicker(export, "swarm-backup.json") }, modifier = Modifier.tvFocus()) { Text("Save") } },
                dismissButton = { TextButton(onClick = { backupNote = false }, modifier = Modifier.tvFocus()) { Text("Cancel") } })
            ValueRow("Restore from a backup file", "", "Validates the file first. Download links wait until storage is available.") {
                Actions.launchPicker(restore, arrayOf("application/json", "*/*"))
            }
            SectionTitle(Icons.Filled.SystemUpdate, "Updates")
            ValueRow("Check for updates", "", "Open the Swarm TV page on torusapps.com") { openLink(ctx, uk.jj.swarm.TorusLinks.PAGE) }
            SectionTitle(Icons.Filled.Public, "TorusApps.com")
            ValueRow("Website", "", "torusapps.com/swarm-tv/") { openLink(ctx, uk.jj.swarm.TorusLinks.PAGE) }
            ValueRow("More apps", "", "Other apps by the same developer") { openLink(ctx, uk.jj.swarm.TorusLinks.HOME) }
            ValueRow("Privacy policy", "", "torusapps.com/swarm-tv/privacy/") { openLink(ctx, uk.jj.swarm.TorusLinks.PRIVACY) }
            ValueRow("Email", "", uk.jj.swarm.TorusLinks.EMAIL) { openLink(ctx, "mailto:" + uk.jj.swarm.TorusLinks.EMAIL) }
            SectionTitle(Icons.Filled.Gavel, "Open source licences")
            Text("Swarm TV is built on these open-source projects:\n\n• libtorrent (Arvid Norberg and contributors), BSD 3-Clause\n• libtorrent4j (Alden Torres), MIT\n• WireGuard tunnel (WireGuard LLC), Apache 2.0, with wireguard-go and other included notices\n• AndroidX, Jetpack Compose and Media3 (Google), Apache 2.0\n• FFmpeg audio decoders via the Jellyfin Media3 build, LGPL 2.1+ / GPL 3\n• OkHttp (Square), Apache 2.0\n• jsoup (Jonathan Hedley), MIT\n• ZXing and ZXing Android Embedded, Apache 2.0\n• Kotlin and kotlinx.coroutines (JetBrains), Apache 2.0\n• Firefox translations / Bergamot and Marian (Mozilla and contributors), MPL 2.0, with SentencePiece and Ruy, Apache 2.0, for the optional title translation",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp))
            Text("BitTorrent is a way of moving files. What you move with it is your responsibility: only download and share things you have the right to.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 16.dp))
        }
    }
}

// ------------------------------------------------------------------------------------------- browser

/** Remote-friendly reader. Network calls go through the same VPN-bound client as search. */
@Composable
fun BrowserScreen(nav: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initial = remember { (Ui.browserUrl ?: Prefs.getS("browserHome", "https://archive.org")).also { Ui.browserUrl = null } }
    val protection by uk.jj.swarm.engine.Net.protection.collectAsState()
    var address by remember { mutableStateOf(initial) }
    var page by remember { mutableStateOf(initial) }
    var document by remember { mutableStateOf<org.jsoup.nodes.Document?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    val history = remember { mutableStateListOf<String>() }

    fun go(input: String) {
        val text = input.trim()
        if (text.isEmpty()) return
        if (text.startsWith("magnet:", true)) {
            scope.launch { Ui.say(Actions.addAny(context, text, "Browser")) }
            return
        }
        val url = when {
            text.startsWith("http://", true) || text.startsWith("https://", true) -> text
            text.contains('.') && !text.contains(' ') -> "https://$text"
            else -> "https://duckduckgo.com/html/?q=" + Uri.encode(text)
        }
        if (runCatching { java.net.URI(url).path.endsWith(".torrent", true) }.getOrDefault(false)) {
            scope.launch { Ui.say(Actions.addAny(context, url, "Browser")) }
            return
        }
        if (url != page) { history.add(page); page = url } else reload++
        address = url
    }
    fun back() {
        if (history.isEmpty()) nav.popBackStack()
        else { page = history.removeAt(history.lastIndex); address = page }
    }
    BackHandler { back() }
    LaunchedEffect(page, reload, protection) {
        if (uk.jj.swarm.engine.VpnGuard.blocking()) {
            document = null
            failure = "Connect a VPN to open this page."
            loading = false
        } else {
            loading = true
            failure = ""
            document = null
            val response = withContext(Dispatchers.IO) { Http.get(page) }
            val html = response.body
            if (response.code in 200..299 && html != null) {
                document = withContext(Dispatchers.Default) { org.jsoup.Jsoup.parse(html, response.url) }
                address = response.url
            } else failure = "Could not open this page. Check the address and VPN connection."
            loading = false
        }
    }

    BackPage("Browser", { back() }, actions = {
        IconButton(onClick = { reload++ }, modifier = Modifier.tvFocus()) { Icon(Icons.Filled.Refresh, "Reload") }
        IconButton(onClick = { Prefs.setS("browserHome", page); Ui.say("Saved start page") }, modifier = Modifier.tvFocus()) { Icon(Icons.Filled.Home, "Save start page") }
    }) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(address, { address = it }, singleLine = true, placeholder = { Text("Web address or search words") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go(address) }),
                modifier = Modifier.weight(1f))
            Button(onClick = { go(address) }, modifier = Modifier.tvFocus()) { Text("Open") }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failure.isNotBlank()) Text(failure, modifier = Modifier.padding(18.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        document?.let { doc ->
            val summary = remember(doc) { doc.select("p").asSequence().map { it.text() }.filter { it.length > 32 }.take(8).joinToString("\n\n").take(2600) }
            val links = remember(doc) {
                doc.select("a[href]").asSequence().mapNotNull { anchor ->
                    val raw = anchor.attr("href")
                    val target = if (raw.startsWith("magnet:", true)) raw else anchor.absUrl("href")
                    val label = anchor.text().ifBlank { anchor.attr("title") }.take(220)
                    if (label.isBlank() || !(target.startsWith("https://") || target.startsWith("http://") || target.startsWith("magnet:", true))) null
                    else label to target
                }.distinctBy { it.second }.take(250).toList().sortedByDescending {
                    it.second.startsWith("magnet:", true) || it.second.substringBefore('?').endsWith(".torrent", true)
                }
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(doc.title().ifBlank { Uri.parse(address).host.orEmpty() }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("This reader shows page text and links. For buttons or sign-ins that require JavaScript, use a browser covered by your VPN.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                if (summary.isNotBlank()) Text(summary, modifier = Modifier.padding(vertical = 10.dp))
                links.forEach { (label, target) -> ValueRow(label, "", null) { go(target) } }
                if (summary.isBlank() && links.isEmpty()) Text("This page has no readable text or links.")
            }
        }
    }
}

private fun openLink(ctx: android.content.Context, url: String) {
    val i = if (url.startsWith("mailto:")) android.content.Intent(android.content.Intent.ACTION_SENDTO, Uri.parse(url)) else android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url))
    try {
        ctx.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: android.content.ActivityNotFoundException) {
        if (url.startsWith("https://")) { Ui.browserUrl = url; Ui.go.value = "browser" }
        else Ui.say("Email hello@torusapps.com from a device with an email app.")
    }
}
