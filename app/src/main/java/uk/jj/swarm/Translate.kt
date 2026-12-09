package uk.jj.swarm

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import uk.jj.dhtcrawler.NativeTranslator
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Works out which language a torrent name is written in, from the characters it uses. */
object TitleScript {
    /** Returns "ru", "zh", "ja" or "" (nothing to translate). */
    fun detect(title: String): String {
        var cyr = 0; var kana = 0; var han = 0; var hangul = 0
        for (ch in title) {
            val c = ch.code
            when {
                c in 0x0400..0x04FF -> cyr++
                c in 0x3040..0x30FF || c in 0x31F0..0x31FF || c in 0xFF66..0xFF9D -> kana++
                c in 0x4E00..0x9FFF || c in 0x3400..0x4DBF || c in 0xF900..0xFAFF -> han++
                c in 0xAC00..0xD7AF -> hangul++
            }
        }
        return when {
            kana >= 1 && kana + han >= 2 -> "ja"
            hangul >= 2 -> ""
            han >= 2 -> "zh"
            cyr >= 3 -> "ru"
            else -> ""
        }
    }

    /** Torrent names often use dots or underscores instead of spaces; spaces translate far better. */
    fun prepare(title: String): String {
        var t = title.take(300)
        if (t.count { it == ' ' } < 2) t = t.replace(Regex("(?<=\\p{L})[._]+(?=\\p{L})"), " ").replace(Regex("(?<=\\p{L})[._]+(?=\\d)|(?<=\\d)[._]+(?=\\p{L})"), " ")
        return t.replace('_', ' ').replace(Regex("\\s+"), " ").trim()
    }

    /** Keeps a translation only when it is real English text that differs from the original. */
    fun accept(source: String, english: String): String {
        val e = english.replace(Regex("\\s+"), " ").trim().take(400)
        if (e.isEmpty() || e.equals(source.trim(), true)) return ""
        return if (detect(e).isEmpty()) e else ""
    }
}

/** Mozilla's Firefox translation language packs (the same ones DHT Crawler uses), downloaded once and checked by SHA-256. */
object TranslationPacks {
    data class PackFile(val name: String, val url: String, val sha256: String, val size: Long)
    data class Pack(val lang: String, val label: String, val files: List<PackFile>) {
        val bytes get() = files.sumOf { it.size }
        val model get() = files.first { it.name.startsWith("model") }
        val lex get() = files.first { it.name.startsWith("lex") }
        val vocab get() = files.first { it.name.startsWith("vocab") }
    }
    private const val CDN = "https://firefox-settings-attachments.cdn.mozilla.net/main-workspace/translations-models/"
    val packs = listOf(
        Pack("ru", "Russian", listOf(
            PackFile("model.ruen.intgemm.alphas.bin", CDN + "20260901210056--9781ee2a-d15e-4fe8-893d-687193373fff--37b65106-c6cd-4ed2-a28e-3acd72725429.bin", "aa0efa194b3dbd2da129ba0b8db8ef139126cb0914e57072f62061294746f1e2", 31_561_787),
            PackFile("lex.50.50.ruen.s2t.bin", CDN + "20260901210100--fd808a7b-0081-427d-83a5-7043bdd97a87--215ca362-0436-495d-b89d-542187b696cb.bin", "c944e753f298bbdf6506388de7257fb48cbd12c83e2807e2c284fc323771895b", 4_397_908),
            PackFile("vocab.ruen.spm", CDN + "20260901210058--222363ca-4a98-48a9-9162-65acdffc2572--ba370dc8-709d-42cd-b68c-83b912bd3e38.spm", "de8af5f87e231ee4016cec4bb482e6b584cb1ca34dcb624fc7b8398f25bb35df", 952_371))),
        Pack("zh", "Chinese", listOf(
            PackFile("model.zhen.intgemm.alphas.bin", CDN + "715efbde-c974-4696-981a-83c0c5f82ad5.bin", "5cd149601802fc8a18124a1c1306144dbbedc058630c4ddb2d53aa76fa9c7c06", 43_977_787),
            PackFile("lex.50.50.zhen.s2t.bin", CDN + "ae5f53d2-59ec-4aad-944d-999e50d6a65c.bin", "8524dd4c93ffd7f0ae7be32f77a7c14fea7cdbbebe34ea6ad0ec368d5ddd8b13", 9_219_192),
            PackFile("vocab.zhen.spm", CDN + "17ff5d42-6d4c-42f8-ad3c-b8042b5bafa7.spm", "dff594318ab7d8b7b60b844ab98ebe6b932ae8045fab15235404c787715965b3", 1_359_697))),
        Pack("ja", "Japanese", listOf(
            PackFile("model.jaen.intgemm.alphas.bin", CDN + "2b066368-11b5-4cee-92e8-e6156b334f80.bin", "3a603e20bfe1be86071913f9e23ab5129075bc0a8490151020ac4821e4f17302", 43_977_787),
            PackFile("lex.50.50.jaen.s2t.bin", CDN + "4e6b3270-8a2f-491d-b717-f99749328622.bin", "525f412f0d210536c2933c78ae395fa0bf2b5ee6cc5dda61ebc2e79410ebaee4", 9_348_172),
            PackFile("vocab.jaen.spm", CDN + "6f4898e3-ebaa-4a79-a1af-93a4f65b96fa.spm", "5cb217758bae05877bb3f0c2f612e4e7c1e4cb03c10db11f4a47098d7ae62919", 1_443_222))))

    fun pack(lang: String) = packs.first { it.lang == lang }
    fun dir(c: Context, lang: String) = File(c.noBackupFilesDir, "translation/$lang")
    fun file(c: Context, lang: String, f: PackFile) = File(dir(c, lang), f.name)
    /** A pack counts as installed only once every file has been checked; the marker is written last. */
    fun installed(c: Context, lang: String) = File(dir(c, lang), "verified").isFile && pack(lang).files.all { file(c, lang, it).length() == it.size }
    fun installedLangs(c: Context) = packs.map { it.lang }.filter { installed(c, it) }
    fun remove(c: Context, lang: String) { Translator.release(lang); dir(c, lang).deleteRecursively() }

    /** Downloads and checks one pack. [progress] gets (done, total) bytes from the download thread. */
    fun download(c: Context, lang: String, cancelled: AtomicBoolean, progress: (Long, Long) -> Unit) {
        val p = pack(lang); val d = dir(c, lang); d.mkdirs(); File(d, "verified").delete()
        var done = 0L
        for (f in p.files) {
            val target = file(c, lang, f)
            if (target.length() == f.size && sha256(target) == f.sha256) { done += f.size; progress(done, p.bytes); continue }
            val part = File(d, f.name + ".part"); part.delete()
            val conn = (uk.jj.swarm.engine.Net.current()?.network ?: error("VPN required")).openConnection(URL(f.url), java.net.Proxy.NO_PROXY) as HttpURLConnection
            conn.connectTimeout = 20_000; conn.readTimeout = 30_000; conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Swarm TV")
            try {
                if (conn.responseCode != 200) error("The language pack server answered ${conn.responseCode}.")
                val md = MessageDigest.getInstance("SHA-256"); var got = 0L
                conn.inputStream.use { input -> part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled.get()) throw java.util.concurrent.CancellationException()
                        val n = input.read(buf); if (n < 0) break
                        got += n; if (got > f.size) error("The language pack is larger than expected.")
                        md.update(buf, 0, n); out.write(buf, 0, n); progress(done + got, p.bytes)
                    }
                } }
                val hash = md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                if (got != f.size || hash != f.sha256) { part.delete(); error("The download did not pass its safety check. Please try again.") }
                target.delete(); if (!part.renameTo(target)) error("Could not save the language pack.")
                done += f.size
            } finally { conn.disconnect(); if (!target.isFile) part.delete() }
        }
        File(d, "verified").writeText("ok")
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(64 * 1024); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

/**
 * Translates Russian, Chinese and Japanese titles to English on the phone, with Mozilla's open-source engine.
 * One background thread does all the work, with one language engine loaded at a time (freed after two idle minutes).
 * Search results are translated as they arrive (and remembered); the DHT index is worked through in small batches,
 * so a search never waits long behind it.
 */
object Translator {
    private val exec = ScheduledThreadPoolExecutor(1) { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "translator") }
    private var lang = ""; private var handle = 0L; @Volatile private var lastUse = 0L
    private val indexQueued = AtomicBoolean(false)
    /** A line for the Settings page: what the translator is doing now, or empty. */
    val status = MutableStateFlow("")
    /** Bumps whenever the DHT index gains English titles, so the DHT tab can refresh. */
    val indexTick = MutableStateFlow(0)
    private const val BATCH = 16

    fun on(c: Context) = Prefs.translate && NativeTranslator.supported && TranslationPacks.installedLangs(c).isNotEmpty()

    /** Runs on the translator thread only. */
    private fun engine(c: Context, l: String): Long {
        lastUse = System.currentTimeMillis()
        if (lang == l && handle != 0L) return handle
        if (handle != 0L) { try { NativeTranslator.free(handle) } catch (_: Throwable) { }; handle = 0L; lang = "" }
        val p = TranslationPacks.pack(l)
        handle = NativeTranslator.load(TranslationPacks.file(c, l, p.model).path, TranslationPacks.file(c, l, p.lex).path, TranslationPacks.file(c, l, p.vocab).path)
        lang = l
        exec.schedule({ freeIfIdle() }, 125, TimeUnit.SECONDS)
        return handle
    }

    private fun freeIfIdle() {
        if (handle != 0L && System.currentTimeMillis() - lastUse >= 120_000) { try { NativeTranslator.free(handle) } catch (_: Throwable) { }; handle = 0L; lang = "" }
        else if (handle != 0L) exec.schedule({ freeIfIdle() }, 60, TimeUnit.SECONDS)
    }

    /** Frees the engine for a language that is being removed. */
    fun release(l: String) {
        exec.submit { if (lang == l && handle != 0L) { try { NativeTranslator.free(handle) } catch (_: Throwable) { }; handle = 0L; lang = "" } }.get()
    }

    /** Translates one batch of titles of one language; titles that fail come back empty. Translator thread only. */
    private fun run(c: Context, l: String, titles: List<String>): List<String> {
        val src = titles.map { TitleScript.prepare(it) }
        val out = try {
            NativeTranslator.translate(engine(c, l), src.map { it.toByteArray(Charsets.UTF_8) }.toTypedArray()).map { String(it, Charsets.UTF_8) }
        } catch (_: Throwable) { List(src.size) { "" } }
        return src.indices.map { TitleScript.accept(src[it], out.getOrElse(it) { "" }) }
    }

    /**
     * English for each title that needs it, from the saved results first. Titles in a language with no pack, or with
     * nothing to translate, are left out of the answer.
     */
    suspend fun titles(c: Context, titles: Collection<String>): Map<String, String> {
        if (!on(c)) return emptyMap()
        val langs = TranslationPacks.installedLangs(c).toSet()
        val want = titles.distinct().mapNotNull { t -> TitleScript.detect(t).takeIf { it in langs }?.let { t to it } }
        if (want.isEmpty()) return emptyMap()
        return suspendCancellableCoroutine { cont ->
            val f = exec.submit {
                val db = Db.get(c)
                val out = HashMap(db.trGet(want.map { it.first }))
                val fresh = HashMap<String, String>()
                for ((l, group) in want.filter { it.first !in out }.groupBy { it.second }) {
                    for (chunk in group.chunked(BATCH)) {
                        if (cont.isCancelled) return@submit
                        val en = run(c, l, chunk.map { it.first })
                        chunk.forEachIndexed { i, (t, _) -> fresh[t] = en[i] }
                    }
                }
                if (fresh.isNotEmpty()) db.trPut(fresh)
                out.putAll(fresh)
                if (cont.isActive) cont.resume(out.filterValues { it.isNotEmpty() })
            }
            cont.invokeOnCancellation { f.cancel(false) }
        }
    }

    private fun paused(c: Context): Boolean {
        val pm = c.getSystemService(PowerManager::class.java)
        val bm = c.getSystemService(BatteryManager::class.java)
        val charging = bm?.isCharging == true
        return !charging && (pm?.isPowerSaveMode == true || (bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100) in 0..14)
    }

    /**
     * Labels new DHT index entries with their type and language, then translates the foreign ones.
     * Called when Swarm opens and whenever the crawler adds entries. Each batch is queued separately.
     */
    fun kickIndex(context: Context) {
        val c = context.applicationContext
        if (!indexQueued.compareAndSet(false, true)) return
        exec.execute { indexStep(c, 0) }
    }

    private fun indexStep(c: Context, done: Int) {
        var again = false; var n = done
        try {
            val db = Db.get(c)
            val raw = db.dhtUnlabelled(400)
            if (raw.isNotEmpty()) {
                db.dhtSetLabels(raw.map { (id, name, files) ->
                    val list = files.lines().filter { it.isNotBlank() }.map { l -> l.substringBefore('\t') to (l.substringAfter('\t', "0").toLongOrNull() ?: 0L) }
                    Triple(id, Kind.category(name, list), TitleScript.detect(name))
                })
                again = true
            } else if (on(c)) {
                if (paused(c)) { status.value = "Translation is waiting for Battery Saver to end or for charging." }
                else for (l in TranslationPacks.installedLangs(c)) {
                    val rows = db.dhtUntranslated(l, BATCH); if (rows.isEmpty()) continue
                    val en = run(c, l, rows.map { it.second })
                    db.dhtSetEnglish(rows.indices.map { rows[it].first to en[it] })
                    n += rows.size; again = true
                    status.value = String.format(Locale.UK, "Translating %s titles in your DHT index · %,d done", TranslationPacks.pack(l).label, n)
                    if (n % 160 < BATCH) indexTick.value++
                    break
                }
            }
        } catch (_: Throwable) { status.value = "Translation paused after an error. It will try again later."; again = false }
        if (again) exec.execute { indexStep(c, n) }
        else { indexQueued.set(false); if (n > done || n > 0) indexTick.value++; if (!status.value.startsWith("Translation is waiting") && !status.value.startsWith("Translation paused")) status.value = "" }
    }
}
