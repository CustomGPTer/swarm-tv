package uk.jj.swarm

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

object TvTransferPolicy {
    data class Destination(val path: String, val label: String, val availableBytes: Long)
    val chooseRequested = MutableStateFlow(false)
    val rebootHold = MutableStateFlow(false)
    private var decision: CompletableDeferred<Boolean>? = null
    private var boot = -1

    fun init(context: Context) {
        boot = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(-1)
        val accepted = Prefs.getI("transferBoot", -1)
        rebootHold.value = accepted >= 0 && boot >= 0 && accepted != boot
        if (!rebootHold.value && boot >= 0) Prefs.setI("transferBoot", boot)
    }

    fun resumeAfterReboot() {
        Prefs.setI("transferBoot", boot)
        rebootHold.value = false
    }

    fun chosen() = Prefs.getB("storageChosen", false)

    suspend fun awaitStorage(context: Context): Boolean {
        if (chosen()) return !volumeMissing(context)
        val result = synchronized(this) {
            if (chosen()) return !volumeMissing(context)
            (decision ?: CompletableDeferred<Boolean>().also { decision = it }).also { chooseRequested.value = true }
        }
        return result.await()
    }

    fun destinations(context: Context): List<Destination> {
        val internal = Store.privateRoot(context)
        val primary = context.getExternalFilesDir(null)?.absolutePath
        val volumes = context.getExternalFilesDirs(null).filterNotNull().filter { root ->
            root.absolutePath != primary && runCatching {
                Environment.getExternalStorageState(root) == Environment.MEDIA_MOUNTED && root.canWrite()
            }.getOrDefault(false)
        }
        return listOf(Destination("", "Device storage", free(internal))) + volumes.map { root ->
            val volume = root.absolutePath.substringAfter("/storage/").substringBefore('/')
            Destination(root.absolutePath, "USB or removable storage · $volume", free(root))
        }
    }

    private fun free(root: File) = runCatching { StatFs(root.absolutePath).availableBytes }.getOrDefault(0)

    @Synchronized fun choose(path: String?) {
        if (path != null) {
            Prefs.setS("removableDownloadRoot", path)
            Prefs.setB("storageChosen", true)
        }
        chooseRequested.value = false
        decision?.complete(path != null)
        decision = null
    }

    fun ask() { chooseRequested.value = true }

    private fun chosenRoot() = Prefs.getS("removableDownloadRoot", "")
    fun volumeMissing(context: Context): Boolean = chosenRoot().let { path ->
        path.isNotEmpty() && context.getExternalFilesDirs(null).filterNotNull().none {
            it.absolutePath == path && Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED
        }
    }

    fun removedPath(context: Context, path: String): Boolean {
        val file = File(path).absoluteFile
        val primary = context.getExternalFilesDir(null)?.absolutePath
        if (!file.path.startsWith("/storage/") || !file.path.contains("/Android/data/${context.packageName}/files")) return false
        if (primary != null && (file.path == primary || file.path.startsWith("$primary/"))) {
            return Environment.getExternalStorageState(File(primary)) != Environment.MEDIA_MOUNTED
        }
        val roots = context.getExternalFilesDirs(null).filterNotNull()
        val volume = roots.firstOrNull { file.path == it.absolutePath || file.path.startsWith("${it.absolutePath}/") }
        return volume == null || runCatching { Environment.getExternalStorageState(volume) != Environment.MEDIA_MOUNTED }.getOrDefault(true)
    }

    /** A zero reading means full. A null reading means the destination is inaccessible. */
    fun availableBytes(path: File): Long? {
        val ancestor = generateSequence(path.absoluteFile) { it.parentFile }.firstOrNull { it.isDirectory } ?: return null
        return runCatching { StatFs(ancestor.path).availableBytes }.getOrNull()
    }

    fun hold(context: Context, path: String, minimumBytes: Long): String? {
        if (path.isBlank()) return "Original download folder is unavailable"
        val file = File(path)
        if (removedPath(context, path)) return "Reconnect this torrent’s storage"
        val free = availableBytes(file) ?: return "Download folder is unavailable"
        if (free == 0L || free < minimumBytes) return "This torrent’s storage is full or below your free-space limit"
        return null
    }

    fun downloadRoot(context: Context): File {
        val usb = chosenRoot()
        if (usb.isEmpty()) return Store.privateRoot(context)
        return File(usb, "Downloads").apply {
            if (!volumeMissing(context)) {
                mkdirs()
                runCatching { File(this, ".nomedia").createNewFile() }
            }
        }
    }
}
