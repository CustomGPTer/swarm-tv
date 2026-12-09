@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.swarm.Actions
import uk.jj.swarm.Db
import uk.jj.swarm.DhtRow
import uk.jj.swarm.Filter
import uk.jj.swarm.Fmt
import uk.jj.swarm.Kind
import uk.jj.swarm.Translator
import uk.jj.swarm.Magnet
import uk.jj.swarm.Prefs
import uk.jj.swarm.Ui
import uk.jj.swarm.engine.Crawler
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.Scrape
import uk.jj.swarm.search.Hit
import uk.jj.swarm.search.Safety
import uk.jj.swarm.search.Search

val Green = Color(0xFF2E9E5B)
val Red = Color(0xFFD64545)

/** Search results live here so they survive switching tabs. */
object SearchState {
    var query by mutableStateOf("")
    var hits by mutableStateOf<List<Hit>>(emptyList())
    var live by mutableStateOf<Map<String, Scrape.SL>>(emptyMap())
    var loading by mutableStateOf(false)
    var progress by mutableStateOf("")
    var issue by mutableStateOf<Search.Hold?>(null)
    var sourceFailed by mutableStateOf(false)
    var includeIndex by mutableStateOf(false)
        private set
    var searched by mutableStateOf(false)
    var sort by mutableIntStateOf(0)       // 0 seeders, 1 newest, 2 biggest, 3 smallest
    var filter by mutableStateOf(Filter())
    var english by mutableStateOf<Map<String, String>>(emptyMap())   // original title to English, for foreign titles
    var files: List<Pair<String, Long>>? = null   // file list already known for the result being viewed
    private var filterLoaded = false
    private val asked = HashSet<String>()
    private var job: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main)

    /** The filters are remembered between visits; read them once, the first time the Search tab is shown. */
    fun loadFilter() { if (!filterLoaded) { filterLoaded = true; filter = Filter.saved("search") } }
    fun useFilter(f: Filter) { filter = f; Filter.save("search", f) }

    fun run(ctx: android.content.Context, q: String, includeDht: Boolean = false) {
        job?.cancel()
        includeIndex = includeDht
        query = q; searched = true; loading = true; hits = emptyList(); live = emptyMap(); progress = ""; issue = null; sourceFailed = false
        synchronized(asked) { asked.clear() }; english = emptyMap()
        val app = ctx.applicationContext
        job = scope.launch {
            if (q.isNotBlank() && Prefs.getB("keepSearchHistory", false)) withContext(Dispatchers.IO) { Db.get(app).addHistory(q.trim()) }
            val indexed = if (includeDht) withContext(Dispatchers.IO) {
                Db.get(app).dhtSearch(q, 0, 200, filter).map(Search::indexHit)
            } else emptyList()
            val result = Search.run(app, q) { partial, done, total ->
                hits = (partial + indexed).distinctBy { it.key }
                progress = "$done of $total sources checked"
                translate(app, partial)
            }
            issue = result.hold
            sourceFailed = result.total > 0 && result.answered == 0
            hits = (result.hits + indexed).distinctBy { it.key }; loading = false
            translate(app, hits)
            live = if (result.hold == null) Search.live(hits) else emptyMap()
        }
    }

    /** Puts English under Russian, Chinese and Japanese titles as results arrive (when translation is switched on). */
    private fun translate(app: android.content.Context, list: List<Hit>) {
        if (!Prefs.translate) return
        val fresh = synchronized(asked) { list.map { it.title }.filter { asked.add(it) } }
        if (fresh.isEmpty()) return
        scope.launch {
            val got = withContext(Dispatchers.IO) { try { Translator.titles(app, fresh) } catch (e: Exception) { emptyMap() } }
            if (got.isNotEmpty()) english = english + got
        }
    }

    fun seeders(h: Hit): Int = h.hash?.let { live[it]?.seeders }?.let { maxOf(it, h.seeders) } ?: h.seeders
    fun leechers(h: Hit): Int = h.hash?.let { live[it]?.leechers }?.let { maxOf(it, h.leechers) } ?: h.leechers
}

@Composable
fun SearchScreen(nav: NavHostController, openMenu: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s = SearchState
    var text by remember { mutableStateOf(s.query) }
    var history by remember { mutableStateOf<List<String>>(emptyList()) }
    var sourceCount by remember { mutableIntStateOf(0) }
    var skipped by remember { mutableIntStateOf(0) }   // Swarm TV: sources left out because the health check found them dead
    var sortMenu by remember { mutableStateOf(false) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var confirm by remember { mutableStateOf<Hit?>(null) }
    LaunchedEffect(Unit) { s.loadFilter() }
    LaunchedEffect(s.sort, s.filter, s.query) { listState.scrollToItem(0) }
    LaunchedEffect(s.searched) { withContext(Dispatchers.IO) { history = if (Prefs.getB("keepSearchHistory", false)) Db.get(ctx).history() else emptyList(); sourceCount = Search.providers(ctx).size; skipped = Search.providers(ctx, includeDead = true).size - sourceCount } }

    val shown = remember(s.hits, s.live, s.sort, s.filter, s.english) {
        val now = System.currentTimeMillis()
        s.hits.filter { s.filter.matches(it.title, s.english[it.title], Search.categoryOf(it), it.size, s.seeders(it), it.published, it.note.startsWith("Web seeded"), now) }.let { l ->
            when (s.sort) { 1 -> l.sortedByDescending { it.published }; 2 -> l.sortedByDescending { it.size }; 3 -> l.sortedBy { if (it.size < 0) Long.MAX_VALUE else it.size }; else -> l.sortedByDescending { s.seeders(it) } }
        }
    }

    Page("Search", header = {
        SearchHeader(text, { text = it }, "Search your sources", null, { s.run(ctx, text) }, leading = { IconButton(onClick = openMenu) { Icon(Icons.Filled.Menu, "Menu") } })
    }) {
        if (!s.searched) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Row(Modifier.fillMaxWidth().tvFocus().clickable { nav.navigate("sources") }.padding(horizontal = 22.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Dns, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text("$sourceCount source${if (sourceCount == 1) "" else "s"} switched on" + if (skipped > 0) " · $skipped not answering" else "", fontWeight = FontWeight.Medium)
                        Text("Add a Jackett or Torznab address, or any website address", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.padding(horizontal = 22.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = { text = ""; s.run(ctx, "") }, label = { Text("Latest from your sources") }, leadingIcon = { Icon(Icons.Filled.NewReleases, null, Modifier.size(18.dp)) })
                    AssistChip(onClick = { Ui.tab.value = 2 }, label = { Text("Search the DHT index") }, leadingIcon = { Icon(Icons.Filled.Hub, null, Modifier.size(18.dp)) })
                }
                if (history.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 10.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Recent searches", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { scope.launch(Dispatchers.IO) { Db.get(ctx).clearHistory(); history = emptyList() } }) { Text("Clear") }
                    }
                    history.forEach { h ->
                        Row(Modifier.fillMaxWidth().tvFocus().clickable { text = h; s.run(ctx, h) }.padding(horizontal = 22.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.History, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(14.dp)); Text(h, fontSize = 15.sp)
                        }
                    }
                } else EmptyState("Type a few words and press search.", "Results show seeders, leechers, size and age.")
            }
        } else {
            FilterBar(s.filter) { s.useFilter(it) }
            Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                val hidden = s.hits.size - shown.size
                Text(if (s.loading) "Searching… ${s.progress}" else "${shown.size} result${if (shown.size == 1) "" else "s"}" + (if (hidden > 0) " · $hidden hidden by filters" else ""), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.weight(1f))
                if (s.query.isNotBlank()) IconButton(onClick = { val f = s.filter; scope.launch(Dispatchers.IO) { Ui.say(watch(ctx, s.query, f)) } }) { Icon(Icons.Filled.NotificationAdd, "Watch this search") }
                Box {
                    TextButton(onClick = { sortMenu = true }) { Icon(Icons.Filled.Sort, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(listOf("Seeders", "Newest", "Biggest", "Smallest")[s.sort]) }
                    DropdownMenu(sortMenu, { sortMenu = false }) { listOf("Most seeders", "Newest first", "Biggest first", "Smallest first").forEachIndexed { i, l -> DropdownMenuItem({ Text(l) }, { s.sort = i; sortMenu = false }) } }
                }
            }
            if (s.loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 22.dp).height(2.dp))
            if (shown.isEmpty() && !s.loading && s.hits.isNotEmpty()) EmptyState("Nothing matches your filters.", "${s.hits.size} result${if (s.hits.size == 1) " is" else "s are"} hidden.", "Clear filters") { s.useFilter(Filter()) }
            else if (shown.isEmpty() && !s.loading && s.issue != null) {
                val hold = s.issue
                EmptyState(hold?.message.orEmpty(), "Retry after your connection is ready.",
                    if (hold == Search.Hold.VPN) "VPN settings" else "Retry") {
                    if (hold == Search.Hold.VPN) nav.navigate("vpn") else s.run(ctx, s.query, s.includeIndex)
                }
            }
            else if (shown.isEmpty() && !s.loading && s.sourceFailed) EmptyState(
                "Search sources could not answer.", "Check your sources and try again.", "Search sources",
            ) { nav.navigate("sources") }
            else if (shown.isEmpty() && !s.loading) EmptyState(if (sourceCount == 0) "No search sources are switched on." else "Nothing found.", if (sourceCount == 0) "Add one in Search sources." else "Try fewer words, or the DHT tab.", if (sourceCount == 0) "Search sources" else null) { nav.navigate("sources") }
            else LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
                items(shown, key = { it.key }) { h ->
                    val badge = if (Prefs.safety) remember(h.key) { Safety.badge(h.title, h.size, null) } else 0
                    HitRow(h.title, h.source, h.size, s.seeders(h), s.leechers(h), h.published, h.note, h.hash?.let { Engine.has(it) } == true,
                        english = s.english[h.title], badge = badge,
                        onClick = { Ui.hit = h; Ui.hitEnglish = s.english[h.title]; s.files = null; nav.navigate("result") },
                        onDownload = { if (badge == 2) confirm = h else scope.launch { Actions.addHitAndSay(ctx, h) } })
                }
            }
        }
    }
    confirm?.let { h -> RiskyDialog(h, null, { confirm = null }) { confirm = null; scope.launch { Actions.addHitAndSay(ctx, h) } } }
}

/** Adds a saved search with the filters in use, unless the same words are already being watched. */
fun watch(ctx: android.content.Context, query: String, f: Filter): String {
    val q = query.trim()
    val db = Db.get(ctx)
    if (db.watches().any { it.query.equals(q, true) }) return "\"$q\" is already on your watchlist"
    db.addWatch(q, f)
    return "Watching \"$q\"" + (if (f.isEmpty) "" else " with your filters") + ". You'll get a notification when something new appears in your sources or the DHT index."
}

/** Asks before downloading a result that the safety checks flag as risky. */
@Composable
fun RiskyDialog(h: Hit, files: List<Pair<String, Long>>?, onNo: () -> Unit, onYes: () -> Unit) {
    val r = Safety.assess(h.title, h.size, 1, files)
    ChoiceDialog("This looks risky", "Cancel", "Download anyway", onNo, onYes) {
        r.reasons.forEach { Text(it, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
        Text("Open the result to see its files before you decide.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    }
}

/** The filter row: a Filters button that opens the full set, then one chip for each file type. */
@Composable
fun FilterBar(f: Filter, onChange: (Filter) -> Unit) {
    var sheet by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 8.dp, top = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(f.count > 0, { sheet = true }, { Text(if (f.count > 0) "Filters · ${f.count}" else "Filters") }, leadingIcon = { Icon(Icons.Filled.Tune, null, Modifier.size(18.dp)) })
        for (t in Kind.TYPES) FilterChip(f.type == t, { onChange(f.copy(type = t)) }, { Text(t) })
    }
    if (sheet) FilterSheet(f, onChange) { sheet = false }
}

/** Size, age, seeders, video quality and words to leave out. Changes apply straight away. */
@Composable
fun FilterSheet(start: Filter, onChange: (Filter) -> Unit, onClose: () -> Unit) {
    var f by remember { mutableStateOf(start) }
    fun set(n: Filter) { f = n; onChange(n) }
    val last = Filter.SIZES.lastIndex.toFloat()
    var range by remember { mutableStateOf(f.minSize.toFloat()..f.maxSize.toFloat()) }
    var words by remember { mutableStateOf(f.exclude) }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp).padding(bottom = 28.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Filters", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = { range = 0f..last; words = ""; set(Filter(type = f.type)) }) { Text("Reset") }
            }
            Text("Results that don't match are hidden. Anything a source doesn't say (for example its age) is hidden by that filter.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

            Text("Size", fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 18.dp))
            Text("${Filter.sizeLabel(range.start.toInt())} to ${Filter.sizeLabel(range.endInclusive.toInt())}".replace("No minimum to No maximum", "Any size").replace("No minimum to ", "Up to ").replace(" to No maximum", " or bigger"), fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
            RangeSlider(value = range, onValueChange = { r -> range = Math.round(r.start).toFloat()..Math.round(r.endInclusive).toFloat() }, valueRange = 0f..last, steps = Filter.SIZES.size - 2,
                onValueChangeFinished = { set(f.copy(minSize = range.start.toInt(), maxSize = range.endInclusive.toInt())) })

            Text("Age", fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 10.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Filter.AGES.forEachIndexed { i, (label, _) -> FilterChip(f.age == i, { set(f.copy(age = i)) }, { Text(label) }) }
            }
            Text("Seeders", fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 10.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Filter.SEEDS.forEachIndexed { i, (label, _) -> FilterChip(f.seeds == i, { set(f.copy(seeds = i)) }, { Text(label) }) }
            }
            Text("Video quality", fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 10.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Filter.QUALITIES.forEach { q -> FilterChip(f.quality == q, { set(f.copy(quality = q)) }, { Text(q.ifEmpty { "Any" }) }) }
            }
            Text("Taken from the name, for example 1080p or 2160p. Results whose name doesn't say are hidden.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Leave out", fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 14.dp))
            OutlinedTextField(words, { words = it; set(f.copy(exclude = it)) }, placeholder = { Text("For example: cam, sample, trailer") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            Text("Results with any of these words in the name are hidden. Separate them with spaces or commas.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = onClose, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth().padding(top = 18.dp)) { Text("Done") }
        }
    }
}

@Composable
fun HitRow(title: String, source: String, size: Long, seeders: Int, leechers: Int, published: Long, note: String, added: Boolean, ageLabel: String = "",
           english: String? = null, badge: Int = 0, onClick: () -> Unit, onDownload: () -> Unit) {
    Row(Modifier.fillMaxWidth().tvFocus().clickable(onClick = onClick).padding(start = 22.dp, end = 10.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
            if (!english.isNullOrBlank()) EnglishLine(english, 2)
            if (badge > 0) Row(Modifier.padding(top = 3.dp)) { RiskPill(badge) }
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                HealthDot(if (seeders < 0 && note.startsWith("Web seeded")) 99 else seeders)
                if (seeders >= 0) Text("▲ $seeders", color = Green, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                if (leechers >= 0) Text("▼ $leechers", color = Red, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                if (seeders < 0 && leechers < 0) Text(if (note.isNotBlank()) note.substringBefore(':') else "Seeders not known", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(Fmt.size(size), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text((ageLabel + " " + Fmt.age(published)).trim(), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(source, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 2.dp), maxLines = 1)
        }
        Box(Modifier.padding(start = 6.dp).size(40.dp).clip(CircleShape).tvFocus().clickable(enabled = !added, onClick = onDownload), contentAlignment = Alignment.Center) {
            Icon(if (added) Icons.Filled.Check else Icons.Filled.Download, if (added) "Already added" else "Download", tint = if (added) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary)
        }
    }
}

/** The English translation shown under a Russian, Chinese or Japanese title. */
@Composable
fun EnglishLine(english: String, maxLines: Int = 2, size: Int = 13) {
    Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 2.dp, end = 6.dp).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.primaryContainer).padding(horizontal = 4.dp)) {
            Text("EN", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Text(english, fontSize = size.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = maxLines, overflow = TextOverflow.Ellipsis, lineHeight = (size + 4).sp)
    }
}

/** Red "Risky" or amber "Check" label on a result the safety checks flag. */
@Composable
fun RiskPill(level: Int) {
    if (level >= 2) Pill("⚠ Risky", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
    else if (level == 1) Pill("Check before downloading", Color(0xFFFFF1D6), Color(0xFF7A4B00))
}

/** Everything known about one search result, plus the file list fetched from the swarm. */
@Composable
fun ResultScreen(nav: NavHostController) {
    val engineReady by Engine.ready.collectAsState()
    val engineBlocked by Engine.blocked.collectAsState()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val h0 = Ui.hit
    if (h0 == null) { BackPage("Result", { nav.popBackStack() }) { EmptyState("Nothing to show.", "") }; return }
    // A site that only gives a .torrent link often has the info-hash in that link: use it, so peers can be asked.
    val h = remember(h0.key) { if (h0.hash == null) h0.torrentUrl?.let { uk.jj.swarm.search.SiteReader.hashInUrl(it) }?.let { h0.copy(hash = it) } ?: h0 else h0 }
    var adding by remember { mutableStateOf(false) }
    var files by remember { mutableStateOf(SearchState.files) }
    var peeking by remember { mutableStateOf(false) }
    var peekFailed by remember { mutableStateOf(false) }
    var dhtPeers by remember { mutableIntStateOf(-2) }
    var sl by remember { mutableStateOf(h.hash?.let { SearchState.live[it] }) }
    var qr by remember { mutableStateOf(false) }
    var added by remember { mutableStateOf(h.hash?.let { Engine.has(it) } == true) }
    var english by remember { mutableStateOf(Ui.hitEnglish) }
    var choosing by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<Set<String>?>(null) }   // null: every file
    var confirm by remember { mutableStateOf(false) }
    val magnet = h.magnet ?: h.hash?.let { Magnet.build(it, h.title) }
    LaunchedEffect(h.key) { if (english == null && Prefs.translate) english = withContext(Dispatchers.IO) { try { Translator.titles(ctx, listOf(h.title))[h.title] } catch (e: Exception) { null } } }

    LaunchedEffect(h.key) {
        if (magnet != null && h.hash != null && Engine.ready.value && Engine.blocked.value == null && Engine.networkAllowed()) {
            launch(Dispatchers.IO) { if (sl == null) sl = try { Scrape.scrape(listOf(h.hash), Prefs.trackerList())[h.hash] } catch (e: Exception) { null } }
            launch(Dispatchers.IO) { dhtPeers = Engine.dhtPeers(h.hash, 12) }
            if (files == null) {
                peeking = true
                val meta = withContext(Dispatchers.IO) { Engine.peek(magnet, 35, withTrackers = true) }
                peeking = false
                if (meta != null) files = meta.files else peekFailed = true
            }
        }
    }
    val seeders = maxOf(h.seeders, sl?.seeders ?: -1); val leechers = maxOf(h.leechers, sl?.leechers ?: -1)
    val size = if (h.size > 0) h.size else files?.sumOf { it.second } ?: -1
    val risk = if (Prefs.safety) Safety.assess(h.title, size, seeders, files) else Safety.Risk(0, emptyList())
    val picked = chosen?.takeIf { c -> files != null && c.size < files!!.size }
    fun download() {
        adding = true
        scope.launch {
            val result = Actions.addHitAndSay(ctx, h, picked)
            adding = false
            added = result.startsWith("Added") || result.startsWith("Already") ||
                result.endsWith("Added again.") || result == "That torrent is already in your list"
        }
    }

    BackPage("Details", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text(h.title, fontSize = 19.sp, fontWeight = FontWeight.Bold, lineHeight = 24.sp, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = if (english.isNullOrBlank()) 14.dp else 2.dp))
            if (!english.isNullOrBlank()) Box(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp)) { EnglishLine(english!!, 4, 15) }
            Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Column { Text(if (seeders >= 0) "$seeders" else "–", color = Green, fontSize = 22.sp, fontWeight = FontWeight.Bold); Text("Seeders", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Column { Text(if (leechers >= 0) "$leechers" else "–", color = Red, fontSize = 22.sp, fontWeight = FontWeight.Bold); Text("Leechers", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Column { Text(Fmt.size(size), fontSize = 22.sp, fontWeight = FontWeight.Bold); Text("Size", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Column { Text(Fmt.age(h.published).removeSuffix(" ago"), fontSize = 22.sp, fontWeight = FontWeight.Bold); Text(if (h.source == "DHT") "Since first seen" else "Age", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (risk.level > 0) Column(Modifier.padding(top = 12.dp)) {
                risk.reasons.forEach { Banner((if (risk.level == 2) "Warning: " else "Check: ") + it, if (risk.level == 2) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer, if (risk.level == 2) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onTertiaryContainer) }
            }
            Row(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (risk.level == 2) confirm = true else download() }, enabled = !added && !adding && chosen?.isEmpty() != true, shape = RoundedCornerShape(24.dp), modifier = Modifier.weight(1f)) {
                    if (adding) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(if (added) Icons.Filled.Check else Icons.Filled.Download, null); Spacer(Modifier.width(6.dp))
                    Text(when { adding -> "Getting the link…"; added -> "In Torrents"; picked != null -> "Download ${picked.size} of ${files!!.size}"; else -> "Download" }, maxLines = 1)
                }
                if (magnet != null) FilledTonalIconButton(onClick = { Actions.copy(ctx, magnet, "Magnet link copied") }) { Icon(Icons.Filled.ContentCopy, "Copy magnet link") }
                if (magnet != null) FilledTonalIconButton(onClick = { Actions.share(ctx, magnet) }) { Icon(Icons.Filled.Share, "Share") }
                if (magnet != null) FilledTonalIconButton(onClick = { qr = true }) { Icon(Icons.Filled.QrCode2, "QR code") }
            }
            Labeled("Source", h.source)
            if (h.category.isNotBlank() || Search.categoryOf(h) != "Other") Labeled("Type", Search.categoryOf(h))
            if (h.published > 0) Labeled(if (h.source == "DHT") "First seen" else "Published", java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.UK).format(java.util.Date(h.published)))
            if (h.note.isNotBlank()) Labeled("Note", h.note)
            if (sl != null) Labeled("Finished", "${sl!!.completed} downloads counted by trackers")
            if (dhtPeers >= 0) Labeled("DHT peers", "$dhtPeers found just now")
            if (h.hash != null) Labeled("Info-hash", h.hash)
            if (h.page != null) Row(Modifier.fillMaxWidth().tvFocus().clickable { Ui.browserUrl = h.page; nav.navigate("browser") }.padding(horizontal = 20.dp, vertical = 8.dp)) {
                Text("Web page", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, modifier = Modifier.width(118.dp)); Text(h.page, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }

            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Files" + (files?.let { " (${it.size})" } ?: if (h.files > 0) " (${h.files})" else ""), fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                if (files != null && files!!.size > 1 && !added) {
                    if (choosing) {
                        TextButton(onClick = { chosen = if (chosen?.isEmpty() == true) null else emptySet() }) { Text(if (chosen?.isEmpty() == true) "Tick all" else "Untick all") }
                    }
                    TextButton(onClick = { choosing = !choosing; if (!choosing) chosen = null }) { Text(if (choosing) "Get every file" else "Choose files") }
                }
            }
            if (choosing && files != null) Text("Tick the files you want. Only those are downloaded; the rest are skipped.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp))
            when {
                files != null -> files!!.take(if (choosing) 2000 else 200).forEach { (p, sz) ->
                    val on = chosen?.contains(p) ?: true
                    Row(Modifier.fillMaxWidth().then(if (choosing) Modifier.tvFocus().clickable { val all = files!!.map { it.first }.toSet(); val cur = chosen ?: all; chosen = (if (on) cur - p else cur + p).let { n -> if (n.size == all.size) null else n } } else Modifier)
                        .padding(horizontal = 20.dp, vertical = if (choosing) 2.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (choosing) Checkbox(on, null, Modifier.padding(end = 6.dp))
                        Text(p, fontSize = 13.sp, modifier = Modifier.weight(1f), color = if (Safety.refuseOpen(p)) MaterialTheme.colorScheme.error else if (choosing && !on) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                        Text(Fmt.size(sz), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 10.dp))
                    }
                }
                peeking -> Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text("Asking the swarm for the file list…", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                h.pageOnly -> Text("This source keeps the download link on the result's own page. Tap Download and Swarm TV fetches it, or opens the page for you to tap the link.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp))
                peekFailed -> Text("No peer answered in time, so the file list is not known. It will appear after you download.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp))
                else -> Text(when {
                    magnet == null -> "This source only gives a .torrent file, so the file list shows once the download has started."
                    !engineReady -> "The torrent engine is still starting. Go back and open this again in a moment to see the file list."
                    engineBlocked != null -> "The file list is fetched from other peers, which can't be reached right now: ${engineBlocked!!.replaceFirstChar { it.lowercase() }}."
                    else -> "The file list is fetched from other peers, which needs a connection. Check you are online."
                }, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp))
            }
        }
    }
    if (qr && magnet != null) QrDialog(magnet) { qr = false }
    if (confirm) RiskyDialog(h.copy(size = size), files, { confirm = false }) { confirm = false; download() }
}

@Composable
fun DhtScreen(nav: NavHostController, openMenu: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val stats by Crawler.stats.collectAsState()
    val running by Crawler.running.collectAsState()
    val blocked by Engine.blocked.collectAsState()
    val engineReady by Engine.ready.collectAsState()
    var text by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf<List<DhtRow>>(emptyList()) }
    var mode by remember { mutableIntStateOf(Prefs.crawlMode) }
    var count by remember { mutableLongStateOf(0) }
    var filter by remember { mutableStateOf(Filter.saved("dht")) }
    var confirm by remember { mutableStateOf<Pair<Hit, List<Pair<String, Long>>>?>(null) }
    val englishTick by Translator.indexTick.collectAsState()
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(sort, query, filter) { listState.scrollToItem(0) }

    LaunchedEffect(query, sort, stats.indexed, filter, englishTick) {
        withContext(Dispatchers.IO) { val db = Db.get(ctx); rows = db.dhtSearch(query, sort, 200, filter); count = db.dhtCount() }
    }

    Page("DHT", header = {
        SearchHeader(text, { text = it; if (it.isBlank()) query = "" }, "Search the DHT index", null, { query = text }, leading = { IconButton(onClick = openMenu) { Icon(Icons.Filled.Menu, "Menu") } })
    }) {
        Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(Modifier.padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("%,d torrent%s in your index".format(count, if (count == 1L) "" else "s"), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    val status = when {
                        mode == 0 -> "Crawler is switched off"
                        blocked != null -> "Crawler waiting: $blocked"
                        !Engine.networkAllowed() -> "Crawler waiting for an allowed connection"
                        running && Engine.streaming.get() > 0 -> "Crawler paused while a video is playing"
                        running && !engineReady -> "Crawler starting…"
                        running -> "Crawling · ${"%,d".format(stats.nodes)} DHT nodes · ${stats.added} added this session · ${stats.queued} queued"
                        else -> "Crawler idle"
                    }
                    Text(status, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("What is this?", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp).tvFocus().clickable { Ui.helpTopic = "dht"; nav.navigate("help") })
                }
                Switch(mode != 0, { on -> mode = if (on) 1 else 0; Prefs.setI("crawlMode", mode); Crawler.update() })
            }
        }
        FilterBar(filter) { filter = it; Filter.save("dht", it) }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("Newest", "Seeders", "Biggest").forEachIndexed { i, l -> FilterChip(sort == i, { sort = i }, { Text(l) }) }
            Spacer(Modifier.weight(1f))
            Text(if (query.isBlank() && filter.isEmpty) listOf("Newly discovered", "Most seeders", "Biggest")[sort] else "${if (rows.size >= 200) "200+" else rows.size.toString()} match${if (rows.size == 1) "" else "es"}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 2.dp))
            if (query.isNotBlank() || !filter.isEmpty) IconButton(onClick = { val f = filter; val q = query; scope.launch(Dispatchers.IO) { Ui.say(watch(ctx, q, f)) } }) { Icon(Icons.Filled.NotificationAdd, "Watch this search") }
        }
        if (rows.isEmpty()) {
            if (!filter.isEmpty && count > 0) EmptyState("Nothing in your index matches these filters.", "The index only holds what the crawler has found so far.", "Clear filters") { filter = Filter(); Filter.save("dht", filter) }
            else EmptyState(if (query.isBlank()) "Your DHT index is empty so far." else "Nothing in your index matches.", if (query.isBlank()) "It fills while Swarm TV is open, and overnight on charge and Wi-Fi." else "The index only holds what the crawler has found so far.")
        }
        else LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
            items(rows, key = { it.hash }) { r ->
                val hit = Hit("DHT", r.name, Magnet.build(r.hash, r.name), null, r.hash, r.size, r.seeders, r.leechers, r.firstSeen, null, r.kind, files = r.nfiles)
                val list = remember(r.hash) { r.fileList }
                val badge = if (Prefs.safety) remember(r.hash) { Safety.badge(r.name, r.size, list.takeIf { it.isNotEmpty() }) } else 0
                HitRow(r.name, "${r.nfiles} file${if (r.nfiles == 1) "" else "s"}" + (if (r.kind.isNotBlank() && r.kind != "Other") " · ${r.kind}" else ""), r.size, r.seeders, r.leechers, r.firstSeen, "", Engine.has(r.hash), "seen",
                    english = r.english.takeIf { Prefs.translate }, badge = badge,
                    onClick = {
                        Ui.hit = hit; Ui.hitEnglish = r.english.takeIf { it.isNotBlank() }
                        SearchState.files = list.takeIf { it.isNotEmpty() && r.nfiles <= 40 }
                        nav.navigate("result")
                    },
                    onDownload = { if (badge == 2) confirm = hit to list else scope.launch { Actions.addHitAndSay(ctx, hit) } })
            }
        }
    }
    confirm?.let { (h, l) -> RiskyDialog(h, l.takeIf { it.isNotEmpty() }, { confirm = null }) { confirm = null; scope.launch { Actions.addHitAndSay(ctx, h) } } }
}
