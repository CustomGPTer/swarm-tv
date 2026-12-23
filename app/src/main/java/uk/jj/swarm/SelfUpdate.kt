package uk.jj.swarm

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Swarm TV updates itself, so nobody has to carry an APK to the TV again.
 *
 * 1. Reads the signed torusapps.com catalogue (Ed25519, same key as the Torus Apps app).
 * 2. Downloads the new APK from torusapps.com only.
 * 3. Checks the size and SHA-256 against the catalogue, then that the file really is Swarm TV,
 *    newer, and signed with the same key as the copy on the TV (read by Android and straight from the APK).
 * 4. Hands it to Android's PackageInstaller. Android 12+ can update with no tap when Swarm TV isn't
 *    in use; otherwise the TV shows its usual "Update this app?" box.
 */
object SelfUpdate {
    enum class Phase { IDLE, CHECKING, UP_TO_DATE, DOWNLOADING, READY, INSTALLING, FAILED }
    data class State(val phase: Phase = Phase.IDLE, val version: String? = null, val progress: Float = 0f, val message: String? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val lock = Mutex()
    private var entry: TorusUpdate.Entry? = null
    private var file: File? = null

    private fun dir(ctx: Context) = File(ctx.cacheDir, "update").apply { mkdirs() }

    /** Android lets Swarm TV install only after you allow it once ("Install unknown apps"). */
    fun allowed(ctx: Context): Boolean = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    /** The screen where that permission is switched on, if this TV has one. */
    fun permissionIntent(ctx: Context): Intent? {
        val tries = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        return tries.firstOrNull { it.resolveActivity(ctx.packageManager) != null }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Checks the catalogue. With [fetch], also downloads and checks the new version so it's ready to install. */
    suspend fun check(ctx: Context, fetch: Boolean): TorusUpdate.Entry? = lock.withLock {
        withContext(Dispatchers.IO) {
            clearOld(ctx)
            val busy = _state.value.phase in setOf(Phase.DOWNLOADING, Phase.INSTALLING)
            if (!busy && _state.value.phase != Phase.READY) _state.value = State(Phase.CHECKING)
            val e = TorusUpdate.latestEntryNow()
            if (e == null) { if (!busy && _state.value.phase == Phase.CHECKING) _state.value = State(Phase.FAILED, message = "Couldn't reach torusapps.com. Try again later."); return@withContext null }
            if (!isNewer(e)) { _state.value = State(Phase.UP_TO_DATE, e.version); entry = null; return@withContext null }
            entry = e
            if (_state.value.phase == Phase.READY && _state.value.version == e.version && file?.exists() == true) return@withContext e
            if (!fetch) { _state.value = State(Phase.IDLE, e.version); return@withContext e }
            fetchNow(ctx, e)
            e
        }
    }

    private fun isNewer(e: TorusUpdate.Entry): Boolean =
        if (e.code > 0) e.code > BuildConfig.VERSION_CODE else selfUpdateNewer(e.version, BuildConfig.VERSION_NAME)

    private fun fetchNow(ctx: Context, e: TorusUpdate.Entry) {
        val f = File(dir(ctx), "SwarmTV-${e.version}.apk")
        if (f.exists() && verify(ctx, f, e) == null) { file = f; _state.value = State(Phase.READY, e.version, 1f); return }
        val tmp = File(dir(ctx), "download.tmp")
        _state.value = State(Phase.DOWNLOADING, e.version, 0f)
        val ok = runCatching { TorusUpdate.download(e.url, tmp) { p -> _state.value = State(Phase.DOWNLOADING, e.version, p) } }.isSuccess
        if (!ok) { tmp.delete(); _state.value = State(Phase.FAILED, e.version, message = "The download stopped. Check the TV's internet and try again."); return }
        val bad = verify(ctx, tmp, e)
        if (bad != null) { tmp.delete(); _state.value = State(Phase.FAILED, e.version, message = bad); return }
        f.delete(); tmp.renameTo(f); file = f
        _state.value = State(Phase.READY, e.version, 1f)
    }

    /** Null when the file is exactly the version the signed catalogue describes; otherwise why not. */
    @SuppressLint("PackageManagerGetSignatures")
    fun verify(ctx: Context, f: File, e: TorusUpdate.Entry): String? {
        if (f.length() != e.size || sha256(f) != e.sha256) return "The download didn't match the signed list on torusapps.com, so it was thrown away."
        @Suppress("DEPRECATION")
        val info = ctx.packageManager.getPackageArchiveInfo(f.path, 0) ?: return "The download isn't a working app file."
        if (info.packageName != ctx.packageName) return "The download isn't Swarm TV."
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        if (code <= BuildConfig.VERSION_CODE) return "The download isn't newer than this version."
        val mine = mySigners(ctx)
        val theirs = ApkSigner.signers(f)
        if (mine.isEmpty() || theirs.isEmpty() || theirs != mine) return "The download isn't signed with Swarm TV's key, so it was thrown away."
        if (e.signer.isNotBlank() && e.signer !in mine) return "The signed list names a different key, so nothing was installed."
        return null
    }

    @SuppressLint("PackageManagerGetSignatures")
    fun mySigners(ctx: Context): Set<String> = runCatching {
        val pm = ctx.packageManager
        @Suppress("DEPRECATION")
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            val i = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo!!
            if (i.hasMultipleSigners()) i.apkContentsSigners else i.signingCertificateHistory.takeLast(1).toTypedArray()
        } else pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES).signatures!!
        sigs.map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }.toSet()
    }.getOrDefault(emptySet())

    /** Starts the install. [quiet] is for background updates: never show anything, give up if Android wants a tap. */
    fun install(ctx: Context, quiet: Boolean): Boolean {
        val f = file; val e = entry
        if (f == null || e == null || !f.exists()) return false
        if (!allowed(ctx)) return false
        if (verify(ctx, f, e) != null) { f.delete(); _state.value = State(Phase.FAILED, e.version, message = "The saved download changed, so it was thrown away. Try again."); return false }
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(f.length())
            if (Build.VERSION.SDK_INT >= 26) setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        return runCatching {
            val id = pi.createSession(params)
            try {
                pi.openSession(id).use { s ->
                    s.openWrite("base.apk", 0, f.length()).use { out -> f.inputStream().use { it.copyTo(out, 256 * 1024) }; s.fsync(out) }
                    val i = Intent(ctx, UpdateReceiver::class.java).setPackage(ctx.packageName).putExtra(EXTRA_QUIET, quiet).putExtra(EXTRA_VERSION, e.version)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    _state.value = State(Phase.INSTALLING, e.version, 1f)
                    ctx.getSharedPreferences(PREFS, 0).edit().putString(KEY_FROM, BuildConfig.VERSION_NAME).apply()
                    s.commit(PendingIntent.getBroadcast(ctx, id, i, flags).intentSender)
                }
            } catch (x: Exception) { runCatching { pi.abandonSession(id) }; throw x }
            true
        }.getOrElse { _state.value = State(Phase.FAILED, e.version, message = "Android couldn't start the update. Try again."); false }
    }

    internal fun done(ctx: Context, status: Int, quiet: Boolean, version: String?, confirm: Intent?, message: String?, session: Int) {
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val act = MainActivity.current
                if (!quiet && confirm != null && act != null && MainActivity.visible) {
                    runCatching { act.startActivity(confirm) }.onFailure {
                        runCatching { ctx.packageManager.packageInstaller.abandonSession(session) }
                        _state.value = State(Phase.READY, version, 1f)
                    }
                } else {
                    // In the background Android wants a tap: leave it ready for the next time Swarm TV is opened.
                    runCatching { ctx.packageManager.packageInstaller.abandonSession(session) }
                    _state.value = State(Phase.READY, version, 1f)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> _state.value = State(Phase.UP_TO_DATE, version)
            PackageInstaller.STATUS_FAILURE_ABORTED -> _state.value = State(Phase.READY, version, 1f)
            else -> _state.value = State(Phase.FAILED, version, message = when (status) {
                PackageInstaller.STATUS_FAILURE_STORAGE -> "There isn't enough space on the TV. Clear some downloads, then try again."
                PackageInstaller.STATUS_FAILURE_BLOCKED -> "The TV blocked the update. Check that Swarm TV is allowed to install apps."
                PackageInstaller.STATUS_FAILURE_CONFLICT -> "A different copy of Swarm TV is on the TV, so it can't be updated in place."
                else -> "The TV couldn't install the update." + (if (!message.isNullOrBlank()) " It said: ${message.trim().take(120)}" else "")
            })
        }
    }

    /** The version waiting to be installed, if a newer one has been found. */
    fun waiting(): String? = entry?.version

    /** The version this copy was updated from, once, so Home can say "Updated to …". */
    fun justUpdatedFrom(ctx: Context): String? {
        val p = ctx.getSharedPreferences(PREFS, 0)
        val from = p.getString(KEY_FROM, null) ?: return null
        p.edit().remove(KEY_FROM).apply()
        return from.takeIf { it != BuildConfig.VERSION_NAME }
    }

    private fun clearOld(ctx: Context) {
        dir(ctx).listFiles()?.forEach { f ->
            val v = f.name.removePrefix("SwarmTV-").removeSuffix(".apk")
            if (f.name.endsWith(".tmp") && _state.value.phase != Phase.DOWNLOADING) f.delete()
            else if (f.name.startsWith("SwarmTV-") && !selfUpdateNewer(v, BuildConfig.VERSION_NAME)) f.delete()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(256 * 1024); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return hex(md.digest())
    }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    const val EXTRA_QUIET = "quiet"
    const val EXTRA_VERSION = "version"
    private const val PREFS = "swarm-tv_update"
    private const val KEY_FROM = "from"
}

internal fun selfUpdateNewer(a: String, b: String): Boolean {
    val x = a.split('.').map { it.toIntOrNull() ?: 0 }; val y = b.split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(x.size, y.size)) { val p = x.getOrElse(i) { 0 }; val q = y.getOrElse(i) { 0 }; if (p != q) return p > q }
    return false
}

/** Hears back from Android's installer. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        @Suppress("DEPRECATION")
        val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else intent.getParcelableExtra(Intent.EXTRA_INTENT)
        SelfUpdate.done(ctx, status, intent.getBooleanExtra(SelfUpdate.EXTRA_QUIET, false), intent.getStringExtra(SelfUpdate.EXTRA_VERSION),
            confirm, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE), intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1))
    }
}
