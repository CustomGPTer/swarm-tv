@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package uk.jj.swarm.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import sh.calvin.reorderable.ReorderableItem
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import uk.jj.swarm.Actions
import uk.jj.swarm.Fmt
import uk.jj.swarm.Prefs
import uk.jj.swarm.Ui
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.TItem
import uk.jj.swarm.engine.TState

@Composable
fun TorrentsScreen(nav: NavHostController, openMenu: () -> Unit, onFocusUnavailable: () -> Unit = {}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val all by Engine.torrents.collectAsState()
    val blocked by Engine.blocked.collectAsState()
    val ready by Engine.ready.collectAsState()
    val pendingDeletes by Engine.pendingDeletions.collectAsState()
    val totals by Engine.global.collectAsState()
    val reboot by uk.jj.swarm.TvTransferPolicy.rebootHold.collectAsState()
    var receive by remember { mutableStateOf(false) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val altState by Engine.altState.collectAsState()
    val prefTick by Prefs.tick.collectAsState()
    val altOn = remember(prefTick) { Prefs.altOn }   // "Hide" for this visit only
    var sub by rememberSaveable { mutableIntStateOf(0) }   // opens on All, so a torrent that finishes in seconds is still seen
    var filtering by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    var selecting by remember { mutableStateOf(false) }
    val selected = remember { mutableStateListOf<String>() }
    var addOpen by remember { mutableStateOf(false) }
    var deleteOpen by remember { mutableStateOf(false) }

    val downloading = all.filter { !it.completed }
    val complete = all.filter { it.completed }
    val shown = (when (sub) { 1 -> downloading; 2 -> complete; else -> all }).filter { filter.isBlank() || it.name.contains(filter.trim(), true) }

    val rememberedHash by Ui.focusHash.collectAsState()
    val restoreIndex = shown.indexOfFirst { it.hash == rememberedHash }
    if (ctx.isTelevision()) LaunchedEffect(restoreIndex, rememberedHash) {
        if (rememberedHash != null) {
            if (restoreIndex >= 0) listState.scrollToItem(restoreIndex)
            else {
                Ui.focusHash.value = null
                onFocusUnavailable()
            }
        }
    }
    BackHandler(enabled = selecting || filtering) { if (selecting) { selecting = false; selected.clear() } else { filtering = false; filter = "" } }

    Page(
        title = if (selecting) "${selected.size} Torrent${if (selected.size == 1) "" else "s"}" else "Transfers",
        nav = if (selecting) Icons.Filled.Close else Icons.Filled.Menu,
        onNav = { if (selecting) { selecting = false; selected.clear() } else openMenu() },
        actions = {
            if (selecting) {
                TextButton(onClick = { if (selected.size == shown.size) selected.clear() else { selected.clear(); selected.addAll(shown.map { it.hash }) } }) { Text(if (selected.size == shown.size && shown.isNotEmpty()) "Cancel All" else "Select All") }
            } else {
                // Swarm TV: one tap between the normal and the second speed limits
                if (altOn) IconButton(onClick = { Prefs.setB("altNow", !Prefs.altNow); Ui.say(if (Prefs.altNow) "Using the second speed limits" else if (Engine.altActive()) "Second limits stay on: it's inside their hours" else "Back to the normal speed limits") }) {
                    Icon(Icons.Filled.Speed, if (altState) "Second speed limits are on" else "Switch to the second speed limits", tint = if (altState) MaterialTheme.colorScheme.tertiary else LocalContentColor.current)
                }
                IconButton(onClick = { filtering = true }) { Icon(Icons.Filled.Search, "Filter torrents") }
                IconButton(onClick = { addOpen = true }) { Icon(Icons.Filled.AddLink, "Add torrent") }
                IconButton(onClick = { selecting = true }) { Icon(Icons.Filled.Checklist, "Select") }
            }
        },
        header = if (filtering && !selecting) ({ SearchHeader(filter, { filter = it }, "Filter your torrents", { filtering = false; filter = "" }, {}) }) else null,
    ) {
        VpnBanner(onSetup = { nav.navigate("vpn") })
        if (reboot) Banner("Your device restarted. Resume the active queue?", action = "Resume") { uk.jj.swarm.TvTransferPolicy.resumeAfterReboot() }
        if (pendingDeletes > 0) Banner(
            "File deletion pending for $pendingDeletes transfer${if (pendingDeletes == 1) "" else "s"}. Reconnect the original storage or check access.",
            MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer
        )
        if (blocked != null && blocked != Engine.VPN_HOLD && !reboot) Banner(blocked!!, MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TransferMetric("Download", Fmt.speed(totals.dl), Icons.Filled.ArrowDownward, Modifier.weight(1f))
            TransferMetric("Upload", Fmt.speed(totals.ul), Icons.Filled.ArrowUpward, Modifier.weight(1f))
            TransferMetric("Active", "${totals.downloading + totals.seeding}", Icons.Filled.Bolt, Modifier.weight(1f))
        }
        SubTabs(listOf("All", "Downloading", "Complete"), sub) { sub = it }

        Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(when (sub) { 1 -> "Downloading (${downloading.size})"; 2 -> "Complete (${complete.size})"; else -> "Torrents (${all.size})" }, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
            if (sub != 2 && downloading.isNotEmpty()) {
                val anyRunning = downloading.any { it.state != TState.PAUSED }
                TextButton(onClick = { if (anyRunning) Engine.pauseAll() else Engine.resumeAll() }) { Text(if (anyRunning) "Pause All" else "Resume All") }
            }
        }

        if (shown.isEmpty()) {
            if (!ready) Box(Modifier.fillMaxWidth().padding(top = 80.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(if (filter.isNotBlank()) "No matching transfers" else "Your transfer queue is empty", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                if (filter.isBlank()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { addOpen = true }, modifier = Modifier.tvFocus()) { Text("Add torrent") }
                    if (ctx.isTelevision()) OutlinedButton(onClick = { receive = true }, modifier = Modifier.tvFocus()) { Text("Send from phone") }
                }
            }
        } else if (sub == 1 && !selecting && filter.isBlank() && shown.size > 1 && !ctx.isTelevision()) {
            // Swarm TV: the Downloading list follows the queue, and the handle on the left drags a torrent up or down it.
            QueueList(shown, nav, Modifier.weight(1f)) { t -> if (t.state == TState.PAUSED) Engine.resume(t.hash) else Engine.pause(t.hash) }
        } else LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
            items(shown, key = { it.hash }) { t ->
                TorrentRow(t, selecting, t.hash in selected, restoreFocus = ctx.isTelevision() && t.hash == rememberedHash,
                    onFocusUnavailable = onFocusUnavailable,
                    onClick = {
                        if (selecting) { if (t.hash in selected) selected.remove(t.hash) else selected.add(t.hash) }
                        else {
                            if (ctx.isTelevision()) Ui.focusHash.value = t.hash
                            nav.navigate("detail/${t.hash}")
                        }
                    },
                    onLong = { if (!selecting) { selecting = true; selected.clear(); selected.add(t.hash) } },
                    onToggle = { if (t.state == TState.PAUSED || (t.completed && t.state == TState.COMPLETE)) Engine.resume(t.hash) else Engine.pause(t.hash) })
            }
        }

        if (selecting) Row(Modifier.fillMaxWidth().height(58.dp)) {
            Box(Modifier.weight(1f).fillMaxHeight().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)).tvFocus().clickable(enabled = selected.isNotEmpty()) {
                Actions.shareMagnets(ctx, selected.toList())
            }, contentAlignment = Alignment.Center) { Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Share, null, tint = Color.White); Spacer(Modifier.width(8.dp)); Text("Share", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp) } }
            Box(Modifier.weight(1f).fillMaxHeight().background(MaterialTheme.colorScheme.primary).tvFocus().clickable(enabled = selected.isNotEmpty()) { deleteOpen = true }, contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.onPrimary); Spacer(Modifier.width(8.dp)); Text("Delete", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp) }
            }
        }
    }

    if (receive) PhoneHandoffDialog({ receive = false }) { input -> receive = false; scope.launch { Ui.say(Actions.addAny(ctx, input, "Phone handoff")) } }
    if (addOpen) AddDialog(onDismiss = { addOpen = false }, onPhone = if (ctx.isTelevision()) ({ addOpen = false; receive = true }) else null) { input -> addOpen = false; scope.launch { Ui.say(Actions.addAny(ctx, input, "Added by hand")) } }
    if (deleteOpen) DeleteDialog(selected.size, onNo = { deleteOpen = false }) { files ->
        deleteOpen = false
        val list = selected.toList(); selected.clear(); selecting = false
        uk.jj.swarm.Actions.deleteTransfers(list, files)
    }
}

/** What to tell the user once a delete has finished: what went, or which files could not be deleted. */
fun deleteSummary(count: Int, withFiles: Boolean, res: List<Engine.Removed>): String {
    val t = if (count == 1) "the transfer" else "$count transfers"
    val messages = mutableListOf<String>()
    val refused = res.count { it.refused }
    val pending = res.count { it.pending }
    val retained = res.filter { !it.pending }.sumOf { it.left.size }
    val removed = res.sumOf { it.files }
    if (!withFiles && refused == 0) return "Removed $t. The downloaded files were kept."
    if (removed > 0) messages.add("Deleted $removed tracked file${if (removed == 1) "" else "s"}.")
    if (refused > 0 && withFiles) messages.add("Some files could not be verified and were kept. Review them before deleting again.")
    if (refused > 0 && !withFiles) messages.add("Could not verify that $refused transfer${if (refused == 1) " stopped" else "s stopped"}. The files were kept.")
    if (pending > 0) messages.add("File deletion is pending for $pending transfer${if (pending == 1) "" else "s"}. Reconnect the original storage or check access.")
    if (retained > 0) messages.add("$retained file${if (retained == 1) " was" else "s were"} kept because another transfer uses the path.")
    if (messages.isEmpty()) messages.add("Removed $t. No tracked files were found on the verified storage.")
    return messages.joinToString(" ")

}

@Composable
fun DeleteDialog(count: Int, onNo: () -> Unit, onYes: (Boolean) -> Unit) {
    var files by remember { mutableStateOf(false) }
    ChoiceDialog("Are you sure to delete $count torrent${if (count == 1) "" else "s"}?", "Think again", "Yes", onNo, { onYes(files) }) {
        Row(Modifier.fillMaxWidth().padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("And downloaded files", fontSize = 16.sp, modifier = Modifier.weight(1f))
            Switch(files, { files = it })
        }
        Text(if (files) "Removes tracked files from the original download location. Separate exports to Gallery are kept. Deletion waits if the original drive is unavailable." else "Only the torrent is removed. Downloaded files stay on this phone.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
    }
}

@Composable
fun AddDialog(onDismiss: () -> Unit, onPhone: (() -> Unit)? = null, onAdd: (String) -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    val clip = remember { Actions.clipboardMagnet(ctx) }
    val pick = rememberLauncherForActivityResult(remember { ActivityResultContracts.OpenDocument() }) { uri -> if (uri != null) { Ui.fileToAdd.value = uri; onDismiss() } }
    val scan = rememberLauncherForActivityResult(remember { ScanContract() }) { r -> r.contents?.let { onAdd(it) } }
    ChoiceDialog("Add Torrent", "Cancel", "Add", onDismiss, { if (text.isNotBlank()) onAdd(text) }) {
        Text("Paste a magnet link, an info-hash, or the address of a .torrent file", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
        OutlinedTextField(text, { text = it }, placeholder = { Text("magnet:?xt=… or https://…") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
        if (clip != null && text.isBlank()) AssistChip(onClick = { text = clip }, label = { Text("Paste from clipboard") }, leadingIcon = { Icon(Icons.Filled.ContentPaste, null, Modifier.size(18.dp)) }, modifier = Modifier.padding(top = 6.dp))
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { runCatching { pick.launch(arrayOf("*/*")) }.onFailure { Ui.say("This device has no file picker. Send a magnet link from your phone or paste it here.") } }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) { Icon(Icons.Filled.FolderOpen, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("File", maxLines = 1) }
            if (onPhone != null) OutlinedButton(onClick = onPhone, modifier = Modifier.weight(1f).tvFocus()) { Text("Send from phone") }
            else if (ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)) OutlinedButton(onClick = { scan.launch(ScanOptions().setOrientationLocked(true).setBeepEnabled(false).setPrompt("Point at a magnet QR code")) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) { Icon(Icons.Filled.QrCodeScanner, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Scan QR", maxLines = 1) }
        }
    }
}

@Composable
fun TorrentTile(completed: Boolean, size: Int = 62) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = if (completed) 0.85f else 0.6f)), contentAlignment = Alignment.Center) {
        Icon(if (completed) Icons.Filled.DownloadDone else Icons.Filled.Hive, null, tint = Color.White, modifier = Modifier.size((size * 0.5f).dp))
    }
}

fun stateLine(t: TItem): String = when (t.state) {
    TState.META -> "Finding details…" + if (t.peers > 0) " (${t.peers} peers)" else ""
    TState.CHECKING -> "Checking files…"
    TState.DOWNLOADING -> (if (t.eta >= 0) Fmt.eta(t.eta) else "∞") + "  (${Fmt.speed(t.dl.toLong())})"
    TState.SEEDING -> "Seeding  ↑ ${Fmt.speed(t.ul.toLong())}  ratio ${"%.2f".format(t.ratio)}"
    TState.COMPLETE -> "Complete"
    TState.PAUSED -> "Paused"
    TState.QUEUED -> "Queued"
    TState.ERROR -> "Error: ${t.error ?: "unknown"}"
}

@Composable
private fun TorrentRow(t: TItem, selecting: Boolean, selected: Boolean, onClick: () -> Unit, onLong: () -> Unit, onToggle: () -> Unit, restoreFocus: Boolean = false, onFocusUnavailable: () -> Unit = {}) {
    val focus = remember { FocusRequester() }
    var positioned by remember { mutableStateOf(false) }
    LaunchedEffect(restoreFocus, positioned) {
        if (restoreFocus && positioned) {
            androidx.compose.runtime.withFrameNanos { }
            val focused = runCatching { focus.requestFocus() }.getOrDefault(false)
            Ui.focusHash.value = null
            if (!focused) onFocusUnavailable()
        }
    }
    Row(Modifier.fillMaxWidth().focusRequester(focus).onGloballyPositioned { positioned = it.isAttached }.tvFocus().combinedClickable(onClick = onClick, onLongClick = onLong).padding(horizontal = 22.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        TorrentTile(t.completed)
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
            Text(t.name, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
            Text(if (t.hasMeta) (if (t.completed) Fmt.size(t.total) else "${Fmt.size(t.done)} / ${Fmt.size(t.total)}") else "Size not known yet", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp))
            Row(Modifier.padding(top = 2.dp)) {
                Text(stateLine(t), fontSize = 13.sp, color = if (t.state == TState.ERROR) MaterialTheme.colorScheme.error else if (t.state == TState.PAUSED) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (!t.completed) Text("${(t.progress * 100).toInt()}%", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!t.completed) LinearProgressIndicator(progress = { t.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(3.dp).clip(RoundedCornerShape(2.dp)), trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f), gapSize = 0.dp, drawStopIndicator = {})
        }
        if (selecting) Box(Modifier.size(30.dp).clip(CircleShape).background(if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) { if (selected) Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.surface, modifier = Modifier.size(20.dp)) }
        else Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer).tvFocus().clickable(onClick = onToggle), contentAlignment = Alignment.Center) {
            val paused = t.state == TState.PAUSED || t.state == TState.COMPLETE
            Icon(if (paused) (if (t.completed) Icons.Filled.Upload else Icons.Filled.ArrowDownward) else Icons.Filled.Pause, if (paused) "Resume" else "Pause", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
        }
    }
}

fun qrBitmap(text: String, size: Int = 640): Bitmap? = try { BarcodeEncoder().encodeBitmap(text, BarcodeFormat.QR_CODE, size, size) } catch (e: Exception) { null }

@Composable
fun QrDialog(text: String, onClose: () -> Unit) {
    val bmp = remember(text) { qrBitmap(text) }
    AlertDialog(onDismissRequest = onClose, confirmButton = { TextButton(onClick = onClose) { Text("Close") } }, title = { Text("Scan to add this torrent") }, text = {
        if (bmp != null) Image(bmp.asImageBitmap(), "QR code", Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp)).background(Color.White).padding(8.dp)) else Text("This link is too long for a QR code.")
    })
}

@Composable
private fun TransferMetric(label: String, value: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier) {
    val tv = LocalContext.current.isTelevision()
    Surface(modifier, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.padding(horizontal = 9.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.padding(start = 5.dp)) {
                Text(label, style = if (tv) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, fontWeight = FontWeight.SemiBold, fontSize = if (tv) 17.sp else 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Swarm TV: the Downloading list in queue order, with a drag handle on each row. */
@Composable
private fun QueueList(items: List<TItem>, nav: NavHostController, modifier: Modifier, onToggle: (TItem) -> Unit) {
    val byHash = items.associateBy { it.hash }
    var order by remember { mutableStateOf(items.map { it.hash }) }
    // queue order read off the main thread, and again when torrents arrive or finish (not while dragging)
    LaunchedEffect(items.map { it.hash }.toSet()) { val hs = items.map { it.hash }; order = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Engine.queueOrder(hs) } }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val reorder = sh.calvin.reorderable.rememberReorderableLazyListState(listState) { from, to ->
        // move by key, so a torrent that has just finished or been removed can't throw the positions out
        val list = order.filter { it in byHash }.toMutableList()
        val a = list.indexOf(from.key as String); val b = list.indexOf(to.key as String)
        if (a >= 0 && b >= 0) { list.add(b, list.removeAt(a)); order = list }
    }
    LazyColumn(modifier, state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
        items(order.filter { it in byHash }, key = { it }) { hash ->
            val t = byHash[hash] ?: return@items
            ReorderableItem(reorder, key = hash) { dragging ->
                Row(Modifier.background(if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {}, modifier = Modifier.draggableHandle(onDragStopped = { Engine.queueApply(order) })) {
                        Icon(Icons.Filled.DragHandle, "Drag to move in the queue", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box(Modifier.weight(1f)) {
                        TorrentRow(t, false, false, onClick = { nav.navigate("detail/${t.hash}") }, onLong = {}, onToggle = { onToggle(t) })
                    }
                }
            }
        }
    }
}
