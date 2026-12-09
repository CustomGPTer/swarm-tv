@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm.ui

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.swarm.Db
import uk.jj.swarm.Ui
import uk.jj.swarm.Fmt
import uk.jj.swarm.play.Music
import uk.jj.swarm.play.PlayerActivity
import uk.jj.swarm.play.Track
import java.io.File

/** A video inside a torrent that is still downloading. Tapping it plays it now, reading through the torrent. */
data class DlVideo(val hash: String, val index: Int, val name: String, val path: String, val size: Long, val done: Long)

private fun downloadingVideos(): List<DlVideo> = try {
    uk.jj.swarm.engine.Engine.torrents.value.filter { it.hasMeta && !it.completed }.mapNotNull { t ->
        val v = uk.jj.swarm.engine.Engine.files(t.hash).filter { uk.jj.swarm.Kind.isVideo(it.path) && it.priority > 0 }.maxByOrNull { it.size } ?: return@mapNotNull null
        if (v.done >= v.size) return@mapNotNull null
        val f = uk.jj.swarm.engine.Engine.filePath(t.hash, v.index) ?: return@mapNotNull null
        DlVideo(t.hash, v.index, f.name, f.absolutePath, v.size, v.done)
    }
} catch (t: Throwable) { emptyList() }

/** One of Swarm's own videos: from a torrent in the list, or left in a Swarm folder after its torrent was removed. */
data class SwVideo(val path: String, val name: String, val size: Long, val hash: String?, val index: Int, val torrent: String,
                   val private: Boolean, val isNew: Boolean, val modified: Long)

private fun musicPermission() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE

private fun musicGranted(ctx: Context) =
    ContextCompat.checkSelfPermission(ctx, musicPermission()) == PackageManager.PERMISSION_GRANTED

/** Finished files of the torrents in the list (and loose ones in Swarm's folders) that [want] picks out. */
private fun swarmFiles(ctx: Context, want: (String) -> Boolean): List<SwVideo> {
    val out = LinkedHashMap<String, SwVideo>()
    val db = Db.get(ctx)
    try {
        for (t in uk.jj.swarm.engine.Engine.torrents.value) {
            if (!t.hasMeta) continue
            for (f in uk.jj.swarm.engine.Engine.files(t.hash)) {
                if (!want(f.path) || f.priority == 0 || f.done < f.size) continue
                val file = uk.jj.swarm.engine.Engine.filePath(t.hash, f.index) ?: continue
                if (!file.isFile) continue
                out[file.absolutePath] = SwVideo(file.absolutePath, file.name, file.length(), t.hash, f.index, t.name, uk.jj.swarm.Store.isPrivate(ctx, file),
                    db.position(file.absolutePath) == 0L, file.lastModified())
            }
        }
        for (root in uk.jj.swarm.Store.roots(ctx)) {
            root.walkTopDown().maxDepth(6).filter { it.isFile && want(it.name) && it.absolutePath !in out }.forEach { file ->
                out[file.absolutePath] = SwVideo(file.absolutePath, file.name, file.length(), null, -1, "", uk.jj.swarm.Store.isPrivate(ctx, file),
                    db.position(file.absolutePath) == 0L, file.lastModified())
            }
        }
    } catch (e: Exception) { }
    return out.values.sortedByDescending { it.modified }
}

private val thumbs = android.util.LruCache<String, Bitmap>(80)

private fun loadTracks(ctx: Context, includeDevice: Boolean): List<Track> {
    val out = ArrayList<Track>()
    if (includeDevice) try {
        ctx.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media._ID),
            null, null, MediaStore.Audio.Media.DISPLAY_NAME + " COLLATE NOCASE ASC")?.use { c ->
            while (c.moveToNext()) {
                val uri = android.content.ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(6))
                val path = c.getString(3) ?: uri.toString()
                val artist = c.getString(1)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: "Unknown"
                out += Track(c.getString(5) ?: c.getString(0) ?: File(path).name, artist, c.getString(2)?.takeIf { it.isNotBlank() } ?: "", path, c.getLong(4), uri)
            }
        }
    } catch (e: Exception) { }
    // Private downloads are not in the phone's media list, so add Swarm's own audio files too.
    val have = out.map { it.path }.toHashSet()
    for (f in swarmFiles(ctx) { uk.jj.swarm.Kind.isAudio(it) }) if (f.path !in have) out += Track(File(f.path).nameWithoutExtension, "Unknown", f.torrent, f.path, 0)
    return out
}

@Composable
private fun Thumb(path: String) {
    var bmp by remember(path) { mutableStateOf(thumbs.get(path)) }
    LaunchedEffect(path) {
        if (bmp == null) bmp = withContext(Dispatchers.IO) {
            try { android.media.ThumbnailUtils.createVideoThumbnail(File(path), Size(240, 240), null).also { thumbs.put(path, it) } } catch (e: Exception) { null }
        }
    }
    Box(Modifier.size(62.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Filled.PlayCircle, null, tint = Color.White, modifier = Modifier.size(34.dp))
    }
}

@Composable
private fun mountedLibraryPaths(ctx: Context): List<String> {
    val paths by produceState(emptyList<String>(), ctx) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                uk.jj.swarm.Store.roots(ctx).filter { it.isDirectory }.map(File::getAbsolutePath)
            }
            kotlinx.coroutines.delay(2000)
        }
    }
    return paths
}

@Composable
fun VideoScreen(openMenu: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<SwVideo>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var filtering by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<SwVideo?>(null) }
    var moveConsent by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val confirmMove = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val pending = moveConsent
        moveConsent = arrayListOf()
        if (pending.size == 3) scope.launch {
            val original = File(pending[0])
            val copy = File(pending[1])
            val moved = withContext(Dispatchers.IO) {
                if (result.resultCode == android.app.Activity.RESULT_OK) {
                    if (pending[2] == "retry") uk.jj.swarm.Store.deleteGalleryVideo(ctx, original)
                    uk.jj.swarm.Store.completePrivateMove(ctx, original, copy)
                } else {
                    if (original.isFile) copy.delete()
                    false
                }
            }
            busy = null
            reload++
            Ui.say(if (moved) "Moved to private storage." else "Gallery deletion was not confirmed. Check both copies.")
        }
    }
    var galleryConsent by remember { mutableStateOf<Pair<File, Boolean>?>(null) }
    val deleteConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val pending = galleryConsent
        galleryConsent = null
        if (pending != null) scope.launch {
            val (file, retry) = pending
            val deleted = result.resultCode == android.app.Activity.RESULT_OK && withContext(Dispatchers.IO) {
                if (retry) uk.jj.swarm.Store.deleteGalleryVideo(ctx, file).deleted else !file.exists()
            }
            if (deleted) thumbs.remove(file.absolutePath)
            reload++
            Ui.say(if (deleted) "Gallery video deleted." else "The gallery copy was kept.")
        }
    }
    val libraryPaths = mountedLibraryPaths(ctx)
    val torrents by uk.jj.swarm.engine.Engine.torrents.collectAsState()
    val done = torrents.count { it.completed }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) PlayerActivity.startUri(ctx, uri) }
    LaunchedEffect(reload, done, libraryPaths) { items = withContext(Dispatchers.IO) { swarmFiles(ctx) { uk.jj.swarm.Kind.isVideo(it) } }; loaded = true }
    var dl by remember { mutableStateOf<List<DlVideo>>(emptyList()) }
    LaunchedEffect(Unit) { while (true) { dl = withContext(Dispatchers.IO) { downloadingVideos() }; kotlinx.coroutines.delay(3000) } }
    BackHandler(enabled = filtering) { filtering = false; filter = "" }
    val dlPaths = dl.map { it.path }.toSet()
    val match = { n: String -> filter.isBlank() || n.contains(filter.trim(), true) }
    val shownDl = if (tab == 0) dl.filter { match(it.name) } else emptyList()
    val mine = items.filter { it.path !in dlPaths && match(it.name) }
    val priv = mine.filter { it.private }; val gal = mine.filter { !it.private }
    val shown = if (tab == 0) priv else gal

    fun act(v: SwVideo, what: String, job: () -> Any?) {
        busy = v.path
        scope.launch {
            val ok = withContext(Dispatchers.IO) { try { job() != null } catch (e: Exception) { false } }
            busy = null; reload++
            Ui.say(if (ok) what else "That didn't work. Try again once the video has finished downloading.")
        }
    }

    Page("Video", Icons.Filled.Menu, openMenu, actions = {
        IconButton(onClick = { filtering = true }) { Icon(Icons.Filled.Search, "Filter videos") }
        IconButton(onClick = { uk.jj.swarm.Actions.launchPicker(pick, arrayOf("video/*")) }, modifier = Modifier.tvFocus()) { Icon(Icons.Filled.FolderOpen, "Open a video file") }
    }, header = if (filtering) ({ SearchHeader(filter, { filter = it }, "Filter your videos", { filtering = false; filter = "" }, {}) }) else null) {
        SubTabs(listOf("In Swarm TV (${priv.size})", "In Gallery (${gal.size})"), tab) { tab = it }
        when {
            loaded && shown.isEmpty() && shownDl.isEmpty() -> if (tab == 0) EmptyState("No videos kept in Swarm TV yet.", "Video downloads are kept here, private, out of your gallery. Use ⋮ on a video to add it to your gallery.")
                else EmptyState("No Swarm TV videos in your gallery.", "Use ⋮ on a video in Swarm TV, then Add to Gallery.")
            else -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = 6.dp, bottom = 16.dp)) {
                if (shownDl.isNotEmpty()) item(key = "dl-head") {
                    Text("Downloading now", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 22.dp, top = 8.dp, bottom = 4.dp))
                }
                items(shownDl, key = { "dl-" + it.hash + it.index }) { v ->
                    Row(Modifier.fillMaxWidth().tvFocus().clickable { PlayerActivity.start(ctx, File(v.path), v.name, v.hash, v.index) }.padding(horizontal = 22.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(62.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.PlayCircle, null, tint = Color.White, modifier = Modifier.size(34.dp))
                        }
                        Column(Modifier.weight(1f).padding(start = 14.dp)) {
                            Text(v.name, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
                            val pc = if (v.size > 0) (v.done * 100 / v.size).toInt() else 0
                            Text("Downloading $pc% · Tap to play now", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                            LinearProgressIndicator(progress = { if (v.size > 0) v.done.toFloat() / v.size else 0f }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(4.dp).clip(RoundedCornerShape(2.dp)), gapSize = 0.dp, drawStopIndicator = {})
                        }
                    }
                }
                if (shownDl.isNotEmpty() && shown.isNotEmpty()) item(key = "done-head") {
                    Text("Downloaded", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 22.dp, top = 12.dp, bottom = 4.dp))
                }
                items(shown, key = { it.path }) { v ->
                    var menu by remember { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().tvFocus().clickable { PlayerActivity.start(ctx, File(v.path), v.name); reload++ }.padding(start = 22.dp, end = 6.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            Thumb(v.path)
                            if (v.isNew) Box(Modifier.clip(RoundedCornerShape(topStart = 12.dp, bottomEnd = 8.dp)).background(Color(0xFFE5484D)).padding(horizontal = 5.dp, vertical = 1.dp)) { Text("NEW", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold) }
                        }
                        Column(Modifier.weight(1f).padding(start = 14.dp)) {
                            Text(v.name, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
                            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(if (v.private) Icons.Filled.Lock else Icons.Filled.PhotoLibrary, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("  " + Fmt.size(v.size) + (if (v.private) " · Private" else " · In your gallery"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (busy == v.path) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp).height(3.dp))
                        }
                        Box {
                            IconButton(onClick = { menu = true }, enabled = busy == null) { Icon(Icons.Filled.MoreVert, "Options for this video") }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem({ Text("Play") }, { menu = false; PlayerActivity.start(ctx, File(v.path), v.name) }, leadingIcon = { Icon(Icons.Filled.PlayArrow, null) })
                                if (v.private) DropdownMenuItem({ Text("Add to Gallery") }, {
                                    menu = false
                                    act(v, "Copied to your gallery in Movies/Swarm TV") {
                                        File(v.path).takeIf { uk.jj.swarm.Store.exportVideo(ctx, it) }
                                    }
                                }, leadingIcon = { Icon(Icons.Filled.PhotoLibrary, null) })
                                else DropdownMenuItem({ Text("Make private") }, {
                                    menu = false
                                    if (v.hash != null) {
                                        act(v, "Moved to private storage") { uk.jj.swarm.engine.Engine.toPrivate(v.hash, v.index) }
                                    } else scope.launch {
                                        val original = File(v.path)
                                        busy = v.path
                                        val copy = withContext(Dispatchers.IO) {
                                            val file = uk.jj.swarm.Store.freeName(uk.jj.swarm.Store.privateRoot(ctx), original.name)
                                            file.takeIf { uk.jj.swarm.Store.copyForPrivateMove(original, it) }
                                        }
                                        if (copy == null) {
                                            busy = null
                                            Ui.say("Could not copy the video into private storage.")
                                        } else {
                                            val deletion = withContext(Dispatchers.IO) { uk.jj.swarm.Store.deleteGalleryVideo(ctx, original) }
                                            val request = deletion.consent
                                            if (request != null) {
                                                moveConsent = arrayListOf(original.path, copy.path, if (deletion.retryAfterConsent) "retry" else "")
                                                try {
                                                    confirmMove.launch(androidx.activity.result.IntentSenderRequest.Builder(request).build())
                                                } catch (_: Exception) {
                                                    if (original.isFile) copy.delete()
                                                    moveConsent = arrayListOf()
                                                    busy = null
                                                    Ui.say("Android could not open the Gallery consent prompt.")
                                                }
                                            } else {
                                                val finished = withContext(Dispatchers.IO) {
                                                    if (deletion.deleted) uk.jj.swarm.Store.completePrivateMove(ctx, original, copy)
                                                    else { if (original.isFile) copy.delete(); false }
                                                }
                                                busy = null
                                                reload++
                                                Ui.say(if (finished) "Moved to private storage." else "Gallery deletion was not confirmed. Check both copies.")
                                            }
                                        }
                                    }
                                }, leadingIcon = { Icon(Icons.Filled.Lock, null) })
                                DropdownMenuItem({ Text("Open with") }, { menu = false; uk.jj.swarm.Actions.openExternal(ctx, File(v.path)) }, leadingIcon = { Icon(Icons.Filled.OpenInNew, null) })
                                DropdownMenuItem({ Text("Share") }, { menu = false; uk.jj.swarm.Actions.shareFile(ctx, File(v.path)) }, leadingIcon = { Icon(Icons.Filled.Share, null) })
                                DropdownMenuItem({ Text("Delete") }, { menu = false; deleting = v }, leadingIcon = { Icon(Icons.Filled.Delete, null) })
                            }
                        }
                    }
                }
            }
        }
    }
    deleting?.let { v ->
        val whole = v.hash != null && uk.jj.swarm.engine.Engine.files(v.hash).count { it.priority > 0 } <= 1
        ChoiceDialog("Delete this video?", "Cancel", "Delete", { deleting = null }, {
            deleting = null
            scope.launch {
                val file = File(v.path)
                if (v.hash == null && !v.private) {
                    val result = withContext(Dispatchers.IO) { uk.jj.swarm.Store.deleteGalleryVideo(ctx, file) }
                    val consent = result.consent
                    if (consent != null) {
                        galleryConsent = file to result.retryAfterConsent
                        uk.jj.swarm.Actions.launchPicker(deleteConsent, androidx.activity.result.IntentSenderRequest.Builder(consent).build())
                    } else {
                        if (result.deleted) thumbs.remove(v.path)
                        reload++
                        Ui.say(if (result.deleted) "Gallery video deleted." else "Delete this copy from your Gallery app.")
                    }
                } else {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            if (v.hash != null) {
                                val deletion = uk.jj.swarm.engine.Engine.deleteFile(v.hash, v.index)
                                when {
                                    deletion.pending -> "Video deletion is pending. Reconnect its storage or check access."
                                    deletion.refused -> "Video kept because its original file could not be verified."
                                    deletion.left.isNotEmpty() -> "The video was kept because another transfer uses it."
                                    else -> null
                                }
                            } else if (!uk.jj.swarm.TvTransferPolicy.removedPath(ctx, v.path) &&
                                uk.jj.swarm.Store.wipe(ctx, listOf(file)).isEmpty() && !file.exists()) null
                            else "Could not delete the video. Check that its storage is connected."
                        }.getOrElse { "Could not delete the video. Check that its storage is connected." }
                    }
                    if (result == null) thumbs.remove(v.path)
                    reload++
                    Ui.say(result ?: "Swarm TV copy deleted. Any Gallery export is kept separately.")
                }
            }
        }) {
            Text(v.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
            Text(when {
                whole -> "Removes the torrent and deletes its unshared files. Gallery exports stay there."
                v.hash != null -> "Stops selecting this video for the transfer. Other transfers that use the video keep their copy. Gallery exports stay there."
                v.private -> "Deletes the Swarm TV copy. Gallery exports stay there."
                else -> "Deletes this gallery copy. Any original held by Swarm TV stays in the app."
            }, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
private fun Disc(size: Int) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
        Icon(Icons.Filled.Album, null, tint = Color.White, modifier = Modifier.size((size * 0.62f).dp))
    }
}

@Composable
fun MusicScreen(openMenu: () -> Unit) {
    val ctx = LocalContext.current
    var includeDevice by remember { mutableStateOf(musicGranted(ctx)) }
    var tracks by remember { mutableStateOf<List<Track>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    var filtering by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    var group by remember { mutableStateOf<Pair<String, String>?>(null) }   // "artist" / "album" to its name
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        includeDevice = allowed
        if (!allowed) Ui.say("Device music access is off. You can still play Swarm TV downloads or open a file.")
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = runCatching {
                ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: "Selected audio"
            Music.play(ctx, listOf(Track(name, "", "", uri.toString(), 0, uri)), 0)
        }
    }
    val state by Music.state.collectAsState()
    val libraryPaths = mountedLibraryPaths(ctx)
    val transfers by uk.jj.swarm.engine.Engine.torrents.collectAsState()
    val completed = transfers.filter { it.completed }.map { it.hash }
    LaunchedEffect(includeDevice, completed, libraryPaths) {
        tracks = withContext(Dispatchers.IO) { loadTracks(ctx, includeDevice) }
        loaded = true
    }
    BackHandler(enabled = filtering || group != null) { if (group != null) group = null else { filtering = false; filter = "" } }
    val base = tracks.filter { filter.isBlank() || it.title.contains(filter.trim(), true) || it.artist.contains(filter.trim(), true) || it.album.contains(filter.trim(), true) }

    Page(group?.second?.ifBlank { "Unknown" } ?: "Music", if (group != null) Icons.Filled.Close else Icons.Filled.Menu, { if (group != null) group = null else openMenu() }, actions = {
        IconButton(onClick = { filtering = true }) { Icon(Icons.Filled.Search, "Filter music") }
        IconButton(onClick = { uk.jj.swarm.Actions.launchPicker(pick, arrayOf("audio/*")) }, modifier = Modifier.tvFocus()) { Icon(Icons.Filled.FolderOpen, "Open an audio file") }
    }, header = if (filtering && group == null) ({ SearchHeader(filter, { filter = it }, "Filter your music", { filtering = false; filter = "" }, {}) }) else null) {
        if (!includeDevice && group == null) {
            TextButton(onClick = { ask.launch(musicPermission()) }, modifier = Modifier.tvFocus().padding(horizontal = 14.dp)) {
                Text("Include device music")
            }
        }
        val g = group
        if (g != null) {
            val list = tracks.filter { if (g.first == "artist") it.artist == g.second else it.album == g.second }
            SongList(list, state.title, Modifier.weight(1f)) { i -> Music.play(ctx, list, i) }
            return@Page
        }
        SubTabs(listOf("Songs", "Artists", "Albums"), tab) { tab = it }
        if (loaded && base.isEmpty()) { EmptyState("No music here yet.", "Finished audio downloads appear in this tab."); return@Page }
        when (tab) {
            0 -> SongList(base, state.title, Modifier.weight(1f)) { i -> Music.play(ctx, base, i) }
            1 -> LazyColumn(Modifier.weight(1f)) {
                val artists = base.groupBy { it.artist }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
                items(artists.entries.toList(), key = { it.key }) { (name, list) ->
                    Row(Modifier.fillMaxWidth().tvFocus().clickable { group = "artist" to name }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(name, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val albums = list.map { it.album }.distinct().size
                            Text("$albums album${if (albums == 1) "" else "s"} · ${list.size} track${if (list.size == 1) "" else "s"}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                        }
                        Icon(Icons.Filled.ChevronRight, null)
                    }
                }
            }
            else -> {
                val albums = base.groupBy { it.album to it.artist }.entries.toList()
                LazyVerticalGrid(GridCells.Fixed(2), Modifier.weight(1f), contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(albums) { (k, list) ->
                        Column(Modifier.tvFocus().clickable { group = "album" to k.first }) {
                            BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(1f)) { uk.jj.swarm.Cover(list.firstOrNull()?.path, maxWidth, 14.dp) }
                            Text(k.first.ifBlank { "Unknown album" }, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
                            Text(k.second, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SongList(list: List<Track>, playingTitle: String, modifier: Modifier, onPlay: (Int) -> Unit) {
    LazyColumn(modifier, contentPadding = PaddingValues(top = 6.dp, bottom = 16.dp)) {
        itemsIndexed(list) { i, t ->
            Row(Modifier.fillMaxWidth().tvFocus().clickable { onPlay(i) }.padding(horizontal = 22.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                uk.jj.swarm.Cover(t.path, 52.dp)
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(t.title, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (t.title == playingTitle) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, fontWeight = if (t.title == playingTitle) FontWeight.Bold else FontWeight.Normal)
                    Text(listOf(t.artist, t.album).filter { it.isNotBlank() }.joinToString(" · "), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
                }
                if (t.duration > 0) Text(Fmt.time(t.duration), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
