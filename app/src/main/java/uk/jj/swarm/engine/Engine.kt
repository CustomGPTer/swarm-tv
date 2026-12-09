package uk.jj.swarm.engine

import android.content.Context
import android.util.AtomicFile
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.FileStorage
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.InfoHash
import org.libtorrent4j.StatsMetric
import org.libtorrent4j.alerts.SessionStatsAlert
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.ip_filter
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import uk.jj.swarm.Db
import uk.jj.swarm.Store
import uk.jj.swarm.deletionIdentity
import uk.jj.swarm.Kind
import uk.jj.swarm.Magnet
import uk.jj.swarm.Prefs
import uk.jj.swarm.TRow
import java.io.File
import java.util.Calendar
import uk.jj.swarm.Fmt
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class TState { META, CHECKING, DOWNLOADING, SEEDING, COMPLETE, PAUSED, QUEUED, ERROR }

data class TItem(
    val hash: String, val name: String, val state: TState, val progress: Float, val done: Long, val total: Long,
    val dl: Int, val ul: Int, val seeds: Int, val peers: Int, val eta: Long, val uploaded: Long, val ratio: Float,
    val added: Long, val savePath: String, val error: String?, val hasMeta: Boolean, val sequential: Boolean,
    val completed: Boolean, val swarmSeeds: Int, val swarmPeers: Int,
) {
    val active get() = state == TState.DOWNLOADING || state == TState.META || state == TState.CHECKING || state == TState.QUEUED
}

data class Global(val dl: Long = 0, val ul: Long = 0, val dhtNodes: Long = 0, val downloading: Int = 0, val seeding: Int = 0)
data class TFile(val index: Int, val path: String, val size: Long, val done: Long, val priority: Int)
data class PeerRow(val ip: String, val client: String, val dl: Int, val ul: Int, val progress: Float)
data class Meta(val name: String, val size: Long, val files: List<Pair<String, Long>>, val seeds: Int = -1, val peers: Int = -1)
data class StreamInfo(val hash: String, val fileIndex: Int, val file: File, val size: Long, val fileOffset: Long, val pieceLength: Int, val numPieces: Int) {
    val firstPiece: Int get() = (fileOffset / pieceLength).toInt()
    val lastPiece: Int get() = ((fileOffset + maxOf(size, 1) - 1) / pieceLength).toInt()
    /**
     * How many pieces to ask for ahead of the player: about 5 MB, whatever the piece size. Kept modest on purpose.
     * Urgent requests jump every queue, and asking one peer for too much at once can stall it.
     */
    val window: Int get() = ((5L * 1024 * 1024 + pieceLength - 1) / pieceLength).toInt().coerceIn(2, 12)
}

/**
 * Which pieces of a torrent have arrived, remembered on this side so the player does not have to ask the
 * engine on every read. Asking is a round trip to the engine's network thread, which is slow when it is busy.
 */
class PieceCache(val hash: String, private val numPieces: Int) {
    private val have = java.util.BitSet(numPieces)
    @Volatile private var handle: TorrentHandle? = null
    @Volatile private var lastRefresh = 0L

    private fun handle(): TorrentHandle? = handle?.takeIf { it.isValid } ?: Engine.find(hash)?.also { handle = it }

    /** One question to the engine brings back every piece that has arrived, so reading on needs no more questions. */
    private fun refresh() {
        val now = System.currentTimeMillis()
        if (now - lastRefresh < 250) return
        lastRefresh = now
        try {
            val bf = handle()?.status(TorrentHandle.QUERY_PIECES)?.pieces() ?: return
            val n = minOf(bf.size(), numPieces)
            synchronized(have) { for (i in 0 until n) if (!have.get(i) && bf.getBit(i)) have.set(i) }
        } catch (t: Throwable) { }
    }

    fun has(piece: Int): Boolean {
        if (synchronized(have) { have.get(piece) }) return true
        refresh()
        return synchronized(have) { have.get(piece) }
    }

    /**
     * Puts these pieces at the front of the ordinary queue. They are not made "urgent" (given a deadline):
     * an urgent piece jumps every queue at once, and on a fast connection that can swamp a peer until it
     * stops answering for a minute, which is what kept the player waiting.
     */
    fun want(from: Int, count: Int, last: Int) {
        try {
            val h = handle() ?: return
            for (p in from..minOf(last, from + count - 1)) {
                if (p < 0 || synchronized(have) { have.get(p) }) continue
                h.piecePriority(p, Priority.TOP_PRIORITY)
            }
        } catch (t: Throwable) { }
    }

    /** Last resort for one piece that still has not come after a long wait: let the engine ask a second peer for it. */
    fun urgent(piece: Int) { try { handle()?.setPieceDeadline(piece, 500) } catch (t: Throwable) { } }

    companion object {
        private val all = HashMap<String, PieceCache>()
        fun of(info: StreamInfo): PieceCache = synchronized(all) { all.getOrPut(info.hash) { PieceCache(info.hash, info.numPieces) } }
        fun forget(hash: String) { synchronized(all) { all.remove(hash) } }
    }
}

/** Swarm TV: whether the second speed limits apply right now. Kept outside [Engine] so it can be checked without the torrent library. */
object AltSpeed {
    fun active(hour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): Boolean {
        if (!Prefs.altOn) return false
        if (Prefs.altNow) return true
        if (!Prefs.altSched) return false
        val s = Prefs.altStart; val e = Prefs.altEnd
        return if (s == e) true else if (s < e) hour in s until e else (hour >= s || hour < e)
    }
}

object Power {
    @Volatile var charging = false
    @Volatile var level = 100
    fun refresh(ctx: Context) {
        try {
            val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
            val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
            val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (l >= 0 && s > 0) level = l * 100 / s
        } catch (e: Exception) { }
    }
}

/** The monthly mobile-data limit (Settings > Bandwidth). Counts what Swarm moves while on mobile data this calendar month. */
object DataCap {
    private val usage = MutableStateFlow(0L)
    val usedBytes: kotlinx.coroutines.flow.StateFlow<Long> = usage
    @Volatile private var monthKey = ""
    private fun month() = java.text.SimpleDateFormat("yyyyMM", java.util.Locale.UK).format(java.util.Date())

    @Synchronized private fun load() {
        val m = month()
        if (m == monthKey) return
        if (Prefs.getS("capMonth", "") != m) { Prefs.setQuiet("capMonth", m); Prefs.setLQuiet("capUsed", 0) }
        monthKey = m
        usage.value = Prefs.getL("capUsed", 0)
    }

    /** Bytes used on mobile data so far this month. */
    fun used(): Long { load(); return usage.value }
    @Synchronized fun add(bytes: Long) { load(); if (bytes > 0) usage.value += bytes }
    @Synchronized fun save() { Prefs.setLQuiet("capUsed", used()) }
    @Synchronized fun reset() { load(); usage.value = 0; save() }
    val limitBytes: Long get() = Prefs.dataCapMb.toLong() * 1024 * 1024
    fun reached(): Boolean = Prefs.dataCapMb > 0 && used() >= limitBytes
}

object Engine {
    private const val TAG = "Swarm TV"
    val sm = SessionManager(false)
    lateinit var app: Context
        private set
    private lateinit var db: Db
    private lateinit var resumeDir: File
    private val reg = ConcurrentHashMap<String, TRow>()
    private val nativeKeys = ConcurrentHashMap<String, String>()
    /** Files chosen before a download started (paths inside the torrent), applied once the torrent's file list is known. */
    private val pendingFiles = ConcurrentHashMap<String, Set<String>>()
    private val startedFlag = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val torrents = MutableStateFlow<List<TItem>>(emptyList())
    val global = MutableStateFlow(Global())
    val blocked = MutableStateFlow<String?>(null)
    val ready = MutableStateFlow(false)
    val pendingDeletions = MutableStateFlow(0)
    val events = MutableStateFlow<String?>(null)      // one-shot messages for the UI

    /** Last two minutes of total download / upload speed, newest last. */
    val speedHistory = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())
    private val perTorrentHistory = ConcurrentHashMap<String, ArrayDeque<Int>>()
    @Volatile private var completedThisSession = 0
    @Volatile private var hadWork = false
    @Volatile private var lastPrefsTick = -1
    @Volatile private var stopping = false
    @Volatile private var inTick = false
    /** Torrents being put back into the session after Swarm opened, until the session has each one. */
    private val restoreErrors = ConcurrentHashMap<String, String>()
    private val deferredRestore = ConcurrentHashMap.newKeySet<String>()
    private val heldStorage = ConcurrentHashMap.newKeySet<String>()
    private val restoring: MutableSet<String> = ConcurrentHashMap.newKeySet()

    val isStarted get() = startedFlag.get()

    fun start(ctx: Context) {
        if (!startedFlag.compareAndSet(false, true)) return
        app = ctx.applicationContext
        Prefs.init(app)
        db = Db.get(app)
        resumeDir = File(app.filesDir, "resume").apply { mkdirs() }
        History.init(app.filesDir)
        Net.init(app); Power.refresh(app)
        scope.launch(Dispatchers.IO) {
            try {
                val stateFile = File(app.filesDir, "session.state")
                val params = try { if (stateFile.exists()) SessionParams(stateFile.readBytes()) else SessionParams() } catch (e: Throwable) { SessionParams() }
                params.settings = settingsPack()
                try { params.setPosixDiskIO() } catch (e: Throwable) { }
                lastPayloadDown = 0
                lastPayloadUp = 0
                lastTransport = Net.transport
                sm.addListener(listener)
                sm.addListener(statsListener)
                sm.start(params)
                if (!networkAllowed()) sm.pause()
                lastPrefsTick = Prefs.tick.value
                restore()
                try { Blocklist.applyCached(app) } catch (e: Throwable) { Log.w(TAG, "blocklist", e) }
                ready.value = true
                loop()
            } catch (t: Throwable) {
                Log.e(TAG, "engine start failed", t)
                events.value = "Torrent engine failed to start: ${t.message}"
            }
        }
    }

    fun settingsPack(): SettingsPack {
        val sp = SettingsPack()
        val port = Prefs.port
        sp.setString(settings_pack.string_types.user_agent.swigValue(), "Swarm/" + uk.jj.swarm.BuildConfig.VERSION_NAME)
        val p = if (port in 1024..65535) port else 0
        val route = Net.current()
        val iface = route?.device ?: "lo"
        sp.listenInterfaces(if (route != null) "$iface:$p" else "127.0.0.1:$p")
        sp.setString(settings_pack.string_types.outgoing_interfaces.swigValue(), iface)
        // Swarm TV: optional SOCKS5 proxy for peers, trackers and names.
        if (Prefs.proxyOn && Prefs.proxyHost.isNotBlank() && Prefs.proxyPort in 1..65535) {
            val pw = Prefs.proxyUser.isNotBlank()
            sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), (if (pw) settings_pack.proxy_type_t.socks5_pw else settings_pack.proxy_type_t.socks5).swigValue())
            sp.setString(settings_pack.string_types.proxy_hostname.swigValue(), Prefs.proxyHost.trim())
            sp.setInteger(settings_pack.int_types.proxy_port.swigValue(), Prefs.proxyPort)
            sp.setString(settings_pack.string_types.proxy_username.swigValue(), Prefs.proxyUser.trim())
            sp.setString(settings_pack.string_types.proxy_password.swigValue(), Prefs.proxyPass)
            sp.setBoolean(settings_pack.bool_types.proxy_hostnames.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.proxy_peer_connections.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.proxy_tracker_connections.swigValue(), true)
        } else {
            sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), settings_pack.proxy_type_t.none.swigValue())
        }
        sp.setEnableDht(route != null && networkPolicyHold() == null)
        sp.setEnableLsd(false)
        sp.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
        sp.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
        val alt = altActive()
        altApplied = alt
        sp.downloadRateLimit((if (alt) Prefs.altDlKb else Prefs.dlLimitKb) * 1024)
        sp.uploadRateLimit((if (alt) Prefs.altUlKb else Prefs.ulLimitKb) * 1024)
        val lim = Prefs.activeLimit
        sp.activeDownloads(if (lim <= 0) -1 else lim)
        sp.activeSeeds(-1)
        sp.activeLimit(-1)
        sp.connectionsLimit(Prefs.maxConnections)
        sp.alertQueueSize(10000)
        // The DHT's own speed cap is 8 KB/s by default, which starves the crawler's look-ups. This is a ceiling, not a target.
        val dht = uk.jj.swarm.Dht.now
        sp.setInteger(settings_pack.int_types.dht_upload_rate_limit.swigValue(), dht.dhtKb * 1000)
        sp.setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), uk.jj.swarm.Dht.BOOTSTRAP)
        // A larger routing table (bigger buckets near this node) on the higher DHT steps: more nodes held, more of the DHT seen.
        sp.setBoolean(settings_pack.bool_types.dht_extended_routing_table.swigValue(), Prefs.dhtLevel >= 3)
        // Ask more nodes at once on each lookup on the higher steps. libtorrent's default is 5.
        sp.setInteger(settings_pack.int_types.dht_search_branching.swigValue(), if (Prefs.dhtLevel >= 3) 10 else 5)
        val mask = Alert.STATUS_NOTIFICATION.or_(Alert.ERROR_NOTIFICATION).or_(Alert.STORAGE_NOTIFICATION)
            .or_(Alert.DHT_NOTIFICATION).or_(Alert.DHT_OPERATION_NOTIFICATION)
        sp.setInteger(settings_pack.int_types.alert_mask.swigValue(), mask.to_int())
        val pol = when (Prefs.encryption) {
            0 -> settings_pack.enc_policy.pe_disabled
            2 -> settings_pack.enc_policy.pe_forced
            else -> settings_pack.enc_policy.pe_enabled
        }.swigValue()
        sp.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), pol)
        sp.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), pol)
        sp.setInteger(settings_pack.int_types.allowed_enc_level.swigValue(), settings_pack.enc_level.pe_both.swigValue())
        return sp
    }

    fun baseDir(): File = uk.jj.swarm.TvTransferPolicy.downloadRoot(app)

    fun usingFallbackDir(): Boolean = uk.jj.swarm.TvTransferPolicy.volumeMissing(app)

    private fun canWrite(dir: File): Boolean = try {
        dir.mkdirs()
        val t = File(dir, ".swarm-write-test"); t.writeText("x"); t.delete(); true
    } catch (e: Exception) { false }

    // ------------------------------------------------------------------ adding

    private fun handle(): SessionHandle = SessionHandle(sm.swig())

    fun find(hash: String): TorrentHandle? = try {
        val h = if (stopping && !sm.isRunning) null else sm.find(Sha1Hash.parseHex(nativeKeys[hash] ?: hash)); if (h != null && h.isValid) h else null
    } catch (e: Throwable) { null }

    fun has(hash: String) = reg.containsKey(hash)

    fun accepted(hash: String): Boolean = hash !in restoring && !restoreErrors.containsKey(hash) && find(hash) != null

    private fun knownHandle(hashes: InfoHash): TorrentHandle? =
        find(registryHash(hashes)) ?: find(hashes.best.toHex())

    private fun existingTransfer(hashes: InfoHash): String? {
        val known = knownHandle(hashes)?.let(::ours)
        return known?.takeIf(::accepted)
    }

    private fun clearPreview(hashes: InfoHash) {
        val existing = knownHandle(hashes) ?: return
        if (ours(existing) == null && previews.values.any { it.path == existing.savePath() }) sm.remove(existing)
    }

    private fun addAccepted(params: AddTorrentParams, row: TRow): String? {
        val hash = row.hash
        try {
            applyStorageHold(params, row)
            params.flags = params.flags.or_(TorrentFlags.DUPLICATE_IS_ERROR)
            restoring.add(hash)
            db.saveTorrent(row)
            reg[hash] = row
            val h = addNative(params)
            check(h.isValid) { "Native session did not accept the transfer" }
            nativeKeys[hash] = h.infoHash().toHex()
            restoreErrors.remove(hash)
            restoring.remove(hash)
        } catch (error: Exception) {
            restoring.remove(hash)
            reg.remove(hash, row)
            nativeKeys.remove(hash)
            pendingFiles.remove(hash)
            restoreErrors.remove(hash)
            db.deleteTorrent(hash)
            for (ext in listOf("magnet", "torrent", "only", "selection")) AtomicFile(File(resumeDir, "$hash.$ext")).delete()
            Log.w(TAG, "Transfer was not accepted", error)
            return null
        }
        hadWork = true
        TorrentService.sync(app, true)
        return hash
    }

    private fun addNative(params: AddTorrentParams): TorrentHandle {
        val error = org.libtorrent4j.ErrorCode(error_code())
        val result = handle().addTorrent(params, error)
        check(!error.isError && result.isValid) { error.message }
        return result
    }


    private fun choose(hash: String, only: Set<String>?) {
        if (only.isNullOrEmpty()) return
        pendingFiles[hash] = only
        saveAtomically(File(resumeDir, "$hash.only"), only.joinToString("\n").encodeToByteArray())
    }

    private fun selectionFile(hash: String) = AtomicFile(File(resumeDir, "$hash.selection"))

    private fun savedPriorities(hash: String, fs: org.libtorrent4j.FileStorage): Array<Priority>? {
        val record = selectionFile(hash)
        if (record.baseFile.exists()) {
            val values = org.json.JSONArray(record.readFully().decodeToString())
            require(values.length() == fs.numFiles())
            return Array(values.length()) { i ->
                if (fs.padFileAt(i)) Priority.IGNORE else Priority.fromSwig(values.getInt(i))
            }
        }
        val only = pendingFiles[hash] ?: return null
        return Array(fs.numFiles()) { i -> if (fs.filePath(i) in only) Priority.DEFAULT else Priority.IGNORE }
    }

    @Synchronized private fun applyChoice(hash: String, h: TorrentHandle) {
        if (!reg.containsKey(hash)) return
        val fs = h.torrentFile()?.files() ?: return
        try {
            val priorities = savedPriorities(hash, fs) ?: return
            h.prioritizeFiles(priorities)
            pendingFiles.remove(hash)
        } catch (t: Exception) { Log.w(TAG, "File selection", t) }
    }

    internal fun registryHash(hashes: InfoHash): String = (if (hashes.hasV1()) hashes.v1 else hashes.best).toHex()

    /** Adds a magnet link. Returns the info-hash, or null if the link is not valid. [only] limits it to those files. */
    @Synchronized fun addMagnet(uri: String, source: String = "", only: Set<String>? = null): String? {
        return try {
            val p = AddTorrentParams.parseMagnetUri(uri.trim())
            val hash = registryHash(p.infoHashes)
            addNote = null
            existingTransfer(p.infoHashes)?.let { duplicateNote(it); return it }
            if (reg.containsKey(hash) || db.hasDeletion(hash)) return null
            duplicateNote(hash)
            clearPreview(p.infoHashes)
            p.savePath = baseDir().absolutePath
            if (Prefs.addTrackers) p.trackers = (p.trackers + Prefs.trackerList()).distinct()
            if (Prefs.sequentialDefault) p.flags = p.flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val row = TRow(hash, p.name?.takeIf { it.isNotBlank() } ?: Magnet.name(uri) ?: "Fetching details…", System.currentTimeMillis(), false, false, false, false, false, source)
            row.savePath = p.savePath
            saveAtomically(File(resumeDir, "$hash.magnet"), uri.trim().encodeToByteArray())
            choose(hash, only)
            addAccepted(p, row)
        } catch (t: Throwable) { Log.w(TAG, "addMagnet", t); null }
    }

    @Synchronized fun addTorrentBytes(bytes: ByteArray, source: String = "", seedFrom: File? = null, only: Set<String>? = null): String? {
        return try {
            val p = paramsFromTorrent(bytes)
            val ti = requireNotNull(p.torrentInfo)
            val hash = ti.infoHash().toHex()
            addNote = null
            val identities = ti.infoHashes()
            existingTransfer(identities)?.let { duplicateNote(it); return it }
            if (reg.containsKey(hash) || db.hasDeletion(hash)) return null
            duplicateNote(hash)
            clearPreview(identities)
            var sorted = false
            if (seedFrom != null) { p.savePath = seedFrom.absolutePath; sorted = true }
            else if (Prefs.autoSort) { p.savePath = File(baseDir(), folderFor(ti)).apply { mkdirs() }.absolutePath; sorted = true }
            else { p.savePath = baseDir().absolutePath; sorted = true }
            if (Prefs.addTrackers && !ti.isPrivate) {
                val trackers = p.trackers
                val originalTiers = p.trackerTiers
                val tiers = trackers.indices.map { originalTiers.getOrElse(it) { 0 } }
                val extra = Prefs.trackerList().distinct().filterNot { it in trackers }
                p.trackers = trackers + extra
                p.trackerTiers = tiers + List(extra.size) { (tiers.maxOrNull() ?: -1) + 1 }
            }
            if (Prefs.sequentialDefault) p.flags = p.flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val row = TRow(hash, ti.name() ?: hash, System.currentTimeMillis(), false, false, seedFrom != null, sorted, false, source)
            row.savePath = p.savePath
            saveAtomically(File(resumeDir, "$hash.torrent"), bytes)
            choose(hash, only)
            savedPriorities(hash, ti.files())?.let(p::filePriorities)
            addAccepted(p, row)
        } catch (t: Throwable) { Log.w(TAG, "addTorrent", t); null }
    }

    private fun folderFor(ti: TorrentInfo): String {
        val fs = ti.files()
        var best = 0; var bestSize = -1L
        for (i in 0 until fs.numFiles()) { val s = fs.fileSize(i); if (s > bestSize) { bestSize = s; best = i } }
        val list = (0 until minOf(fs.numFiles(), 400)).filter { !fs.padFileAt(it) }.map { fs.filePath(it) to fs.fileSize(it) }
        return Kind.folder(ti.name() ?: "", if (fs.numFiles() > 0) fs.fileName(best) else "", list)
    }

    /** Turns a saved resume file back into something the session can load. */
    internal fun paramsFromResume(bytes: ByteArray): AddTorrentParams {
        val ec = error_code()
        val sp = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(bytes), ec)
        if (ec.value() != 0) throw IllegalStateException(ec.message())
        return AddTorrentParams(sp)
    }

    internal fun paramsFromTorrent(bytes: ByteArray): AddTorrentParams {
        val error = error_code()
        val params = org.libtorrent4j.swig.add_torrent_params.load_torrent_buffer(Vectors.bytes2byte_vector(bytes), error)
        check(error.value() == 0) { error.message() }
        return AddTorrentParams(params)
    }

    private fun saveAtomically(destination: File, data: ByteArray) {
        val file = AtomicFile(destination)
        val out = file.startWrite()
        try {
            out.write(data)
            file.finishWrite(out)
        } catch (error: Exception) {
            file.failWrite(out)
            throw error
        }
    }

    private fun storageHold(row: TRow): String? = uk.jj.swarm.TvTransferPolicy.hold(
        app, row.savePath, if (row.completed) 0 else Prefs.minFreeMb * 1024L * 1024L,
    )

    private fun applyStorageHold(params: AddTorrentParams, row: TRow) {
        if (row.userPaused || storageHold(row) != null) {
            params.flags = params.flags.or_(TorrentFlags.PAUSED).and_(TorrentFlags.AUTO_MANAGED.inv())
        }
    }

    private fun restore() {
        for (row in db.torrents()) reg[row.hash] = row
        for ((hash, idx, now) in db.movedFiles()) renamed.getOrPut(hash) { ConcurrentHashMap() }[idx] = now
        for (row in reg.values) {
            val selection = File(resumeDir, "${row.hash}.only")
            runCatching {
                if (selection.isFile) pendingFiles[row.hash] = selection.readLines().filter { it.isNotBlank() }.toSet()
            }
            restore(row)
        }
        retryPendingDeletes(notify = false)
        if (reg.values.any { !it.userPaused && !(it.completed && it.seedDone) }) {
            hadWork = true
            TorrentService.sync(app, true)
        }
    }

    @Synchronized private fun restore(row: TRow) {
        if (reg[row.hash] !== row) return
        val hash = row.hash
        try {
            val resume = AtomicFile(File(resumeDir, "$hash.resume"))
            val saved = runCatching { paramsFromResume(resume.readFully()) }.getOrNull()
            if (row.savePath.isBlank()) {
                row.savePath = saved?.savePath.orEmpty()
                if (row.savePath.isBlank()) {
                    restoreErrors[hash] = "Original download path unavailable. Remove this entry with files kept, then re-add it from its original folder."
                    return
                }
                db.saveTorrent(row)
            }
            if (uk.jj.swarm.TvTransferPolicy.removedPath(app, row.savePath)) {
                deferredRestore.add(hash)
                return
            }
            val torrent = File(resumeDir, "$hash.torrent")
            val magnet = File(resumeDir, "$hash.magnet")
            val params = saved ?: when {
                torrent.isFile -> paramsFromTorrent(torrent.readBytes())
                magnet.isFile -> AddTorrentParams.parseMagnetUri(magnet.readText())
                else -> error("Missing transfer metadata")
            }
            params.torrentInfo?.files()?.let { fs -> savedPriorities(hash, fs)?.let(params::filePriorities) }
            params.savePath = row.savePath
            applyStorageHold(params, row)
            deferredRestore.remove(hash)
            restoring.add(hash)
            clearPreview(params.infoHashes)
            params.flags = params.flags.or_(TorrentFlags.DUPLICATE_IS_ERROR)
            val h = addNative(params)
            check(h.isValid)
            nativeKeys[hash] = h.infoHash().toHex()
            restoring.remove(hash)
            restoreErrors.remove(hash)
        } catch (error: Exception) {
            deferredRestore.remove(hash)
            restoring.remove(hash)
            restoreErrors[hash] = "Saved transfer could not be opened. Remove the entry with files kept, then re-add it."
            Log.w(TAG, "Restore failed", error)
        }
    }

    // ------------------------------------------------------------------ alerts

    private val listener = object : AlertListener {
        override fun types(): IntArray? = null
        override fun alert(a: Alert<*>) { try { onAlert(a) } catch (t: Throwable) { Log.w(TAG, "alert", t) } }
    }

    private val statsListener = object : AlertListener {
        override fun types() = intArrayOf(AlertType.SESSION_STATS.swig())
        override fun alert(a: Alert<*>) {
            try {
                val sample = a as SessionStatsAlert
                recordPayload(sample.value(StatsMetric.NET_RECV_PAYLOAD_BYTES_COUNTER_INDEX),
                    sample.value(StatsMetric.NET_SENT_PAYLOAD_BYTES_COUNTER_INDEX), Net.transport)
            } catch (error: Exception) { Log.w(TAG, "Traffic totals", error) }
        }
    }

    private fun ours(h: TorrentHandle?): String? {
        if (h == null || !h.isValid) return null
        val hash = h.infoHash().toHex()
        val key = if (reg.containsKey(hash)) hash else {
            val hashes = InfoHash(h.swig().info_hashes())
            listOf(registryHash(hashes), hashes.best.toHex()).firstOrNull(reg::containsKey) ?: return null
        }
        if (key != hash) nativeKeys[key] = hash
        return key
    }

    private var lastPayloadDown = 0L
    private var lastPayloadUp = 0L
    private var lastTransport = Net.Transport.UNKNOWN

    @Synchronized internal fun recordPayload(down: Long, up: Long, transport: Net.Transport) {
        val downDelta = (down - lastPayloadDown).coerceAtLeast(0)
        val upDelta = (up - lastPayloadUp).coerceAtLeast(0)
        // An interval that crosses network types counts towards the cap if any part could be cellular.
        if (transport != Net.Transport.LOCAL || lastTransport != Net.Transport.LOCAL) {
            val wasReached = DataCap.reached()
            DataCap.add(downDelta + upDelta)
            if (!wasReached && DataCap.reached()) {
                DataCap.save()
                onTransportChanged()
            }
        }
        lastPayloadDown = down
        lastPayloadUp = up
        lastTransport = transport
        uk.jj.swarm.Stats.add(downDelta, upDelta)
    }

    private fun onAlert(a: Alert<*>) {
        when (a.type()) {
            AlertType.ADD_TORRENT -> {
                val al = a as AddTorrentAlert
                if (al.error().isError) {
                    val hash = registryHash(al.params().infoHashes)
                    restoring.remove(hash)
                    if (reg.containsKey(hash)) restoreErrors[hash] = "Could not open this torrent. Check its storage or re-add the transfer."
                    return
                }
                val h = al.handle()
                val hash = ours(h)
                if (hash != null) restoring.remove(hash)
                if (hash != null) {
                    restoreErrors.remove(hash)
                    if (h.torrentFile() != null) applyChoice(hash, h)
                    h.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
                }
            }
            AlertType.METADATA_RECEIVED -> {
                val h = (a as TorrentAlert<*>).handle(); val hash = ours(h) ?: return
                val row = reg[hash] ?: return
                h.torrentFile()?.name()?.let { n -> if (n.isNotBlank()) { row.name = n; db.saveTorrent(row) } }
                applyChoice(hash, h)
                h.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
            }
            AlertType.SAVE_RESUME_DATA -> {
                val al = a as SaveResumeDataAlert
                val hash = ours(al.handle()) ?: return
                saveAtomically(File(resumeDir, "$hash.resume"), AddTorrentParams.writeResumeDataBuf(al.params()))
            }
            AlertType.TORRENT_FINISHED, AlertType.TORRENT_PAUSED, AlertType.TORRENT_RESUMED, AlertType.STORAGE_MOVED, AlertType.TORRENT_CHECKED -> {
                val h = (a as TorrentAlert<*>).handle(); if (ours(h) != null) h.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
                if (a.type() == AlertType.STORAGE_MOVED) {
                    val row = ours(h)?.let(reg::get) ?: return
                    h.savePath()?.let { row.savePath = it; db.saveTorrent(row) }
                    scan(h)
                }
            }
            AlertType.DHT_ANNOUNCE, AlertType.DHT_GET_PEERS, AlertType.DHT_SAMPLE_INFOHASHES -> Crawler.onAlert(a)
            else -> {}
        }
    }

    // ------------------------------------------------------------------ main loop

    private suspend fun loop() {
        var n = 0
        while (!stopping) {
            inTick = true
            try { if (!stopping) tick(n) } catch (t: Throwable) { Log.w(TAG, "tick", t) } finally { inTick = false }
            delay(1000); n++
        }
    }

    // ---------------------------------------------------------------- Swarm TV extras

    @Volatile private var altApplied = false
    val altState = MutableStateFlow(false)

    /** True when the second speed limits are in use: switched on by hand, or inside their hours. */
    fun altActive(): Boolean = AltSpeed.active()

    /** Free space where downloads go, in bytes. */
    fun freeBytes(): Long = if (usingFallbackDir()) 0 else uk.jj.swarm.TvTransferPolicy.availableBytes(baseDir()) ?: 0

    /** Torrents downloaded before (info-hash, name, date), so adding one again can say so. */
    object History {
        private var file: File? = null
        private val map = HashMap<String, Pair<String, Long>>()
        @Synchronized fun init(dir: File) {
            if (file != null) return
            file = File(dir, "downloaded.txt")
            try { file!!.forEachLine { l -> val p = l.split('\t'); if (p.size >= 3) map[p[0]] = p[2] to (p[1].toLongOrNull() ?: 0) } } catch (e: Exception) { }
        }
        @Synchronized fun add(hash: String, name: String) {
            if (map.containsKey(hash)) return
            val t = System.currentTimeMillis(); map[hash] = name to t
            try { file?.appendText("$hash\t$t\t${name.replace('\t', ' ').replace('\n', ' ')}\n") } catch (e: Exception) { }
        }
        @Synchronized fun get(hash: String): Pair<String, Long>? = map[hash]
    }

    /** Says so when a torrent being added is already in the list, or was downloaded before. */
    private fun duplicateNote(hash: String): Boolean {
        if (reg.containsKey(hash)) { addNote = "That torrent is already in your list"; return true }
        History.get(hash)?.let { (name, t) -> addNote = "You downloaded \"$name\" before, on ${java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.UK).format(java.util.Date(t))}. Added again." }
        return false
    }
    @Volatile private var addNote: String? = null
    /** The message to show after adding a torrent: "Added to Torrents", or a note that it is a duplicate. */
    fun addedNote(): String = addNote?.also { addNote = null } ?: "Added to Torrents"

    /** Imports stable .torrent files from the granted watch folder and remembers completed imports. */
    private fun scanWatchFolder() {
        if (Prefs.watchOn && uk.jj.swarm.TvTransferPolicy.chosen() && !usingFallbackDir()) {
            uk.jj.swarm.WatchFolder.scan(app)
        }
    }

    private fun inWindow(): Boolean {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val s = Prefs.schedStart; val e = Prefs.schedEnd
        return if (s == e) true else if (s < e) h in s until e else (h >= s || h < e)
    }

    private fun gate() {
        var reason: String? = null
        val netBlock: Boolean
        VpnGuard.update(app)
        if (VpnGuard.blocking()) { reason = VPN_HOLD; netBlock = true }
        else if (networkPolicyHold() != null) { reason = networkPolicyHold(); netBlock = true }
        else {
            netBlock = false
            if (Prefs.batterySaver > 0 && !Power.charging && Power.level < Prefs.batterySaver) reason = "Battery saver: below ${Prefs.batterySaver}%"
            else if (Prefs.chargingOnly && !Power.charging) reason = "Waiting for charger"
            else if (Prefs.schedOn && !inWindow()) reason = "Outside scheduled hours (${Prefs.schedStart}:00–${Prefs.schedEnd}:00)"
        }
        if (reason != blocked.value) {
            blocked.value = reason
            if (reason != null) sm.pause() else sm.resume()
        }
        try {
            if (netBlock && sm.isDhtRunning) sm.stopDht()
            if (!netBlock && !sm.isDhtRunning) sm.startDht()
        } catch (t: Throwable) { }
    }

    const val VPN_HOLD = "VPN required to connect"

    fun onVpnLost() {
        if (!isStarted) return
        try {
            VpnGuard.update(app)
            if (sm.isRunning) {
                val mustPause = !networkAllowed()
                if (mustPause) {
                    sm.pause()
                    if (sm.isDhtRunning) sm.stopDht()
                    blocked.value = if (VpnGuard.blocking()) VPN_HOLD else networkPolicyHold()
                }
                sm.applySettings(settingsPack())
            }
        } catch (e: Exception) { Log.w(TAG, "VPN route changed", e) }
    }

    private fun networkPolicyHold(): String? = when {
        uk.jj.swarm.TvTransferPolicy.rebootHold.value -> "Confirm before resuming after restart"
        Prefs.wifiOnly && Net.transport != Net.Transport.LOCAL -> "Waiting for confirmed Wi-Fi or Ethernet"
        Net.transport != Net.Transport.LOCAL && DataCap.reached() -> "Mobile data limit reached for this month"
        else -> null
    }

    internal fun onTransportChanged() {
        if (!isStarted || !sm.isRunning) return
        val hold = networkPolicyHold() ?: return
        sm.pause()
        if (sm.isDhtRunning) sm.stopDht()
        blocked.value = hold
    }

    fun networkAllowed(): Boolean = !VpnGuard.blocking() && networkPolicyHold() == null


    private fun tick(n: Int) {
        if (!sm.isRunning) return
        val t0 = System.currentTimeMillis(); var t1 = t0; var t2 = t0; var t3 = t0
        if (n % 10 == 0) { Net.refresh(); Power.refresh(app) }
        val pt = Prefs.tick.value
        if (pt != lastPrefsTick || (n % 20 == 0 && altActive() != altApplied)) { lastPrefsTick = pt; try { sm.applySettings(settingsPack()) } catch (t: Throwable) { Log.w(TAG, "apply", t) } }
        altState.value = altApplied
        if (n % 10 == 0 && uk.jj.swarm.TvTransferPolicy.chosen() && !usingFallbackDir()) {
            for (magnet in db.pendingBackups(20)) {
                if (addMagnet(magnet, "Backup") != null) db.completeBackup(magnet)
            }
        }
        if (n % 30 == 5) {
            retryPendingDeletes()
            scanWatchFolder()
        }
        gate()
        t1 = System.currentTimeMillis()

        val out = ArrayList<TItem>(reg.size)
        var downloading = 0; var seeding = 0
        val seedBlocked = Prefs.seedWifiOnly && Net.transport != Net.Transport.LOCAL
        for (row in reg.values) {
            if (row.hash in deferredRestore && !uk.jj.swarm.TvTransferPolicy.removedPath(app, row.savePath)) restore(row)
            val h = find(row.hash)
            if (h == null) {
                val hold = restoreErrors[row.hash] ?: if (row.hash in deferredRestore) "Reconnect this torrent’s storage" else null
                val state = if (hold == null) TState.CHECKING else TState.ERROR
                out += TItem(row.hash, row.name, state, 0f, 0, 0, 0, 0, 0, 0, -1, 0, 0f, row.added,
                    row.savePath, hold, false, false, row.completed, 0, 0)
                continue
            }
            val storage = storageHold(row)
            if (storage != null) heldStorage.add(row.hash)
            else if (heldStorage.remove(row.hash)) runCatching { h.swig().clear_error() }
            val st = h.status()
            val flags = st.flags()
            val paused = flags.and_(TorrentFlags.PAUSED).non_zero()
            val auto = flags.and_(TorrentFlags.AUTO_MANAGED).non_zero()
            val seq = flags.and_(TorrentFlags.SEQUENTIAL_DOWNLOAD).non_zero()
            val hasMeta = st.hasMetadata()
            val total = st.totalWanted(); val done = st.totalWantedDone()
            val ls = st.state()
            val finished = hasMeta && total > 0 && (ls == TorrentStatus.State.FINISHED || ls == TorrentStatus.State.SEEDING) && done >= total

            if (hasMeta && !row.sorted && storage == null) sortNow(row, h)
            if (hasMeta && (row.name.isBlank() || row.name == "Fetching details…")) { st.name()?.takeIf { it.isNotBlank() }?.let { row.name = it; db.saveTorrent(row) } }

            if (finished && !row.completed) {
                row.completed = true
                if (Prefs.seedMode == 0 && !row.forceSeed) row.seedDone = true
                db.saveTorrent(row)
                completedThisSession++
                History.add(row.hash, row.name)
                scan(h)
                Notify.completed(app, row.name, row.hash)
            }
            if (!finished && row.completed && hasMeta && ls == TorrentStatus.State.DOWNLOADING) { row.completed = false; row.seedDone = false; db.saveTorrent(row) }
            val uploaded = st.allTimeUpload()
            val ratio = if (done > 0) uploaded.toFloat() / done else 0f
            if (row.completed && !row.seedDone && !row.forceSeed && Prefs.seedMode == 1 && ratio >= Prefs.seedRatio) { row.seedDone = true; db.saveTorrent(row) }
            if (row.completed && !row.seedDone && !row.forceSeed && Prefs.seedMode == 0) { row.seedDone = true; db.saveTorrent(row) }
            // Settings > Seeding > Stop seeding after: a time limit on top of the ratio (or instead of Keep seeding).
            if (row.completed && !row.seedDone && !row.forceSeed && Prefs.seedHours > 0 && Prefs.seedMode != 0) {
                val secs = try { st.seedingDuration() } catch (t: Throwable) { 0L }
                if (secs >= Prefs.seedHours * 3600L) { row.seedDone = true; db.saveTorrent(row) }
            }

            val wantRun = storage == null && !row.userPaused && !(row.completed && (row.seedDone || seedBlocked))
            try {
                // A torrent being watched runs whatever the queue says, so the player is never left waiting for a turn.
                if (!wantRun) {
                    if (auto) h.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    if (!paused) h.pause()
                } else if (playing.containsKey(row.hash) && !row.completed) {
                    if (auto) h.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    if (paused) h.resume()
                } else if (paused && !auto) h.setFlags(TorrentFlags.AUTO_MANAGED)
            } catch (t: Throwable) { }

            val err = st.errorCode()
            val state = when {
                storage != null -> if (row.userPaused) TState.PAUSED else TState.ERROR
                err != null && err.isError -> TState.ERROR
                row.userPaused -> TState.PAUSED
                row.completed && (row.seedDone || seedBlocked) -> TState.COMPLETE
                !hasMeta -> TState.META
                paused && auto -> if (row.completed) TState.COMPLETE else TState.QUEUED
                paused -> if (row.completed) TState.COMPLETE else TState.PAUSED
                ls == TorrentStatus.State.CHECKING_FILES || ls == TorrentStatus.State.CHECKING_RESUME_DATA -> TState.CHECKING
                ls == TorrentStatus.State.DOWNLOADING_METADATA -> TState.META
                ls == TorrentStatus.State.SEEDING || ls == TorrentStatus.State.FINISHED -> TState.SEEDING
                else -> TState.DOWNLOADING
            }
            val dl = st.downloadPayloadRate(); val ul = st.uploadPayloadRate()
            val eta = if (!finished && dl > 0 && total > done) (total - done) / dl else -1
            if (state == TState.DOWNLOADING || state == TState.META || state == TState.CHECKING) downloading++
            if (state == TState.SEEDING) seeding++
            val hist = perTorrentHistory.getOrPut(row.hash) { ArrayDeque() }
            hist.addLast(dl); while (hist.size > 60) hist.removeFirst()
            out += TItem(row.hash, row.name.ifBlank { st.name() ?: row.hash }, state, if (total > 0) done.toFloat() / total else 0f, done, total,
                dl, ul, st.numSeeds(), st.numPeers(), eta, uploaded, ratio, row.added, h.savePath() ?: "", storage ?: err?.takeIf { it.isError }?.message,
                hasMeta, seq, row.completed, st.numComplete(), st.numIncomplete())
        }
        out.sortByDescending { it.added }
        t2 = System.currentTimeMillis()
        torrents.value = out
        val g = Global(sm.downloadRate(), sm.uploadRate(), sm.dhtNodes(), downloading, seeding)
        sm.postSessionStats()
        if (n % 5 == 4) DataCap.save()
        global.value = g
        speedHistory.value = (speedHistory.value + (g.dl to g.ul)).takeLast(120)

        if (n % 30 == 29) for (row in reg.values) { val h = find(row.hash) ?: continue; try { if (h.needSaveResumeData()) h.saveResumeData(TorrentHandle.SAVE_INFO_DICT) } catch (t: Throwable) { } }
        if (n % 300 == 299) saveState()

        // Swarm TV: take finished, done-seeding torrents off the list (files kept), if switched on.
        if (Prefs.autoRemove) for (r in reg.values.filter { it.completed && it.seedDone && !playing.containsKey(it.hash) }) { try { remove(r.hash, false) } catch (t: Throwable) { } }
        val need = reg.values.any { !it.userPaused && !(it.completed && it.seedDone) }
        if (need) hadWork = true
        TorrentService.sync(app, need || Crawler.running.value)
        Notify.progress(app, g, blocked.value, need)
        if (n % 5 == 0) SwarmWidget.refresh(app)

        t3 = System.currentTimeMillis()
        if (t3 - t0 > 700) Log.w(TAG, "slow tick: gate ${t1 - t0} ms, torrents ${t2 - t1} ms, rest ${t3 - t2} ms")
        if (Prefs.autoShutdown && hadWork && completedThisSession > 0 && out.none { !it.completed && it.state != TState.PAUSED && it.state != TState.ERROR }) {
            shutdown()
        }
    }

    private fun sortNow(row: TRow, h: TorrentHandle) {
        try {
            row.sorted = true
            if (Prefs.autoSort) {
                val ti = h.torrentFile()
                if (ti != null) {
                    val target = File(row.savePath, folderFor(ti)).apply { mkdirs() }
                    if (File(h.savePath()).absolutePath != target.absolutePath) h.moveStorage(target.absolutePath)
                }
            }
            db.saveTorrent(row)
        } catch (t: Throwable) { Log.w(TAG, "sort", t) }
    }

    /** Lists finished files in the phone's media list, unless they are private (the gallery never sees those). */
    private fun scan(h: TorrentHandle) {
        try {
            val ti = h.torrentFile() ?: return
            val fs = ti.files()
            val paths = (0 until fs.numFiles()).map { abs(h, fs, it) }.filter { !uk.jj.swarm.Store.isPrivate(app, it) }.map { it.absolutePath }.toTypedArray()
            if (paths.isNotEmpty()) MediaScannerConnection.scanFile(app, paths, null, null)
        } catch (t: Throwable) { }
    }

    /**
     * Files moved out of their torrent's folder (added to the gallery, or made private while the rest stays public):
     * info-hash to file index to where it is now. libtorrent knows too, but the file list it hands back keeps the
     * original names, so Swarm keeps its own note (saved in the database, so it survives a restart).
     */
    private val renamed = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()

    /** Where a torrent's file is on the phone. */
    private fun abs(h: TorrentHandle, fs: FileStorage, i: Int): File {
        val hash = try { ours(h) } catch (t: Throwable) { null }
        hash?.let { renamed[it]?.get(i) }?.let { return File(it) }
        val p = fs.filePath(i)
        return if (p.startsWith("/")) File(p) else File(h.savePath(), p)
    }

    /** Every file of a torrent, wherever each one is now (including files added to the gallery). */
    fun allFiles(hash: String): List<File> {
        val h = find(hash) ?: return emptyList()
        val ti = try { h.torrentFile() } catch (t: Throwable) { null } ?: return emptyList()
        val fs = ti.files()
        return (0 until fs.numFiles()).filter { !fs.padFileAt(it) }.map { abs(h, fs, it) }
    }

    /** The torrent and file index a path belongs to, if any torrent in the list has it. */
    fun locate(path: String): Pair<String, Int>? {
        val want = try { File(path).canonicalPath } catch (e: Exception) { path }
        for (row in reg.values) {
            val h = find(row.hash) ?: continue
            val ti = try { h.torrentFile() } catch (t: Throwable) { null } ?: continue
            val fs = ti.files()
            for (i in 0 until fs.numFiles()) {
                val f = abs(h, fs, i)
                if ((try { f.canonicalPath } catch (e: Exception) { f.absolutePath }) == want) return row.hash to i
            }
        }
        return null
    }

    /**
     * Waits for a file to finish moving (libtorrent moves files in the background), and for the torrent to have
     * noted its new place.
     */
    private fun waitMoved(from: File, to: File, secs: Int): Boolean {
        var waited = 0
        while (waited < secs * 10) { if (to.exists() && !from.exists()) return true; Thread.sleep(100); waited++ }
        return to.exists() && !from.exists()
    }

    /**
     * Adds one file of a torrent to the phone's gallery (Movies/Swarm, Music/Swarm or Pictures/Swarm).
     * The torrent keeps track of it there, so it carries on seeding. Returns the new place, or null.
     */
    fun toGallery(hash: String, index: Int): File? {
        val h = find(hash) ?: return null
        val ti = h.torrentFile() ?: return null
        val fs = ti.files()
        val from = abs(h, fs, index)
        if (!from.exists()) return null
        val dir = uk.jj.swarm.Store.galleryDir(from.name).apply { mkdirs() }
        val to = uk.jj.swarm.Store.freeName(dir, from.name)
        h.renameFile(index, to.absolutePath)
        if (!waitMoved(from, to, 600)) return null
        renamed.getOrPut(hash) { ConcurrentHashMap() }[index] = to.absolutePath
        db.setMoved(hash, index, fs.filePath(index), to.absolutePath)
        db.movePath(from.absolutePath, to.absolutePath)
        MediaScannerConnection.scanFile(app, arrayOf(to.absolutePath), null, null)
        uk.jj.swarm.Store.pruneEmpty(app, from.parentFile)
        return to
    }

    /** Takes a file out of the gallery into Swarm's private storage (back where it was, when it came from there). */
    fun toPrivate(hash: String, index: Int): File? {
        val h = find(hash) ?: return null
        val ti = h.torrentFile() ?: return null
        val fs = ti.files()
        val from = abs(h, fs, index)
        if (!from.exists()) return null
        val back = fs.filePath(index).takeIf { !it.startsWith("/") } ?: from.name
        val savePrivate = uk.jj.swarm.Store.isPrivate(app, File(h.savePath()))
        // A torrent saved in a public folder keeps its other files there; this one alone moves into private storage.
        val dest = if (savePrivate) File(h.savePath(), back) else uk.jj.swarm.Store.freeName(File(baseDirPrivate(), back).parentFile!!.apply { mkdirs() }, File(back).name)
        h.renameFile(index, if (savePrivate) back else dest.absolutePath)
        if (!waitMoved(from, dest, 600)) return null
        if (savePrivate) { renamed[hash]?.remove(index); db.forgetOrigin(hash, index) }
        else { renamed.getOrPut(hash) { ConcurrentHashMap() }[index] = dest.absolutePath; db.setMoved(hash, index, back, dest.absolutePath) }
        db.movePath(from.absolutePath, dest.absolutePath)
        uk.jj.swarm.Store.unindex(app, listOf(from.absolutePath))
        uk.jj.swarm.Store.pruneEmpty(app, from.parentFile)
        return dest
    }

    /** Schedules deletion from the tracked location and retains payloads used by other transfers. */
    @Synchronized fun deleteFile(hash: String, index: Int): Removed {
        val h = find(hash) ?: return Removed(0, emptyList(), refused = true)
        val ti = h.torrentFile() ?: return Removed(0, emptyList(), refused = true)
        val fs = ti.files()
        if (index !in 0 until fs.numFiles() || fs.padFileAt(index)) return Removed(0, emptyList(), refused = true)
        val target = runCatching {
            val root = File(h.savePath()).canonicalFile
            require(File(h.savePath()).isAbsolute)
            val file = trackedPath(hash, root, fs, index)
            Db.FileDeletion(hash, root.path, file.path, index, deletionIdentity(file))
        }.getOrNull() ?: return Removed(0, emptyList(), refused = true)
        val priorities = runCatching { savedPriorities(hash, fs) ?: h.filePriorities() }
            .getOrNull() ?: return Removed(0, emptyList(), refused = true)
        val others = (0 until fs.numFiles()).any {
            it != index && !fs.padFileAt(it) && priorities.getOrElse(it) { Priority.DEFAULT } != Priority.IGNORE
        }
        if (!others) return remove(hash, true)
        val pending = db.pendingDeletes(hash).firstOrNull { it.path == target.path }
        val entry = pending ?: target.also { db.journalDelete(listOf(it)) }
        return processFileDelete(entry).also { refreshPendingDeletions() }
    }

    private fun baseDirPrivate(): File = uk.jj.swarm.Store.privateRoot(app)

    /**
     * Moves every torrent kept in a public folder (such as Download/Swarm) into Swarm's private storage and takes its
     * files out of the gallery. Files you added to the gallery yourself stay there. Returns how many torrents moved.
     */
    fun makeAllPrivate(): Int {
        var n = 0
        val oldBase = File(Prefs.baseDir).absolutePath
        for (row in reg.values) {
            val h = find(row.hash) ?: continue
            val save = h.savePath() ?: continue
            if (uk.jj.swarm.Store.isPrivate(app, File(save))) continue
            val rel = if (save.startsWith(oldBase)) save.removePrefix(oldBase).trimStart('/') else File(save).name
            val target = File(baseDirPrivate(), rel).apply { mkdirs() }
            val before = allFiles(row.hash).filter { it.absolutePath.startsWith(save) }.map { it.absolutePath }
            h.moveStorage(target.absolutePath)
            // The gallery forgets them once they have moved.
            Thread { var w = 0; while (w < 600 && before.any { File(it).exists() }) { Thread.sleep(500); w++ }; uk.jj.swarm.Store.unindex(app, before); before.forEach { db.movePath(it, it.replaceFirst(save, target.absolutePath)) }; uk.jj.swarm.Store.pruneEmpty(app, File(save)) }.start()
            n++
        }
        return n
    }

    fun saveState() { try { File(app.filesDir, "session.state").writeBytes(sm.saveState()) } catch (t: Throwable) { } }

    /** Stops everything that talks to the torrent session, saves progress, then closes the session. */
    fun stopSession(closeNative: Boolean = true) {
        try { uk.jj.swarm.Stats.save() } catch (t: Throwable) { }   // also runs on Exit, which calls this before ending the process
        if (stopping) return
        stopping = true
        try {
            Crawler.stopAll()
            var waited = 0
            while ((inTick || previews.isNotEmpty()) && waited < 3000) { Thread.sleep(100); waited += 100 }
            if (sm.isRunning) {
                for (row in reg.values) find(row.hash)?.let { try { it.saveResumeData(TorrentHandle.SAVE_INFO_DICT) } catch (t: Throwable) { } }
                Thread.sleep(600)
                saveState()
                if (closeNative) { sm.removeListener(listener); sm.removeListener(statsListener); sm.stop() }
            }
        } catch (t: Throwable) { Log.w(TAG, "stop", t) }
    }

    fun shutdown() {
        // The process is killed straight after, so the native session is not torn down first: progress is already saved.
        stopSession(closeNative = false)
        try { TorrentService.sync(app, false); app.stopService(Intent(app, TorrentService::class.java)); Notify.cancelProgress(app) } catch (t: Throwable) { }
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    // ------------------------------------------------------------------ actions

    fun pause(hash: String) { val r = reg[hash] ?: return; r.userPaused = true; db.saveTorrent(r) }

    fun resume(hash: String) {
        val r = reg[hash] ?: return
        r.userPaused = false
        if (r.completed && r.seedDone) { r.seedDone = false; r.forceSeed = true }
        db.saveTorrent(r)
        find(hash)?.let { try { it.swig().clear_error() } catch (t: Throwable) { } }
        hadWork = true
        TorrentService.sync(app, true)
    }

    fun pauseAll() { for (r in reg.values) if (!r.completed) { r.userPaused = true; db.saveTorrent(r) } }
    fun resumeAll() { for (r in reg.values) if (r.userPaused) { r.userPaused = false; db.saveTorrent(r) }; TorrentService.sync(app, true) }

    /** What a delete did: how many downloaded files it deleted, and any it could not delete. */
    data class Removed(val files: Int, val left: List<File>, val pending: Boolean = false, val refused: Boolean = false)

    @Synchronized fun remove(hash: String, deleteFiles: Boolean): Removed {
        val row = reg[hash] ?: return Removed(0, emptyList(), refused = true)
        val h = find(hash)
        val layout = if (deleteFiles) trackedLayout(hash) else null
        if (deleteFiles && layout == null) return Removed(0, emptyList(), refused = true)
        val targets = layout?.let { verified ->
            val pending = db.pendingDeletes(hash).associateBy { it.path }
            (verified.files + File(verified.save, ".$hash.parts")).distinct().map { file ->
                // A new whole-transfer action still must respect any outstanding single-file ticket.
                val original = if (file.path in pending) pending.getValue(file.path).identity else deletionIdentity(file)
                Db.FileDeletion(hash, verified.save, file.path, identity = original)
            }
        }.orEmpty()
        db.transaction {
            db.cancelFileDeletes(hash)
            if (targets.isNotEmpty()) db.journalDelete(targets)
            db.deleteTorrent(hash)
            db.forgetOrigins(hash)
        }
        reg.remove(hash, row)
        if (h != null) {
            runCatching { sm.remove(h) }.onFailure { Log.w(TAG, "Could not detach the transfer", it) }
        }
        restoreErrors.remove(hash)
        deferredRestore.remove(hash)
        restoring.remove(hash)
        heldStorage.remove(hash)
        perTorrentHistory.remove(hash)
        PieceCache.forget(hash)
        pendingFiles.remove(hash)
        renamed.remove(hash)
        for (ext in listOf("resume", "magnet", "torrent", "only", "selection")) AtomicFile(File(resumeDir, "$hash.$ext")).delete()
        Notify.cancelDone(app, hash)
        var waited = 0
        while (h?.isValid == true && waited++ < 15) Thread.sleep(100)
        if (h?.isValid != true) nativeKeys.remove(hash)
        if (layout == null) {
            db.tidy()
            refreshPendingDeletions()
            return Removed(0, emptyList(), refused = h?.isValid == true)
        }
        return processDelete(hash, layout.save, targets).also { refreshPendingDeletions() }
    }

    private class Layout(val files: List<File>, val save: String)

    private fun savedDescriptor(hash: String): TorrentInfo? =
        runCatching { paramsFromResume(AtomicFile(File(resumeDir, "$hash.resume")).readFully()).torrentInfo }.getOrNull()
            ?: runCatching { TorrentInfo.bdecode(AtomicFile(File(resumeDir, "$hash.torrent")).readFully()) }.getOrNull()

    private fun trackedLayout(hash: String, wantedOnly: Boolean = false): Layout? = try {
        val row = reg[hash]
        val h = find(hash)
        val save = h?.savePath()?.takeIf(String::isNotBlank) ?: row?.savePath?.takeIf(String::isNotBlank)
        val fs = (h?.torrentFile() ?: savedDescriptor(hash))?.files()
        if (save == null || !File(save).isAbsolute || fs == null) null
        else {
            val root = File(save).canonicalFile
            val wanted = if (wantedOnly) runCatching { savedPriorities(hash, fs) ?: h?.filePriorities() }.getOrNull() else null
            val entries = (0 until fs.numFiles()).filterNot(fs::padFileAt).mapNotNull { index ->
                if (wanted?.getOrNull(index) == Priority.IGNORE) null
                else if (wantedOnly) runCatching { trackedPath(hash, root, fs, index) }.getOrNull()
                else trackedPath(hash, root, fs, index)
            }
            Layout(entries, root.path)
        }
    } catch (error: Exception) {
        Log.w(TAG, "Could not verify transfer paths", error)
        null
    }

    private fun trackedPath(hash: String, root: File, files: FileStorage, index: Int): File {
        renamed[hash]?.get(index)?.let { moved ->
            return File(moved).also { require(it.isAbsolute && it.canonicalFile == it) }
        }
        val relative = File(files.filePath(index))
        require(!relative.isAbsolute)
        return File(root, relative.path).also { target ->
            require(target.canonicalFile == target && target.path.startsWith(root.path + File.separator))
        }
    }

    private fun protectedPaths(exclude: String? = null): Set<String> = reg.keys.asSequence()
        .filterNot { it == exclude }
        .flatMap { trackedLayout(it, wantedOnly = true)?.files.orEmpty().asSequence() }
        .map(File::getPath).toSet()

    private fun processFileDelete(entry: Db.FileDeletion): Removed {
        val file = File(entry.path)
        val pending = Removed(0, listOf(file), pending = true)
        val index = requireNotNull(entry.fileIndex)
        val h = find(entry.hash) ?: return pending
        val fs = h.torrentFile()?.files() ?: return pending
        val root = File(entry.root)
        if (index !in 0 until fs.numFiles() || fs.padFileAt(index) ||
            !runCatching { File(h.savePath()).canonicalFile == root && trackedPath(entry.hash, root, fs, index) == file }.getOrDefault(false)) {
            db.finishDelete(entry.hash, entry.path)
            return Removed(0, emptyList(), refused = true)
        }

        if (!deleteStorageAvailable(entry.root) || !canVerifyParent(file)) return pending
        val shared = file.path in protectedPaths(entry.hash)
        if (!shared && deletionCandidate(entry, file) == DeleteState.CHANGED) {
            db.finishDelete(entry.hash, entry.path)
            return Removed(0, emptyList(), refused = true)
        }
        if (!setFilePriority(entry.hash, index, wanted = false)) return pending
        reg[entry.hash]?.let { if (it.completed) { it.seedDone = true; it.forceSeed = false; db.saveTorrent(it) } }
        if (shared) {
            db.finishDelete(entry.hash, entry.path)
            return Removed(0, listOf(file))
        }
        var attempts = 0
        while (h.filePriority(index) != Priority.IGNORE && attempts++ < 15) Thread.sleep(20)
        if (h.filePriority(index) != Priority.IGNORE) return pending
        return when (deleteTrackedFile(entry)) {
            DeleteState.PENDING -> pending
            DeleteState.CHANGED -> Removed(0, emptyList(), refused = true)
            DeleteState.REMOVED -> Removed(1, emptyList()).also { db.tidy() }
            DeleteState.MISSING -> Removed(0, emptyList())
            DeleteState.MATCH -> error("Deletion did not complete")
        }
    }

    private fun processDelete(hash: String, root: String, entries: List<Db.FileDeletion>): Removed {
        find(hash)?.let { live ->
            if (ours(live) == null && runCatching { File(live.savePath()).canonicalPath == root }.getOrDefault(false)) {
                runCatching { sm.remove(live) }
            }
        }
        if (find(hash) != null || !deleteStorageAvailable(root)) {
            return Removed(0, entries.map { File(it.path) }, pending = true)
        }
        nativeKeys.remove(hash)
        val protected = protectedPaths()
        val retained = mutableListOf<File>()
        var removed = 0
        var refused = false
        for (entry in entries) {
            val file = File(entry.path)
            if (file.path in protected) {
                db.finishDelete(hash, file.path)
                retained.add(file)
                continue
            }
            when (deleteTrackedFile(entry)) {
                DeleteState.CHANGED -> refused = true
                DeleteState.REMOVED -> if (file.name != ".$hash.parts") removed++
                else -> Unit
            }
        }
        val left = db.pendingDeletes(hash).map { File(it.path) }
        if (removed > 0) db.tidy()
        return Removed(removed, left + retained, pending = left.isNotEmpty(), refused = refused)
    }

    private enum class DeleteState { MATCH, MISSING, CHANGED, REMOVED, PENDING }

    private fun deleteStorageAvailable(root: String): Boolean =
        !uk.jj.swarm.TvTransferPolicy.removedPath(app, root) && uk.jj.swarm.TvTransferPolicy.availableBytes(File(root)) != null

    private fun deletionCandidate(entry: Db.FileDeletion, file: File): DeleteState {
        if (!canVerifyParent(file) || uk.jj.swarm.TvTransferPolicy.removedPath(app, file.path)) return DeleteState.PENDING
        val samePath = runCatching { file.canonicalFile == file }.getOrNull() ?: return DeleteState.PENDING
        if (!samePath) return DeleteState.CHANGED
        val current = deletionIdentity(file)
        return when {
            current != null && current == entry.identity -> DeleteState.MATCH
            current != null || file.exists() -> DeleteState.CHANGED
            else -> DeleteState.MISSING
        }
    }

    private fun deleteTrackedFile(entry: Db.FileDeletion): DeleteState {
        val file = File(entry.path)
        val state = when (val candidate = deletionCandidate(entry, file)) {
            DeleteState.MATCH -> if (file.delete()) DeleteState.REMOVED else DeleteState.PENDING
            else -> candidate
        }
        if (state == DeleteState.REMOVED) {
            // Refresh the media index without asking it to delete a file by path a second time.
            db.forgetPaths(listOf(entry.path))
            Store.scan(app, listOf(entry.path))
            Store.pruneEmpty(app, file.parentFile)
        }
        if (state != DeleteState.PENDING) db.finishDelete(entry.hash, entry.path)
        return state
    }

    private fun canVerifyParent(file: File): Boolean {
        val parent = generateSequence(file.parentFile) { it.parentFile }.firstOrNull { it.isDirectory }
        return parent?.list() != null
    }

    @Synchronized private fun retryPendingDeletes(notify: Boolean = true) {
        val entries = db.pendingDeletes()
        for (entry in entries.filter { it.fileIndex != null }) {
            val result = processFileDelete(entry)
            if (result.refused || (notify && !result.pending)) uk.jj.swarm.Ui.say(when {
                result.refused -> "Video kept because its original file could not be verified."
                result.left.isNotEmpty() -> "The video was kept because another transfer uses it."
                else -> "A pending video deletion finished."
            })
        }
        val pending = entries.filter { it.fileIndex == null }.groupBy { it.hash }
        for ((hash, group) in pending) {
            if (reg.containsKey(hash)) continue
            val result = processDelete(hash, group.first().root, group)
            if (result.refused) uk.jj.swarm.Ui.say("Unverified files were kept. Review them before deleting again.")
            else if (notify && !result.pending) {
                uk.jj.swarm.Ui.say(if (result.left.isEmpty()) "A pending file deletion finished."
                    else "A pending file deletion finished. Shared files were kept.")
            }
        }
        refreshPendingDeletions()
    }

    private fun refreshPendingDeletions() {
        pendingDeletions.value = db.pendingDeletes().map { it.hash }.distinct().size
    }

    fun magnetOf(hash: String): String? =
        runCatching { find(hash)?.makeMagnetUri()?.takeIf(Magnet::isLink) }.getOrNull()
            ?: runCatching { AtomicFile(File(resumeDir, "$hash.magnet")).readFully().decodeToString().takeIf(Magnet::isLink) }.getOrNull()
            ?: savedDescriptor(hash)?.let(::descriptorMagnet)

    internal fun descriptorMagnet(info: TorrentInfo): String {
        val ids = info.infoHashes()
        val link = buildList {
            if (ids.hasV1()) add("xt=urn:btih:${ids.v1.toHex()}")
            if (ids.hasV2()) add("xt=urn:btmh:1220${ids.swig().v2.to_hex()}")
            info.name()?.takeIf { it.isNotBlank() }?.let { add("dn=" + java.net.URLEncoder.encode(it, "UTF-8")) }
        }
        return link.joinToString(separator = "&", prefix = "magnet:?")
    }

    fun setSequential(hash: String, on: Boolean) { find(hash)?.let { if (on) it.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) else it.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) } }
    fun recheck(hash: String) { PieceCache.forget(hash); find(hash)?.forceRecheck() }
    fun reannounce(hash: String) { find(hash)?.let { it.forceReannounce(); it.forceDHTAnnounce() } }
    fun limits(hash: String): Pair<Int, Int> { val h = find(hash) ?: return 0 to 0; return (h.downloadLimit.coerceAtLeast(0) / 1024) to (h.uploadLimit.coerceAtLeast(0) / 1024) }
    const val MAX_TORRENT_LIMIT_KIB = Int.MAX_VALUE / 1024

    internal fun parseTorrentLimit(input: String): Int? =
        if (input.isBlank()) 0 else input.toIntOrNull()?.takeIf { it in 0..MAX_TORRENT_LIMIT_KIB }

    fun setLimits(hash: String, downloadKiB: Int, uploadKiB: Int): Boolean {
        if (downloadKiB !in 0..MAX_TORRENT_LIMIT_KIB || uploadKiB !in 0..MAX_TORRENT_LIMIT_KIB) return false
        val handle = find(hash) ?: return false
        return runCatching {
            handle.downloadLimit = if (downloadKiB == 0) -1 else downloadKiB * 1024
            handle.uploadLimit = if (uploadKiB == 0) -1 else uploadKiB * 1024
            handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
        }.isSuccess
    }
    fun history(hash: String): List<Int> = perTorrentHistory[hash]?.toList() ?: emptyList()
    fun queueUp(hash: String) { find(hash)?.queuePositionUp() }
    /** Swarm TV: [hashes] sorted by their place in the download queue (finished ones last). */
    fun queueOrder(hashes: List<String>): List<String> = hashes.sortedBy { h -> try { find(h)?.queuePosition()?.takeIf { it >= 0 } ?: Int.MAX_VALUE } catch (t: Throwable) { Int.MAX_VALUE } }
    /** Swarm TV: puts the queue in this order (after a drag on the Downloading list). */
    fun queueApply(order: List<String>) { scope.launch { order.forEachIndexed { i, h -> try { find(h)?.queuePositionSet(i) } catch (t: Throwable) { } } } }
    fun queueDown(hash: String) { find(hash)?.queuePositionDown() }

    fun files(hash: String): List<TFile> {
        val h = find(hash) ?: return emptyList()
        val ti = h.torrentFile() ?: return emptyList()
        val fs = ti.files()
        val prog = try { h.fileProgress() } catch (t: Throwable) { LongArray(0) }
        val prios = try { h.filePriorities() } catch (t: Throwable) { emptyArray<Priority>() }
        return (0 until fs.numFiles()).filter { !fs.padFileAt(it) }.map { i ->
            TFile(i, fs.filePath(i), fs.fileSize(i), prog.getOrElse(i) { 0 }, prios.getOrNull(i)?.swig()?.toInt() ?: 4)
        }
    }

    @Synchronized fun setFilePriority(hash: String, index: Int, wanted: Boolean, high: Boolean = false): Boolean {
        val handle = find(hash) ?: return false
        val layout = handle.torrentFile()?.files() ?: return false
        if (index !in 0 until layout.numFiles() || layout.padFileAt(index)) return false
        return runCatching {
            val current = savedPriorities(hash, layout) ?: handle.filePriorities()
            val priorities = Array(layout.numFiles()) { current.getOrElse(it) { Priority.DEFAULT } }
            priorities[index] = if (!wanted) Priority.IGNORE else if (high) Priority.TOP_PRIORITY else Priority.DEFAULT
            val values = org.json.JSONArray()
            priorities.forEach { values.put(it.swig().toInt()) }
            saveAtomically(selectionFile(hash).baseFile, values.toString().encodeToByteArray())
            pendingFiles.remove(hash)
            handle.prioritizeFiles(priorities)
            handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
            if (wanted && db.cancelFileDeletes(hash, index) > 0) refreshPendingDeletions()
            true
        }.getOrElse { uk.jj.swarm.Ui.say("Could not save your file selection."); false }
    }

    fun peers(hash: String): List<PeerRow> = try {
        find(hash)?.peerInfo()?.map { PeerRow(it.ip(), it.client() ?: "", it.downSpeed(), it.upSpeed(), it.progress()) } ?: emptyList()
    } catch (t: Throwable) { emptyList() }

    fun trackers(hash: String): List<String> = try { find(hash)?.trackers()?.map { it.url() } ?: emptyList() } catch (t: Throwable) { emptyList() }
    fun addTracker(hash: String, url: String) { try { find(hash)?.addTracker(AnnounceEntry(url.trim())) } catch (t: Throwable) { } }

    /** Piece map squeezed into [buckets] values from 0 (none) to 1 (all pieces in the bucket present). */
    fun pieceMap(hash: String, buckets: Int): FloatArray {
        val h = find(hash) ?: return FloatArray(0)
        return try {
            val bf = h.status(TorrentHandle.QUERY_PIECES).pieces()
            val n = bf.size(); if (n <= 0) return FloatArray(0)
            val b = minOf(buckets, n)
            FloatArray(b) { i ->
                val from = i.toLong() * n / b; val to = maxOf(from + 1, (i + 1).toLong() * n / b)
                var have = 0; for (p in from until to) if (bf.getBit(p.toInt())) have++
                have.toFloat() / (to - from)
            }
        } catch (t: Throwable) { FloatArray(0) }
    }

    fun filePath(hash: String, index: Int): File? {
        val h = find(hash) ?: return null
        val ti = h.torrentFile() ?: return null
        return abs(h, ti.files(), index)
    }

    // ------------------------------------------------------------------ streaming support

    fun stream(hash: String, index: Int): StreamInfo? {
        val h = find(hash) ?: return null
        val ti = h.torrentFile() ?: return null
        val fs = ti.files()
        if (index !in 0 until fs.numFiles()) return null
        try {
            // The file must be wanted, but not at top priority: that level is kept for the pieces the player needs next.
            if (h.filePriority(index) == Priority.IGNORE || h.filePriority(index) == Priority.TOP_PRIORITY) h.filePriority(index, Priority.DEFAULT)
            h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        } catch (t: Throwable) { }
        val info = StreamInfo(hash, index, abs(h, fs, index), fs.fileSize(index), fs.fileOffset(index), ti.pieceLength(), ti.numPieces())
        // A player reads the start of a file and then, for most films, an index kept at the very end. Ask for both
        // straight away so the end is already on its way while the start is being read.
        val cache = PieceCache.of(info)
        val tail = ((3L * 1024 * 1024 + info.pieceLength - 1) / info.pieceLength).toInt().coerceIn(1, 6)
        cache.want(info.firstPiece, minOf(info.window, 4), info.lastPiece)
        cache.want(maxOf(info.firstPiece, info.lastPiece - tail + 1), tail, info.lastPiece)
        return info
    }

    /** How many video players are reading a torrent that is still downloading. The crawler stands aside for them. */
    val streaming = java.util.concurrent.atomic.AtomicInteger(0)

    /** Torrents a player is reading now. They skip the queue (the active torrent limit) and are never left paused by it. */
    private val playing = ConcurrentHashMap<String, Int>()

    fun isPlaying(hash: String) = playing.containsKey(hash)

    /** A player has started reading [hash]. Resumes it if it was paused and takes it out of the queue. */
    fun playBegin(hash: String) {
        playing.merge(hash, 1, Int::plus)
        val r = reg[hash]
        if (r != null && r.userPaused) resume(hash)
        if (r != null && networkAllowed() && storageHold(r) == null) {
            find(hash)?.let { h -> runCatching { h.unsetFlags(TorrentFlags.AUTO_MANAGED); h.resume() } }
        }
        hadWork = true
        TorrentService.sync(app, true)
    }

    /** The player has closed. The torrent goes back into the ordinary queue. */
    fun playEnd(hash: String) {
        val left = playing.computeIfPresent(hash) { _, n -> if (n <= 1) null else n - 1 }
        val row = reg[hash] ?: return
        if (left == null && !row.userPaused && storageHold(row) == null) {
            find(hash)?.let { h -> runCatching { h.setFlags(TorrentFlags.AUTO_MANAGED) } }
        }
    }

    /** The torrent and file index a path on the phone belongs to, if it is part of a torrent that has not finished. */
    fun locate(file: File): Pair<String, Int>? {
        val want = try { file.canonicalPath } catch (e: Exception) { file.absolutePath }
        for (row in reg.values) {
            if (row.completed) continue
            val h = find(row.hash) ?: continue
            val ti = try { h.torrentFile() } catch (t: Throwable) { null } ?: continue
            val fs = ti.files()
            for (i in 0 until fs.numFiles()) {
                val f = abs(h, fs, i)
                val p = try { f.canonicalPath } catch (e: Exception) { f.absolutePath }
                if (p == want) return if (fileComplete(row.hash, i)) null else row.hash to i
            }
        }
        return null
    }

    fun havePiece(hash: String, piece: Int): Boolean = try { find(hash)?.havePiece(piece) ?: false } catch (t: Throwable) { false }

    fun wantPieces(hash: String, from: Int, count: Int, numPieces: Int) {
        val h = find(hash) ?: return
        try { for (i in 0 until count) { val p = from + i; if (p in 0 until numPieces && !h.havePiece(p)) h.setPieceDeadline(p, 200 + i * 150) } } catch (t: Throwable) { }
    }

    fun fileComplete(hash: String, index: Int): Boolean {
        val h = find(hash) ?: return false
        return try { val ti = h.torrentFile() ?: return false; h.fileProgress()[index] >= ti.files().fileSize(index) } catch (t: Throwable) { false }
    }

    // ------------------------------------------------------------------ metadata peek / create

    private val previews = ConcurrentHashMap<String, File>()

    private fun previewMeta(h: TorrentHandle?): Meta? {
        val ti = h?.takeIf { it.isValid }?.torrentFile() ?: return null
        val fs = ti.files()
        val files = (0 until fs.numFiles()).filterNot(fs::padFileAt).map { fs.filePath(it) to fs.fileSize(it) }
        val st = h.status()
        val seeds = maxOf(st.listSeeds(), st.numSeeds())
        return Meta(ti.name().orEmpty(), files.sumOf { it.second }, files, seeds, maxOf(st.listPeers(), st.numPeers(), seeds))
    }

    /**
     * Fetches a torrent's name and file list from the swarm without downloading any of its content.
     * Blocks for up to [seconds]. Works for old (v1), new (v2) and hybrid torrents.
     */
    fun peek(magnet: String, seconds: Int, withTrackers: Boolean = false): Meta? {
        val params = runCatching { AddTorrentParams.parseMagnetUri(magnet.trim()) }.getOrNull() ?: return null
        val identities = params.infoHashes
        val key = identities.best.toHex()
        val dir: File
        val owned: TorrentHandle
        synchronized(this) {
            val existing = knownHandle(identities)
            if (existing != null) return previewMeta(existing)
            if (!networkAllowed() || stopping || previews.containsKey(key)) return null
            dir = File(app.cacheDir, "meta/${java.util.UUID.randomUUID()}").apply { mkdirs() }
            params.savePath = dir.path
            if (withTrackers && Prefs.addTrackers) params.trackers = (params.trackers + Prefs.trackerList()).distinct()
            params.flags = params.flags.and_(TorrentFlags.AUTO_MANAGED.inv()).and_(TorrentFlags.PAUSED.inv())
                .or_(TorrentFlags.UPLOAD_MODE).or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD).or_(TorrentFlags.DUPLICATE_IS_ERROR)
            owned = try { addNative(params) } catch (_: Exception) { dir.delete(); return null }
            previews[key] = dir
        }
        try {
            val limit = android.os.SystemClock.elapsedRealtime() + seconds * 1000L
            while (!stopping && owned.isValid && networkAllowed() && android.os.SystemClock.elapsedRealtime() < limit) {
                previewMeta(owned)?.let { return it }
                Thread.sleep(200)
            }
        } catch (_: Exception) {
            return null
        } finally {
            synchronized(this) {
                if (owned.isValid && ours(owned) == null && owned.savePath() == dir.path) sm.remove(owned)
                previews.remove(key, dir)
                dir.delete()
            }
        }
        return null
    }

    fun dhtPeers(hash: String, seconds: Int): Int = try { sm.dhtGetPeers(Sha1Hash.parseHex(hash), seconds).size } catch (t: Throwable) { -1 }

    /** Builds a .torrent for [src], saves it next to the source, and starts seeding it. Returns the magnet link. */
    fun create(src: File, trackers: List<String>, privateFlag: Boolean, comment: String): String? {
        return try {
            val b = TorrentBuilder().path(src).creator("Swarm TV").comment(comment).setPrivate(privateFlag)
            trackers.forEachIndexed { i, t -> b.addTracker(t, i) }
            val bytes = b.generate().entry().bencode()
            File(src.parentFile, src.name + ".torrent").writeBytes(bytes)
            val hash = addTorrentBytes(bytes, "Created", src.parentFile) ?: return null
            magnetOf(hash) ?: descriptorMagnet(TorrentInfo.bdecode(bytes)) +
                trackers.joinToString(separator = "") { "&tr=" + java.net.URLEncoder.encode(it, "UTF-8") }
        } catch (t: Throwable) { Log.w(TAG, "create", t); null }
    }

    fun registry(): List<TRow> = reg.values.toList()
}

/** Optional IP blocklist (P2P or DAT format, plain or .gz). */
object Blocklist {
    private fun file(ctx: Context) = File(ctx.filesDir, "blocklist.txt")
    @Volatile var rules = 0

    fun download(ctx: Context, url: String): Int {
        val bytes = uk.jj.swarm.search.Http.bytes(url) ?: return -1
        val text = try {
            if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) java.util.zip.GZIPInputStream(bytes.inputStream()).readBytes() else bytes
        } catch (e: Exception) { return -1 }
        file(ctx).writeBytes(text)
        return applyCached(ctx)
    }

    fun clear(ctx: Context) { file(ctx).delete(); rules = 0; try { Engine.sm.swig().set_ip_filter(ip_filter()) } catch (t: Throwable) { } }

    fun applyCached(ctx: Context): Int {
        val f = file(ctx); if (!f.exists()) return 0
        val filter = ip_filter(); var n = 0
        val range = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3})\\s*-\\s*(\\d{1,3}(?:\\.\\d{1,3}){3})")
        f.useLines { lines ->
            for (line in lines) {
                if (line.startsWith("#")) continue
                val m = range.find(line) ?: continue
                val ec = error_code()
                val a = org.libtorrent4j.swig.address.from_string(norm(m.groupValues[1]), ec); if (ec.value() != 0) continue
                val b = org.libtorrent4j.swig.address.from_string(norm(m.groupValues[2]), ec); if (ec.value() != 0) continue
                filter.add_rule(a, b, 1); n++
            }
        }
        Engine.sm.swig().set_ip_filter(filter)
        rules = n
        return n
    }

    private fun norm(ip: String) = ip.split('.').joinToString(".") { it.toInt().toString() }
}
