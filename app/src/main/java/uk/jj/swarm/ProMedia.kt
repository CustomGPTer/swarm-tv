package uk.jj.swarm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.wifi.WifiManager
import android.util.Log
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread

// ------------------------------------------------------------------------------------------------ album covers

/** Swarm TV: album covers for the Music tab. The picture inside the file, else cover.jpg / folder.jpg beside it. */
object Covers {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount }
    private val none = HashSet<String>()

    fun load(path: String, px: Int): Bitmap? {
        cache.get(path)?.let { return it }
        synchronized(none) { if (path in none) return null }
        val bytes = try { MediaMetadataRetriever().run { try { setDataSource(path); embeddedPicture } finally { release() } } } catch (t: Throwable) { null }
        val bmp = (bytes?.let { decode(it, px) }) ?: folderImage(File(path).parentFile, px)
        if (bmp != null) cache.put(path, bmp) else synchronized(none) { none += path }
        return bmp
    }

    private fun folderImage(dir: File?, px: Int): Bitmap? {
        val files = dir?.listFiles() ?: return null
        val pick = listOf("cover", "folder", "front", "album").firstNotNullOfOrNull { n -> files.firstOrNull { it.nameWithoutExtension.equals(n, true) && it.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp") } }
            ?: files.filter { it.extension.lowercase() in setOf("jpg", "jpeg", "png") && it.length() in 10_000..8_000_000 }.takeIf { it.size in 1..2 }?.first()
        return pick?.let { try { decode(it.readBytes(), px) } catch (t: Throwable) { null } }
    }

    private fun decode(b: ByteArray, px: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        var s = 1; while (o.outWidth / (s * 2) >= px && o.outHeight / (s * 2) >= px) s *= 2
        return BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })
    }
}

/** An album cover, or the disc icon when the music has none. */
@Composable
fun Cover(path: String?, size: Dp, corner: Dp = 12.dp, modifier: Modifier = Modifier) {
    var bmp by remember(path) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(path) { if (path != null) bmp = withContext(Dispatchers.IO) { Covers.load(path, 320) } }
    Box(modifier.size(size).clip(RoundedCornerShape(corner)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Filled.Album, null, tint = Color.White, modifier = Modifier.fillMaxSize(0.62f))
    }
}

private val Int.dp get() = androidx.compose.ui.unit.Dp(this.toFloat())

// ------------------------------------------------------------------------------------------------ stats

/** Swarm TV: how much has been downloaded and uploaded, all time and month by month. Counted on the phone only. */
object Stats {
    private var dl = 0L; private var ul = 0L; private var lastSave = 0L
    private fun month(t: Long = System.currentTimeMillis()) = java.text.SimpleDateFormat("yyyyMM", java.util.Locale.UK).format(java.util.Date(t))

    /** Adds deltas from the native engine’s cumulative payload counters. */
    @Synchronized fun add(down: Long, up: Long) {
        if (down <= 0 && up <= 0) return
        dl += down; ul += up
        if (System.currentTimeMillis() - lastSave > 30_000) save()
    }

    @Synchronized fun save() {
        lastSave = System.currentTimeMillis()
        if (dl == 0L && ul == 0L) return
        val m = month()
        Prefs.setLQuiet("st_dl_$m", Prefs.getL("st_dl_$m", 0) + dl); Prefs.setLQuiet("st_ul_$m", Prefs.getL("st_ul_$m", 0) + ul)
        Prefs.setLQuiet("st_dl_all", Prefs.getL("st_dl_all", 0) + dl); Prefs.setLQuiet("st_ul_all", Prefs.getL("st_ul_all", 0) + ul)
        if (Prefs.getL("st_since", 0) == 0L) Prefs.setLQuiet("st_since", System.currentTimeMillis())
        dl = 0; ul = 0
    }

    data class Month(val key: String, val label: String, val down: Long, val up: Long)

    /** The last [n] months, oldest first, including what hasn't been saved yet. */
    @Synchronized fun months(n: Int = 12): List<Month> {
        val cal = java.util.Calendar.getInstance()
        val out = ArrayList<Month>()
        repeat(n) {
            val k = month(cal.timeInMillis)
            val now = k == month()
            out.add(0, Month(k, java.text.SimpleDateFormat("MMM", java.util.Locale.UK).format(cal.time), Prefs.getL("st_dl_$k", 0) + (if (now) dl else 0), Prefs.getL("st_ul_$k", 0) + (if (now) ul else 0)))
            cal.add(java.util.Calendar.MONTH, -1)
        }
        return out
    }

    @Synchronized fun allDown() = Prefs.getL("st_dl_all", 0) + dl
    @Synchronized fun allUp() = Prefs.getL("st_ul_all", 0) + ul
    fun since() = Prefs.getL("st_since", 0)
    @Synchronized fun reset() {
        dl = 0; ul = 0
        val keys = Prefs.all().keys.filter { it.startsWith("st_") }
        for (k in keys) Prefs.setLQuiet(k, 0)
    }
}

// ------------------------------------------------------------------------------------------------ cast

