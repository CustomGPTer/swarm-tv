package uk.jj.swarm.search

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import uk.jj.swarm.Db
import uk.jj.swarm.Magnet
import uk.jj.swarm.Prefs
import uk.jj.swarm.SourceRow
import uk.jj.swarm.engine.Scrape
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object Http {
    const val UA = "Mozilla/5.0 (Linux; Android 14; SM-S911B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private val base = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).build()

    private fun routed(fast: Boolean = false, redirects: Boolean = true): OkHttpClient? {
        val route = uk.jj.swarm.engine.Net.current() ?: return null
        if (!uk.jj.swarm.engine.Engine.networkAllowed()) return null
        return base.newBuilder().socketFactory(route.network.socketFactory)
            .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> {
                    if (uk.jj.swarm.engine.Net.current() != route) throw java.net.UnknownHostException("VPN route changed")
                    return route.network.getAllByName(hostname).toList().filter { route.ipv6 || it is java.net.Inet4Address }
                }
            }).followRedirects(redirects).followSslRedirects(false)
            .apply { if (fast) connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS) }
            .build()
    }

    private fun okhttp3.ResponseBody.bounded(limit: Long): ByteArray? {
        if (contentLength() > limit || source().request(limit + 1)) return null
        return source().readByteArray()
    }

    data class Resp(val code: Int, val body: String?, val url: String)

    fun get(url: String, fast: Boolean = false): Resp {
        val client = routed(fast) ?: return Resp(-1, null, url)
        return try {
        client.newCall(Request.Builder().url(url).header("User-Agent", UA).header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8").header("Accept-Language", "en-GB,en;q=0.9").build()).execute().use {
            Resp(it.code, it.body?.bounded(8_388_608)?.decodeToString(), it.request.url.toString())
        }
    } catch (e: Exception) { Resp(-1, null, url) }
    }

    fun text(url: String): String? = get(url).let { if (it.code in 200..299) it.body else null }

    fun bytes(url: String): ByteArray? {
        val client = routed() ?: return null
        return try {
        client.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute().use { if (it.isSuccessful) it.body?.bounded(8_388_608) else null }
    } catch (e: Exception) { null }
    }

    internal data class Download(val magnet: String? = null, val bytes: ByteArray? = null, val problem: String? = null)

    internal fun permitsDownloadRedirect(from: String, to: String): Boolean =
        !(from.startsWith("https:", true) && to.startsWith("http:", true))

    internal fun resolveDownload(url: String): Download {
        val client = routed(redirects = false) ?: return Download(problem = "Connect a VPN and check your network settings.")
        var address = url
        repeat(6) {
            if (address.startsWith("magnet:", true)) return Download(magnet = address.takeIf(uk.jj.swarm.Magnet::isLink))
            if (!uk.jj.swarm.engine.Engine.networkAllowed()) return Download(problem = "The protected connection changed.")
            val response = try { client.newCall(Request.Builder().url(address).header("User-Agent", UA).build()).execute() }
                catch (_: Exception) { return Download() }
            response.use {
                if (it.code in 300..399) {
                    val target = it.header("Location") ?: return Download()
                    val next = if (target.startsWith("magnet:", true)) target else it.request.url.resolve(target)?.toString() ?: return Download()
                    if (!permitsDownloadRedirect(it.request.url.toString(), next)) {
                        return Download(problem = "This download tried to switch from HTTPS to an insecure HTTP address.")
                    }
                    address = next
                } else {
                    if (!it.isSuccessful) return Download()
                    val bytes = it.body?.bounded(8_388_608) ?: return Download()
                    if (bytes.firstOrNull() == 'd'.code.toByte()) return Download(bytes = bytes)
                    return Download(magnet = uk.jj.swarm.Magnet.extract(String(bytes, 0, minOf(bytes.size, 16_384))))
                }
            }
        }
        return Download(magnet = address.takeIf(uk.jj.swarm.Magnet::isLink))
    }

}

interface Provider {
    val name: String
    fun search(q: String): List<Hit>
    fun query(q: String, fast: Boolean = false): Pair<List<Hit>, Int> = search(q) to 200
}

/** Internet Archive: public-domain and freely licensed films, music, books and software. */
class ArchiveProvider : Provider {
    override val name = "Internet Archive"
    override fun search(q: String): List<Hit> = query(q).first

    override fun query(q: String, fast: Boolean): Pair<List<Hit>, Int> {
        val query = (if (q.isBlank()) "" else "(${q.trim()}) AND ") + "format:\"Archive BitTorrent\""
        val sb = StringBuilder("https://archive.org/advancedsearch.php?q=").append(URLEncoder.encode(query, "UTF-8"))
        for (f in listOf("identifier", "title", "item_size", "publicdate", "btih", "mediatype")) sb.append("&fl%5B%5D=").append(f)
        sb.append(if (q.isBlank()) "&sort%5B%5D=publicdate+desc" else "&sort%5B%5D=downloads+desc").append("&rows=60&output=json")
        val response = Http.get(sb.toString(), fast)
        val body = response.body
        val valid = body != null && runCatching { JSONObject(body).getJSONObject("response").has("docs") }.getOrDefault(false)
        val code = if (response.code in 200..299 && !valid) 502 else response.code
        return (if (code in 200..299 && body != null) parse(body) else emptyList()) to code
    }

    companion object {
        fun parse(json: String): List<Hit> {
            val docs = try { JSONObject(json).getJSONObject("response").getJSONArray("docs") } catch (e: Exception) { return emptyList() }
            val out = ArrayList<Hit>()
            for (i in 0 until docs.length()) {
                val d = docs.getJSONObject(i)
                val id = d.optString("identifier"); if (id.isEmpty()) continue
                val title = str(d.opt("title")).ifBlank { id }
                val btih = str(d.opt("btih")).lowercase().takeIf { it.length == 40 }
                val cat = when (d.optString("mediatype")) { "movies" -> "Video"; "audio", "etree" -> "Audio"; "texts" -> "Books"; "software" -> "Software"; "image" -> "Images"; else -> "" }
                out += Hit(
                    "Internet Archive", title,
                    btih?.let { Magnet.build(it, title, listOf("http://bt1.archive.org:6969/announce", "http://bt2.archive.org:6969/announce")) },
                    "https://archive.org/download/$id/${id}_archive.torrent", btih, d.optLong("item_size", -1), -1, -1,
                    SiteReader.parseAge(d.optString("publicdate")), "https://archive.org/details/$id", cat, "Web seeded: always available",
                )
            }
            return out
        }

        private fun str(v: Any?): String = when (v) { null -> ""; is JSONArray -> if (v.length() > 0) v.optString(0) else ""; else -> v.toString() }
    }
}

/** Any source that speaks Torznab: Jackett, Prowlarr, or a site's own Torznab address. */
class TorznabProvider(private val row: SourceRow) : Provider {
    override val name = row.name
    val url: String get() = row.url
    override fun search(q: String): List<Hit> = query(q).first

    override fun query(q: String, fast: Boolean): Pair<List<Hit>, Int> {
        val response = Http.get(url(row.url, row.apikey, q), fast)
        val body = response.body
        val valid = body != null && !body.contains("<error", true) &&
            (body.contains("<rss", true) || body.contains("<feed", true))
        val protocolError = body?.takeIf { it.contains("<error", true) }
            ?.let { Jsoup.parse(it, "", Parser.xmlParser()).selectFirst("error")?.attr("code") }
        val code = when {
            response.code !in 200..299 -> response.code
            protocolError == "100" -> 401
            protocolError in setOf("101", "102") -> 403
            !valid -> 502
            else -> response.code
        }
        return (if (code in 200..299 && body != null) parse(body, row.name) else emptyList()) to code
    }

    companion object {
        fun url(base: String, key: String, q: String): String {
            var b = base.trim()
            if (!b.contains("?")) {
                val path = b.substringAfter("://").substringAfter('/', "")
                if (!path.trimEnd('/').endsWith("api")) b = b.trimEnd('/') + "/api"
            }
            val sep = if (b.contains("?")) "&" else "?"
            val sb = StringBuilder(b).append(sep).append("t=search&limit=100")
            if (key.isNotBlank() && !b.contains("apikey=")) sb.append("&apikey=").append(URLEncoder.encode(key.trim(), "UTF-8"))
            if (q.isNotBlank()) sb.append("&q=").append(URLEncoder.encode(q.trim(), "UTF-8"))
            return sb.toString()
        }

        fun parse(xml: String, source: String): List<Hit> {
            val doc = try { Jsoup.parse(xml, "", Parser.xmlParser()) } catch (e: Exception) { return emptyList() }
            val out = ArrayList<Hit>()
            for (item in doc.select("item")) {
                val attrs = HashMap<String, String>()
                for (c in item.children()) if (c.tagName().endsWith(":attr") || c.tagName() == "attr") attrs[c.attr("name").lowercase()] = c.attr("value")
                val title = item.selectFirst("> title")?.text()?.trim().orEmpty(); if (title.isEmpty()) continue
                val link = item.selectFirst("> link")?.text()?.trim().orEmpty()
                val guid = item.selectFirst("> guid")?.text()?.trim().orEmpty()
                val enc = item.selectFirst("> enclosure")
                val encUrl = enc?.attr("url").orEmpty()
                val magnet = attrs["magneturl"]?.takeIf { it.startsWith("magnet:", true) } ?: listOf(link, guid, encUrl).firstOrNull { it.startsWith("magnet:", true) }
                val torrent = listOf(encUrl, link).firstOrNull { it.startsWith("http", true) }
                val hash = attrs["infohash"]?.lowercase()?.takeIf { it.length == 40 } ?: magnet?.let { Magnet.hash(it) }
                val size = item.selectFirst("> size")?.text()?.trim()?.toLongOrNull() ?: attrs["size"]?.toLongOrNull() ?: enc?.attr("length")?.toLongOrNull() ?: -1
                val seeders = attrs["seeders"]?.toIntOrNull() ?: -1
                val leechers = attrs["leechers"]?.toIntOrNull() ?: attrs["peers"]?.toIntOrNull()?.let { p -> if (seeders >= 0) maxOf(0, p - seeders) else p } ?: -1
                val date = item.selectFirst("> pubDate")?.text()?.let { SiteReader.parseRfc822(it) } ?: 0
                val page = item.selectFirst("> comments")?.text()?.trim()?.takeIf { it.startsWith("http") } ?: guid.takeIf { it.startsWith("http") && it != torrent }
                val cat = attrs["category"]?.toIntOrNull()?.let { c -> when { c / 1000 == 2 || c / 1000 == 5 -> "Video"; c / 1000 == 3 -> "Audio"; c / 1000 == 7 || c / 1000 == 8 -> "Books"; c / 1000 == 1 || c == 4050 -> "Games"; c / 1000 == 4 -> "Software"; else -> "" } } ?: ""
                out += Hit(source, title, magnet ?: hash?.let { Magnet.build(it, title) }, torrent, hash, size, seeders, leechers, date, page, cat, files = attrs["files"]?.toIntOrNull() ?: -1)
            }
            return out
        }
    }
}

/** An ordinary website address the user added. Read with the generic [SiteReader]. */
class SiteProvider(private val row: SourceRow, private val ctx: Context?) : Provider {
    override val name = row.name
    val url: String get() = row.url
    override fun search(q: String): List<Hit> = query(q).first

    override fun query(q: String, fast: Boolean): Pair<List<Hit>, Int> {
        val address = row.url.replace("{query}", URLEncoder.encode(q.trim(), "UTF-8"))
        val response = Http.get(address, fast)
        val html = response.body
        if (response.code !in 200..299) return emptyList<Hit>() to response.code
        if (html == null || SiteReader.looksBlocked(response.code, html)) return emptyList<Hit>() to 502
        return SiteReader.parse(html, address, row.name).ifEmpty { SiteReader.listing(html, address, row.name) } to response.code
    }

    companion object {
        /** Finds the download link on one result's own page. Null when the page shows none without being tapped. */
        fun resolve(ctx: Context?, h: Hit): Hit? {
            val page = h.page ?: return null
            fun read(html: String) = SiteReader.detail(html, page, h.title, h.source)
            val plain = Http.get(page)
            if (!SiteReader.looksBlocked(plain.code, plain.body)) plain.body?.let { read(it) }?.let { return keep(h, it) }
            return null
        }

        private fun keep(from: Hit, d: Hit) = d.copy(size = if (from.size > 0) from.size else d.size, seeders = maxOf(from.seeders, d.seeders),
            leechers = maxOf(from.leechers, d.leechers), published = if (from.published > 0) from.published else d.published, category = from.category)
    }
}

object Search {
    /** Open catalogues that ship with the app: name to a one-line description. */
    val BUILT_IN = listOf(
        "Internet Archive" to "Public-domain and freely licensed films, music, books and software",
        "Linux Tracker" to "Linux and other open-source system downloads",
    )
    const val LINUX_TRACKER_URL = "https://linuxtracker.org/torrents/?q={query}"
    private val LINUX_TRACKER = SourceRow(-2, "site", "Linux Tracker", LINUX_TRACKER_URL, "", true)

    fun builtInEnabled(name: String) = Prefs.getB("src_" + name, true)

    /** Every switched-on source. Swarm TV leaves out any the last health check found dead, unless [includeDead]. */
    fun providers(ctx: Context, includeDead: Boolean = false): List<Provider> {
        val out = ArrayList<Provider>()
        if (builtInEnabled("Internet Archive")) out += ArchiveProvider()
        if (builtInEnabled("Linux Tracker")) out += SiteProvider(LINUX_TRACKER, ctx)
        for (s in Db.get(ctx).sources()) if (s.enabled) out += if (s.type == "torznab") TorznabProvider(s) else SiteProvider(s, ctx)
        if (includeDead) return out
        SourceHealth.init(ctx)
        return out.filter { !SourceHealth.isDead(it) }.ifEmpty { out }   // never leave a search with nothing to ask
    }

    enum class Hold(val message: String) {
        OFFLINE("No internet connection"), VPN("Connect a VPN to search"), POLICY("Search is paused by your network settings"),
    }
    data class Outcome(val hits: List<Hit>, val answered: Int, val total: Int, val hold: Hold? = null)

    fun networkHold(): Hold? = when {
        !uk.jj.swarm.engine.Net.connected -> Hold.OFFLINE
        uk.jj.swarm.engine.VpnGuard.blocking() -> Hold.VPN
        !uk.jj.swarm.engine.Engine.networkAllowed() -> Hold.POLICY
        else -> null
    }

    suspend fun all(ctx: Context, q: String, onPartial: (List<Hit>, done: Int, total: Int) -> Unit): List<Hit> =
        run(ctx, q, onPartial).hits

    suspend fun run(ctx: Context, q: String, onPartial: (List<Hit>, done: Int, total: Int) -> Unit): Outcome = coroutineScope {
        networkHold()?.let { return@coroutineScope Outcome(emptyList(), 0, 0, it) }
        val providers = providers(ctx)
        val merged = LinkedHashMap<String, Hit>()
        var done = 0
        var answered = 0
        onPartial(emptyList(), 0, providers.size)
        providers.map { provider ->
            async(Dispatchers.IO) {
                val (hits, status) = withTimeoutOrNull(70_000) {
                    try { provider.query(q) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { emptyList<Hit>() to -1 }
                } ?: (emptyList<Hit>() to -1)
                synchronized(merged) {
                    for (hit in hits) {
                        val previous = merged[hit.key]
                        if (previous == null || hit.seeders > previous.seeders) merged[hit.key] = hit
                    }
                    if (status in 200..299) answered++
                    done++
                    onPartial(merged.values.toList(), done, providers.size)
                }
            }
        }.awaitAll()
        Outcome(merged.values.toList(), answered, providers.size, networkHold())
    }

    fun indexHit(row: uk.jj.swarm.DhtRow) = Hit("DHT", row.name,
        uk.jj.swarm.Magnet.build(row.hash, row.name), null, row.hash, row.size, row.seeders, row.leechers,
        row.firstSeen, null, row.kind, files = row.nfiles)

    /** Fills in live seeders / leechers from public trackers for hits that have a hash. */
    suspend fun live(hits: List<Hit>): Map<String, Scrape.SL> = withContext(Dispatchers.IO) {
        val hashes = hits.mapNotNull { it.hash }.distinct().take(140)
        if (hashes.isEmpty()) emptyMap() else try { Scrape.scrape(hashes, Prefs.trackerList()) } catch (e: Exception) { emptyMap() }
    }

    /** The type used by the filters: what the source said, else a guess from the name. */
    fun categoryOf(h: Hit): String = h.category.takeIf { it.isNotBlank() && it in uk.jj.swarm.Kind.TYPES } ?: uk.jj.swarm.Kind.categoryOfTitle(h.title)
}

/** RSS / Atom feeds that carry magnet links or .torrent enclosures. */
object Rss {
    data class Item(val title: String, val link: String, val date: Long)

    internal fun checkedItems(xml: String, baseUrl: String): List<Item>? {
        // Jsoup intentionally recovers malformed documents. A feed check needs a valid XML envelope first.
        val valid = runCatching {
            val reader = android.util.Xml.newPullParser()
            reader.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            reader.setInput(java.io.StringReader(xml))
            var root: String? = null
            var channel = false
            var closed = false
            while (reader.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                when (reader.eventType) {
                    org.xmlpull.v1.XmlPullParser.START_TAG -> {
                        val name = reader.name.substringAfter(':')
                        if (reader.depth == 1) {
                            if (root != null || name !in setOf("rss", "feed", "RDF")) return@runCatching false
                            root = name
                        }
                        if (reader.depth == 2 && name == "channel") channel = true
                    }
                    org.xmlpull.v1.XmlPullParser.END_TAG -> if (reader.depth == 1) closed = true
                    org.xmlpull.v1.XmlPullParser.TEXT -> if (reader.depth == 0 && !reader.isWhitespace) return@runCatching false
                }
            }
            closed && (root == "feed" || (root != null && channel))
        }.getOrDefault(false)
        return if (valid) parse(xml, baseUrl) else null
    }

    fun parse(xml: String, baseUrl: String = ""): List<Item> {
        val doc = try { Jsoup.parse(xml, baseUrl, Parser.xmlParser()) } catch (e: Exception) { return emptyList() }
        val base = baseUrl.toHttpUrlOrNull()
        fun webAddress(raw: String): String? {
            val value = raw.trim()
            if (value.isBlank()) return null
            if (value.toHttpUrlOrNull() != null) return value
            return base?.resolve(value)?.toString()
        }
        fun torrentAddress(url: String): Boolean = url.toHttpUrlOrNull()?.encodedPath?.endsWith(".torrent", true) == true
        val out = ArrayList<Item>()
        for (entry in doc.select("item, entry")) {
            val title = entry.selectFirst("> title")?.text()?.trim().orEmpty()
            if (title.isEmpty()) continue
            val links = entry.select("> link")
            val enclosures = entry.select("> enclosure").map { it.attr("url") to it.attr("type") } +
                links.filter { it.attr("rel").equals("enclosure", true) }.map { it.attr("href") to it.attr("type") }
            val guid = entry.selectFirst("> guid")?.text()?.trim()
                ?.takeIf { Magnet.isLink(it) || it.toHttpUrlOrNull() != null }
            val otherLinks = links.filterNot { it.attr("rel").equals("enclosure", true) }
                .flatMap { listOf(it.attr("href"), it.text()) } + listOfNotNull(guid)
            val labelledMagnets = entry.children().mapNotNull {
                when {
                    it.tagName().endsWith("magnetURI", true) -> it.text()
                    it.tagName().endsWith(":attr", true) && it.attr("name").equals("magneturl", true) -> it.attr("value")
                    else -> null
                }
            }
            val magnet = (labelledMagnets + enclosures.map { it.first } + otherLinks)
                .asSequence().map(String::trim).firstOrNull(Magnet::isLink)
            val enclosure = enclosures.asSequence().mapNotNull { (raw, type) ->
                webAddress(raw)?.takeIf { url ->
                    torrentAddress(url) || type.substringBefore(';').trim().lowercase() in
                        setOf("", "application/x-bittorrent", "application/bittorrent", "application/octet-stream")
                }
            }.firstOrNull()
            val addresses = otherLinks.mapNotNull(::webAddress)
            val link = magnet ?: enclosure ?: addresses.firstOrNull(::torrentAddress) ?: addresses.firstOrNull() ?: continue
            val date = (entry.selectFirst("> pubDate") ?: entry.selectFirst("> updated") ?: entry.selectFirst("> published"))
                ?.text()?.let(SiteReader::parseRfc822) ?: 0
            out += Item(title, link, date)
        }
        return out
    }

    /** Empty filter matches everything. Words must all appear; a filter wrapped in slashes is a regular expression. */
    fun matches(filter: String, title: String): Boolean {
        val f = filter.trim()
        if (f.isEmpty()) return true
        if (f.length > 2 && f.startsWith("/") && f.endsWith("/")) return try { Regex(f.substring(1, f.length - 1), RegexOption.IGNORE_CASE).containsMatchIn(title) } catch (e: Exception) { false }
        val t = title.lowercase()
        return f.lowercase().split(Regex("\\s+")).all { w -> if (w.startsWith("-") && w.length > 1) !t.contains(w.substring(1)) else t.contains(w) }
    }
}
