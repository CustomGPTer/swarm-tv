package uk.jj.swarm

import java.net.HttpURLConnection
import java.net.URL

/** The update check against torusapps.com's signed catalogue: which version is newest and exactly which file it is. Sends nothing about the user. */
object TorusUpdate {
    const val SLUG = "swarm-tv"
    private const val HOME = "https://torusapps.com/"
    private const val CATALOGUE = "https://torusapps.com/catalogue.json"
    private const val KEY = "w0UBOBm/Y9AEHf0UmYVuuedWubQzc2T6RRHzhpZuSYM="

    data class Entry(val version: String, val code: Long, val url: String, val size: Long, val sha256: String, val signer: String)

    /** Reads and checks the signed catalogue; null if it can't be read or the seal is wrong. */
    fun latestEntryNow(): Entry? =
        runCatching {
            val body = get(CATALOGUE)
            val sig = android.util.Base64.decode(String(get("$CATALOGUE.sig"), Charsets.US_ASCII).trim(), android.util.Base64.DEFAULT)
            val key = android.util.Base64.decode(KEY, android.util.Base64.DEFAULT)
            if (!Ed25519Verify.verify(key, body, sig)) return@runCatching null
            val apps = org.json.JSONObject(String(body, Charsets.UTF_8)).getJSONArray("apps")
            val a = (0 until apps.length()).map { apps.getJSONObject(it) }.firstOrNull { it.optString("id") == SLUG } ?: return@runCatching null
            val f = a.getJSONArray("files").getJSONObject(0)
            val url = f.getString("url")
            require(url.startsWith(HOME))   // only ever download from torusapps.com
            Entry(a.getString("version"), a.optLong("version_code"), url, f.getLong("size"), f.getString("sha256").lowercase(), a.optString("signer_sha256").lowercase())
        }.getOrNull()

    /** Downloads [url] into [to], reporting progress from 0 to 1. */
    fun download(url: String, to: java.io.File, progress: (Float) -> Unit) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        try {
            check(c.responseCode == 200)
            val total = c.contentLengthLong.coerceAtLeast(1)
            var done = 0L; var last = 0L
            c.inputStream.use { inp -> to.outputStream().use { out ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (done - last > 512 * 1024) { last = done; progress((done.toFloat() / total).coerceAtMost(1f)) }
                }
            } }
            progress(1f)
        } finally { c.disconnect() }
    }

    private fun get(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        try {
            check(c.responseCode == 200)
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }
}
