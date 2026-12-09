package uk.jj.swarm

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import uk.jj.swarm.engine.Crawler
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.Notify
import uk.jj.swarm.play.PlayerActivity
import uk.jj.swarm.search.Hit
import uk.jj.swarm.search.Http
import uk.jj.swarm.search.Rss
import uk.jj.swarm.search.Safety
import uk.jj.swarm.search.Search
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Backup.applyPendingSettings(this)
        Notify.channels(this)
        AppLock.init()
        TvTransferPolicy.init(this)
        uk.jj.swarm.engine.Net.init(this)
        WireGuard.init(this)
        Workers.schedule(this)
        // Labels the DHT index with types for the filters (and translates it, when switched on), in the background.
        Translator.kickIndex(this)
    }
}

/** Small pieces of UI state shared between screens. */
object Ui {
    data class Message(val text: String, val opens: String?)
    val messages = kotlinx.coroutines.channels.Channel<Message>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    val tab = MutableStateFlow(0)                     // bottom tab: 0 Torrents, 1 Search, 2 DHT, 3 Video, 4 Music
    val focusHash = MutableStateFlow<String?>(null)
    val fileToAdd = MutableStateFlow<Uri?>(null)
    val openHash = MutableStateFlow<String?>(null)    // torrent to open from a notification
    val go = MutableStateFlow<String?>(null)          // screen to open ("back" goes back)
    @Volatile var helpTopic: String? = null           // help topic to open first, or null for the list
    @Volatile var browserUrl: String? = null          // page the browser should open next, instead of its start page
    @Volatile var hit: Hit? = null                    // search result being viewed
    @Volatile var hitEnglish: String? = null          // its English title, when it has been translated
    fun say(text: String, opens: String? = null) { messages.trySend(Message(text, opens)) }
}

object Actions {
    private val worker = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val deleteMutex = kotlinx.coroutines.sync.Mutex()

    fun deleteTransfers(hashes: List<String>, files: Boolean) {
        worker.launch {
            deleteMutex.lock()
            try {
                val targets = hashes.distinct().filter(Engine::has)
                if (targets.isEmpty()) return@launch
                val removed = targets.map { Engine.remove(it, files) }
                Ui.say(uk.jj.swarm.ui.deleteSummary(targets.size, files, removed))
            } catch (_: Exception) {
                Ui.say("Could not finish deleting the selected transfers. Check their storage.")
            } finally { deleteMutex.unlock() }
        }
    }

    fun <I> launchPicker(launcher: androidx.activity.result.ActivityResultLauncher<I>, input: I) {
        try {
            launcher.launch(input)
        } catch (_: android.content.ActivityNotFoundException) {
            Ui.say("A compatible file picker is unavailable on this device.")
        } catch (_: SecurityException) {
            Ui.say("This device blocked access to its file picker.")
        }
    }

    /** Adds whatever the user gave us: a magnet link, a bare info-hash, or a web address of a .torrent file. */
    suspend fun addAny(ctx: Context, input: String, source: String = "", promptStorage: Boolean = true): String = withContext(Dispatchers.IO) {
        val storage = if (promptStorage) TvTransferPolicy.awaitStorage(ctx)
            else TvTransferPolicy.chosen() && !TvTransferPolicy.volumeMissing(ctx)
        if (!storage) return@withContext "Choose or reconnect storage to add this torrent."
        val text = input.trim()
        Engine.start(ctx)
        waitReady()
        if (!Engine.ready.value) return@withContext "The torrent engine is still starting. Try again in a moment."
        val magnet = Magnet.extract(text)
        when {
            magnet != null -> queueMessage { Engine.addMagnet(magnet, source) }
            Magnet.isHash(text) -> queueMessage { Engine.addMagnet(Magnet.build(text.lowercase(), null), source) }
            text.startsWith("http://", true) || text.startsWith("https://", true) -> {
                val result = Http.resolveDownload(text)
                when {
                    result.problem != null -> result.problem
                    result.magnet != null -> queueMessage { Engine.addMagnet(result.magnet, source) }
                    result.bytes != null -> queueMessage { Engine.addTorrentBytes(result.bytes, source) }
                    else -> uk.jj.swarm.search.SiteReader.hashInUrl(text)?.let { hash ->
                        queueMessage { Engine.addMagnet(Magnet.build(hash, null), source) }
                    } ?: "No torrent found at that address."
                }
            }
            else -> "Paste a magnet link, an info-hash, or the address of a .torrent file."
        }
    }

    private fun queueMessage(add: () -> String?): String = synchronized(Engine) {
        if (add() != null) Engine.addedNote() else "Could not queue this torrent. Check its link, storage and transfer list."
    }

    suspend fun addUri(ctx: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        if (!TvTransferPolicy.awaitStorage(ctx)) return@withContext "Choose or reconnect storage to add this torrent."
        Engine.start(ctx); waitReady()
        try {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { readTorrent(it) } ?: return@withContext "Could not read that file."
            queueMessage { Engine.addTorrentBytes(bytes, "File") }
        } catch (_: TorrentTooLarge) { "That torrent file is larger than 8 MB." }
        catch (_: Exception) { "Could not read that file." }
    }

    internal const val MAX_TORRENT_BYTES = 8_388_608
    internal class TorrentTooLarge : java.io.IOException()

    internal fun readTorrent(stream: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val block = ByteArray(32_768)
        while (true) {
            val count = stream.read(block)
            if (count < 0) break
            if (out.size() + count > MAX_TORRENT_BYTES) throw TorrentTooLarge()
            out.write(block, 0, count)
        }
        return out.toByteArray()
    }

    /** Adds a result and says how it went, with a View button when it is in Torrents. */
    internal data class AddedHit(val message: String, val hash: String? = null)

    suspend fun addHitAndSay(ctx: Context, h: Hit, only: Set<String>? = null): String {
        val added = addResult(ctx, h, only)
        Ui.say(added.message, added.hash)
        return added.message
    }

    suspend fun addHit(ctx: Context, h: Hit, only: Set<String>? = null): String = addResult(ctx, h, only).message

    private suspend fun addResult(ctx: Context, h: Hit, only: Set<String>?, resolvePage: Boolean = true): AddedHit = withContext(Dispatchers.IO) {
        if (!TvTransferPolicy.awaitStorage(ctx)) return@withContext AddedHit("Choose or reconnect storage to add this torrent.")
        Engine.start(ctx); waitReady()
        if (!Engine.ready.value) return@withContext AddedHit("The torrent engine is still starting. Try again in a moment.")
        val explicitMagnet = h.magnet?.takeIf(Magnet::isLink)
        val hash = if (explicitMagnet != null) Magnet.hash(explicitMagnet)
            else h.hash?.takeIf(Magnet::isHash)?.trim()?.lowercase()
                ?: h.torrentUrl?.let { uk.jj.swarm.search.SiteReader.hashInUrl(it) }
        if (hash != null && Engine.accepted(hash)) { return@withContext AddedHit("Already in Torrents", hash) }
        if (h.torrentUrl != null) Ui.say("Getting the torrent file from ${h.source}…")
        val download = h.torrentUrl?.let(Http::resolveDownload)
        val magnet = explicitMagnet ?: hash?.let { Magnet.build(it, h.title) }
        val added = queueSourceResult(download, magnet,
            addBytes = { bytes ->
                synchronized(Engine) { Engine.addTorrentBytes(bytes, h.source, only = only)?.let { AddedHit(Engine.addedNote(), it) } }
            },
            addMagnet = { link ->
                synchronized(Engine) { Engine.addMagnet(link, h.source, only)?.let { AddedHit(Engine.addedNote(), it) } }
            })
        if (added != null) return@withContext added
        if (download?.problem != null) return@withContext AddedHit(download.problem)
        if (resolvePage && h.page != null && (h.pageOnly || h.torrentUrl != null)) {
            Ui.say("Looking for a torrent link on ${h.source}…")
            val full = runCatching {
                uk.jj.swarm.search.SiteProvider.resolve(ctx, h.copy(magnet = null, torrentUrl = null, hash = null))
            }.getOrNull()
            if (full != null && !full.pageOnly) {
                val next = if (full.torrentUrl == h.torrentUrl) full.copy(torrentUrl = null) else full
                if (next.torrentUrl != null || next.magnet != null || next.hash != null) {
                    val result = addResult(ctx, next.copy(magnet = magnet ?: next.magnet), only, resolvePage = false)
                    if (result.hash != null) return@withContext result
                }
            }
            Ui.browserUrl = h.page
            Ui.go.value = "browser"
            return@withContext AddedHit("Choose an available torrent link. For a button that needs JavaScript, use a browser covered by your VPN and share the link back.")
        }
        AddedHit("Could not get a download link from this source")
    }

    internal fun queueSourceResult(
        download: Http.Download?,
        sourceMagnet: String?,
        addBytes: (ByteArray) -> AddedHit?,
        addMagnet: (String) -> AddedHit?,
    ): AddedHit? {
        val expected = sourceMagnet?.let(Magnet::topics).orEmpty()
        val bytes = download?.bytes
        val descriptorTopics = if (bytes == null || expected.isEmpty()) emptySet() else runCatching {
            val descriptor = org.libtorrent4j.TorrentInfo.bdecode(bytes)
            Magnet.topics(Engine.descriptorMagnet(descriptor))
        }.getOrDefault(emptySet())
        val descriptorMatches = expected.isEmpty() || descriptorTopics.containsAll(expected)
        if (descriptorMatches) bytes?.let(addBytes)?.let { return it }
        val links = listOfNotNull(download?.magnet, sourceMagnet).distinct()
        for (link in links) {
            val offered = Magnet.topics(link)
            if (offered.isEmpty() || !offered.containsAll(expected)) continue
            val added = addMagnet(link) ?: continue
            return if (download == null) added else {
                val reason = if (descriptorTopics.isNotEmpty() && !descriptorMatches) "the torrent file did not match this result"
                    else "the torrent file was unavailable"
                added.copy(message = "${added.message.trimEnd('.')}. Used a magnet link because $reason.")
            }
        }
        return null
    }

    private suspend fun waitReady() { var n = 0; while (!Engine.ready.value && n++ < 100) delay(100) }

    fun copy(ctx: Context, text: String, label: String = "Copied") {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Swarm", text))
        Ui.say(label)
    }

    fun share(ctx: Context, text: String) {
        try { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
    }

    fun clipboardMagnet(ctx: Context): String? = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim()
        t?.takeIf { it.startsWith("magnet:", true) || Magnet.isHash(it) || (it.startsWith("http", true) && it.substringBefore('?').endsWith(".torrent", true)) }
    } catch (e: Exception) { null }

    /** Opens a downloaded file: built-in player for video, music player for audio, otherwise another app. */
    fun open(ctx: Context, file: File, hash: String? = null, index: Int = -1) {
        when {
            Safety.refuseOpen(file.name) && Prefs.safety -> Ui.say("Swarm TV won't open .${Kind.ext(file.name)} files. Program files from torrents are a common way to get malware.")
            Kind.isVideo(file.name) -> PlayerActivity.start(ctx, file, file.name, hash, index)
            !file.exists() -> Ui.say("This file has not downloaded yet")
            Kind.isAudio(file.name) -> uk.jj.swarm.play.Music.play(ctx, listOf(uk.jj.swarm.play.Track(file.nameWithoutExtension, "", "", file.absolutePath, 0)), 0)
            else -> openExternal(ctx, file)
        }
    }

    private fun fileUri(ctx: Context, file: File): Uri {
        require(file.isFile)
        return try {
            FileProvider.getUriForFile(ctx, BuildConfig.APPLICATION_ID + ".files", file)
        } catch (_: IllegalArgumentException) {
            RemovableFiles.uri(ctx, file)
        }
    }

    fun shareMagnets(ctx: Context, hashes: List<String>) {
        worker.launch {
            val links = hashes.mapNotNull(Engine::magnetOf)
            withContext(Dispatchers.Main) {
                if (links.isNotEmpty()) share(ctx, links.joinToString("\n\n"))
                if (links.size != hashes.size) Ui.say("Some torrent identities are unavailable. Reconnect their storage or restore the original metadata.")
            }
        }
    }

    fun shareFile(ctx: Context, file: File) = sendFile(ctx, file, Intent.ACTION_SEND, "Share")

    fun openExternal(ctx: Context, file: File) = sendFile(ctx, file, Intent.ACTION_VIEW, "Open with")

    private fun sendFile(ctx: Context, file: File, action: String, title: String) {
        try {
            val uri = fileUri(ctx, file)
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(Kind.ext(file.name))
                ?: "application/octet-stream"
            val intent = Intent(action).apply {
                if (action == Intent.ACTION_SEND) setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
                else setDataAndType(uri, mime)
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: android.content.ActivityNotFoundException) {
            Ui.say("No compatible app is available on this device.")
        } catch (_: Exception) {
            Ui.say("Could not access this file. Check that its storage is connected.")
        }
    }

    fun exportJson(ctx: Context): String = Backup.export(ctx)

    fun importJson(ctx: Context, json: String): String = Backup.restore(ctx, json)

}

object Workers {
    fun schedule(ctx: Context) {
        try {
            val wm = WorkManager.getInstance(ctx)
            wm.enqueueUniquePeriodicWork("watch", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WatchWorker>(1, TimeUnit.HOURS).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
            wm.enqueueUniquePeriodicWork("crawl", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<CrawlWorker>(15, TimeUnit.MINUTES).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresCharging(true).build()).build())
        } catch (e: Exception) { }
    }
}

/** Runs only while the phone is charging on Wi-Fi: lets the DHT index grow overnight. */
class CrawlWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (uk.jj.swarm.engine.VpnGuard.blocking() || (Prefs.crawlMode != 1 && Prefs.crawlMode != 3)) return Result.success()
        Engine.start(applicationContext)
        Crawler.want("worker", true)
        try { delay(9 * 60 * 1000L) } finally { Crawler.want("worker", false) }
        return Result.success()
    }
}

/** Hourly: re-runs saved searches and checks RSS feeds. */
class WatchWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    companion object { private val checks = kotlinx.coroutines.sync.Mutex() }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        checks.withLock { check() }
    }

    private suspend fun check(): Result {
        val ctx = applicationContext
        if (!Engine.networkAllowed()) return Result.success()
        val db = Db.get(ctx)
        try {
            for (w in db.watches()) {
                val search = Search.run(ctx, w.query) { _, _, _ -> }
                if (search.hold != null) break
                val matches = collectWatchMatches(db, w, search.hits)
                if (matches.count > 0) Notify.alert(ctx, 5000 + w.id.toInt(),
                    "${matches.count} new for ${w.query}", matches.titles.joinToString("\n"))
            }
            for (feed in db.feeds()) {
                if (feed.review) continue
                val fresh = recordFeedResponse(db, feed, Http.get(feed.url))
                if (feed.lastCheck > 0 && !feed.auto && fresh.isNotEmpty()) {
                    Notify.alert(ctx, 6000 + feed.id.toInt(), "${feed.name}: ${fresh.size} new",
                        fresh.take(5).joinToString("\n") { it.title })
                }
                if (!feed.auto || !TvTransferPolicy.chosen() || TvTransferPolicy.volumeMissing(ctx)) continue
                val added = ArrayList<String>()
                for (item in db.pendingRss(feed.id, 10)) {
                    if (!Engine.networkAllowed()) break
                    val result = Actions.addAny(ctx, item.link, feed.name, promptStorage = false)
                    when {
                        result == "That torrent is already in your list" -> db.completeRss(feed.id, item.link)
                        result.startsWith("Added") || result.endsWith("Added again.") -> {
                            db.completeRss(feed.id, item.link)
                            added += item.title
                        }
                        else -> db.retryRss(feed.id, item.link)
                    }
                }
                if (added.isNotEmpty()) Notify.alert(ctx, 6000 + feed.id.toInt(), "${feed.name}: ${added.size} new downloads", added.take(5).joinToString("\n"))
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { return Result.retry() }
        return Result.success()
    }
}

internal fun recordFeedResponse(db: Db, feed: RssRow, response: Http.Resp): List<Rss.Item> {
    val xml = response.body?.takeIf { response.code in 200..299 } ?: return emptyList()
    val items = Rss.checkedItems(xml, response.url) ?: return emptyList()
    return db.transaction {
        val fresh = items.filter { Rss.matches(feed.filter, it.title) }.distinctBy { it.link }
            .filter { !db.rssSeen("${feed.id}|${it.link}") }
        if (feed.lastCheck > 0 && feed.auto) fresh.forEach { db.enqueueRss(feed.id, it) }
        else fresh.forEach { db.rssMark("${feed.id}|${it.link}") }
        db.touchFeed(feed.id)
        fresh
    }
}

internal data class WatchMatches(val count: Int, val titles: List<String>)

/** Records eligible items across sources and Index revisions with a single persistent identity per watch. */
internal fun collectWatchMatches(db: Db, watch: WatchRow, sources: List<Hit>): WatchMatches = db.transaction {
    if (db.watches().none { it.id == watch.id }) return@transaction WatchMatches(0, emptyList())
    val filter = watch.filter
    var count = 0
    val titles = ArrayList<String>(5)
    fun record(hit: Hit) {
        val key = hit.hash?.takeIf(Magnet::isHash) ?: hit.magnet?.let(Magnet::hash) ?: hit.key
        if (db.rememberWatchHit(watch.id, key.lowercase(java.util.Locale.ROOT)) && watch.lastCheck > 0) {
            count++
            if (titles.size < 5) titles.add(hit.title)
        }
    }
    for (key in watch.seen.lineSequence().filter(String::isNotBlank)) {
        db.rememberWatchHit(watch.id, key.lowercase(java.util.Locale.ROOT))
    }
    for (hit in sources) {
        if (filter.matches(hit.title, null, Search.categoryOf(hit), hit.size, hit.seeders, hit.published,
                hit.note.startsWith("Web seeded"))) record(hit)
    }
    var through = watch.dhtCursor
    var changedThrough = watch.dhtChangeCursor
    if (watch.dht) {
        fun recordDht(row: DhtRow) {
            if (filter.matches(row.name, row.english, row.kind, row.size, row.seeders, row.firstSeen)) {
                record(Search.indexHit(row))
            }
        }
        through = db.dhtSnapshot().coerceAtLeast(watch.dhtCursor)
        changedThrough = db.dhtWatchChangeSnapshot().coerceAtLeast(watch.dhtChangeCursor)
        var cursor = db.dhtWatchStart(watch)
        while (cursor < through) {
            val page = db.dhtWatchPage(watch.query, cursor, through)
            if (page.isEmpty()) break
            page.forEach(::recordDht)
            cursor = page.last().id
        }
        var changeCursor = watch.dhtChangeCursor
        while (changeCursor < changedThrough) {
            val page = db.dhtWatchChangePage(watch.query, changeCursor, changedThrough)
            if (page.isEmpty()) break
            page.forEach { (_, row) -> recordDht(row) }
            changeCursor = page.last().first
        }
    }
    db.finishWatchCheck(watch.id, through, changedThrough)
    WatchMatches(count, titles)
}
