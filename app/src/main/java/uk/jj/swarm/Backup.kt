package uk.jj.swarm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import uk.jj.swarm.engine.Engine
import java.net.URI
import java.net.URLDecoder

internal object Backup {
    const val MAX_BYTES = 8 * 1024 * 1024
    private val booleanPrefs = setOf("wifiOnly", "autoSort", "privateDownloads", "sequentialDefault", "addTrackers",
        "seedWifiOnly", "altOn", "altSched", "autoRemove", "safety", "adultFilter", "autoShutdown", "schedOn",
        "chargingOnly", "translate", "bgVideo", "autoPip", "resumeMusic", "keepSearchHistory",
        "src_Internet Archive", "src_Linux Tracker")
    private val integerPrefs = mapOf(
        "theme" to 0..2, "encryption" to 0..2, "seedMode" to 0..2, "crawlMode" to 0..2,
        "dhtLevel" to 0..8, "maxConnections" to 1..2000, "batterySaver" to 0..100,
        "dlLimitKb" to 0..1000000, "ulLimitKb" to 0..1000000, "activeLimit" to 0..1000,
        "dataCapMb" to 0..100000, "port" to 0..65535, "seedHours" to 0..10000, "altDlKb" to 0..1000000,
        "altUlKb" to 0..1000000, "altStart" to 0..23, "altEnd" to 0..23, "minFreeMb" to 0..1000000,
        "schedStart" to 0..23, "schedEnd" to 0..23, "indexMax" to 0..5000000,
    )
    private val filterPrefs = setOf("filter_search", "filter_dht")
    private val portablePrefs = booleanPrefs + integerPrefs.keys + filterPrefs + "seedRatio"

    fun export(ctx: Context): String {
        val db = Db.get(ctx)
        val root = JSONObject().put("app", "Swarm TV").put("version", 2)
        root.put("settings", JSONObject(Prefs.all().filterKeys { it in portablePrefs }))
        val rows = db.torrents()
        val magnets = rows.mapNotNull { Engine.magnetOf(it.hash)?.let(::portableMagnet) }
        root.put("torrents", JSONArray((magnets + db.pendingBackups(10000)).distinct()))
        root.put("unavailableTorrentLinks", rows.size - magnets.size)
        root.put("sources", JSONArray(db.sources().mapNotNull { row ->
            endpoint(row.url, row.type == "site")?.let { url ->
                val review = row.review || row.apikey.isNotBlank() || url != row.url
                JSONObject().put("type", row.type).put("name", row.name).put("url", url)
                    .put("enabled", row.enabled && !review).put("review", review)
            }
        }))
        root.put("feeds", JSONArray(db.feeds().mapNotNull { row ->
            endpoint(row.url, false)?.let { url ->
                val review = row.review || url != row.url
                JSONObject().put("name", row.name).put("url", url).put("filter", row.filter)
                    .put("auto", row.auto && !review).put("review", review)
            }
        }))
        root.put("watch", JSONArray(db.watches().map { row ->
            JSONObject().put("query", row.query).put("filters", row.filter.toJson()).put("dht", row.dht)
        }))
        return root.toString(2).also { parse(it) }
    }

    @Synchronized fun restore(ctx: Context, text: String): String {
        val draft = try { parse(text) } catch (_: Exception) { return "Could not read that file. Check the backup format and version." }
        val db = Db.get(ctx)
        try {
            db.transaction {
                val sources = db.sources().mapTo(mutableSetOf()) { it.url }
                val feeds = db.feeds().mapTo(mutableSetOf()) { it.url }
                val watches = db.watches().mapTo(mutableSetOf(), ::watchIdentity)
                for (s in draft.sources) if (sources.add(s.url)) db.addSource(s.type, s.name, s.url, "", s.enabled, s.review)
                for (f in draft.feeds) if (feeds.add(f.url)) db.addFeed(f.name, f.url, f.filter, f.auto, f.review)
                for (w in draft.watches) if (watches.add(watchIdentity(w))) db.addWatch(w.query, w.filter, w.dht)
                for (magnet in draft.magnets) db.enqueueBackup(magnet)
                if (draft.settings.isNotEmpty()) {
                    val previous = db.stagedSettings()?.let { preferences(JSONObject(it)) }.orEmpty()
                    db.stageSettings(JSONObject(previous + draft.settings).toString())
                }
            }
        } catch (_: Exception) {
            return "Could not restore the backup. Your previous data was kept."
        }
        if (!applyPendingSettings(ctx)) return "Backup imported. Settings will be applied when storage is writable."
        return buildString {
            append("Backup imported.")
            if (draft.magnets.isNotEmpty()) append(" ${draft.magnets.size} torrent links will be queued when storage is ready.")
            val review = draft.sources.count { it.review } + draft.feeds.count { it.review }
            if (review > 0) append(" Review the marked sources and feeds before using them.")
        }
    }

    @Synchronized fun applyPendingSettings(ctx: Context): Boolean = runCatching {
        val db = Db.get(ctx)
        val pending = db.stagedSettings() ?: return true
        Prefs.commitBackup(preferences(JSONObject(pending)))
        Prefs.refreshBackup()
        db.completeSettings()
    }.isSuccess

    private fun watchIdentity(row: WatchRow) = Triple(row.query, row.filter, row.dht)

    private data class Draft(val settings: Map<String, Any>, val sources: List<SourceRow>, val feeds: List<RssRow>,
                             val watches: List<WatchRow>, val magnets: List<String>)

    private fun parse(text: String): Draft {
        require(text.length <= MAX_BYTES && text.encodeToByteArray().size <= MAX_BYTES)
        val root = JSONObject(text)
        require(root.getString("app") in setOf("Swarm TV", "Swarm Pro", "Swarm"))
        require(!root.has("version") || (root.get("version") is Int && root.getInt("version") in 1..2))
        val settings = if (root.has("settings")) preferences(root.getJSONObject("settings")) else emptyMap()
        val sources = root.entries("sources").mapNotNull {
            val row = it as JSONObject
            val type = row.string("type", 20)
            require(type == "site" || type == "torznab")
            val name = row.string("name", MAX_BYTES)
            val original = row.string("url", MAX_BYTES)
            val url = checkedEndpoint(original, type == "site")
            val review = row.boolean("review", false) || original != url || row.optString("apikey").isNotBlank()
            url?.let { SourceRow(0, type, name, it, "", row.boolean("enabled", true) && !review, review) }
        }
        val feeds = root.entries("feeds").mapNotNull {
            val row = it as JSONObject
            val name = row.string("name", MAX_BYTES)
            val original = row.string("url", MAX_BYTES)
            val url = checkedEndpoint(original, false)
            val filter = row.string("filter", MAX_BYTES, "")
            val auto = row.boolean("auto", false)
            val review = row.boolean("review", false) || original != url
            url?.let { RssRow(0, name, it, filter, auto && !review, 0, review) }
        }
        val watches = root.entries("watch").map {
            if (it is String) {
                require(it.isNotBlank())
                WatchRow(0, it, 0, "")
            } else {
                val row = it as JSONObject
                WatchRow(0, row.string("query", MAX_BYTES), 0, "", filter(row.string("filters", MAX_BYTES, "")), row.boolean("dht", true))
            }
        }
        return Draft(settings, sources, feeds, watches, root.entries("torrents").map {
            require(it is String && it.length <= 8192)
            requireNotNull(portableMagnet(it))
        }.distinct())
    }

    private fun preferences(json: JSONObject): Map<String, Any> = buildMap {
        for (key in json.keys()) {
            if (key !in portablePrefs) continue
            val value = json.get(key)
            when {
                key in booleanPrefs -> { require(value is Boolean); put(key, value) }
                key in integerPrefs -> {
                    require(value is Int && value in integerPrefs.getValue(key))
                    put(key, value)
                }
                key in filterPrefs -> { require(value is String); put(key, filter(value).toJson()) }
                key == "seedRatio" -> {
                    require(value is Number && value.toDouble() in 0.0..100.0)
                    put(key, value.toFloat())
                }
            }
        }
    }

    private fun filter(value: String): Filter {
        if (value.isBlank()) return Filter()
        val parsed = JSONObject(value)
        for ((key, last) in mapOf("min" to Filter.SIZES.lastIndex, "max" to Filter.SIZES.lastIndex,
            "age" to Filter.AGES.lastIndex, "seeds" to Filter.SEEDS.lastIndex)) {
            if (parsed.has(key)) require(parsed.get(key).let { it is Int && it in 0..last })
        }
        for (key in listOf("type", "quality", "exclude")) if (parsed.has(key)) require(parsed.get(key) is String)
        return Filter.fromJson(value).also { require(it.minSize <= it.maxSize) }
    }

    private fun checkedEndpoint(raw: String, template: Boolean): String? {
        val uri = URI(raw.replace("{query}", "swarmtvquery"))
        require(uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank())
        return endpoint(raw, template)
    }

    private fun endpoint(raw: String, template: Boolean): String? = runCatching {
        val uri = URI(raw.replace("{query}", "swarmtvquery"))
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) {
            return@runCatching null
        }
        val rawPath = uri.path.orEmpty()
        val sensitive = Regex("(?i)(?:^|/)(?:token|apikey|passkey|secret|auth|password)(?:/|=)|[A-Za-z0-9_-]{32,}")
        val path = if (sensitive.containsMatchIn(rawPath)) "/" else rawPath
        val publicFields = uri.rawQuery.orEmpty().split('&').filter { field ->
            val key = field.substringBefore('=').lowercase()
            val value = field.substringAfter('=', "")
            val publicCategory = value.matches(Regex("[0-9]{1,6}")) || value.lowercase() in
                setOf("linux", "software", "audio", "video", "books", "music", "movies", "games", "all")
            (template && value == "swarmtvquery" && key in setOf("q", "query", "search", "s", "term", "keyword")) ||
                (key in setOf("category", "cat") && publicCategory)
        }
        val safe = URI(uri.scheme, null, uri.host, uri.port, path, null, null).toASCIIString()
        (safe + if (publicFields.isEmpty()) "" else publicFields.joinToString("&", "?")).replace("swarmtvquery", "{query}")

    }.getOrNull()

    private fun portableMagnet(input: String): String? {
        if (!Magnet.isLink(input)) return null
        val topics = input.substringAfter('?').split('&').mapNotNull {
            val decoded = runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() ?: return@mapNotNull null
            val topic = decoded.substringAfter('=', "").lowercase()
            if (decoded.substringBefore('=').equals("xt", true) && Magnet.isLink("magnet:?xt=$topic")) "xt=$topic" else null
        }.distinct()
        val name = Magnet.name(input)?.take(256)
        return "magnet:?" + topics.joinToString("&") +
            if (name.isNullOrBlank()) "" else "&dn=" + java.net.URLEncoder.encode(name, "UTF-8")
    }

    private fun JSONObject.entries(key: String): List<Any> {
        if (!has(key)) return emptyList()
        val array = getJSONArray(key)
        require(array.length() <= 10000)
        return List(array.length()) { array.get(it) }
    }

    private fun JSONObject.string(key: String, max: Int, default: String? = null): String {
        if (!has(key) && default != null) return default
        val value = get(key)
        require(value is String && value.length <= max && (default != null || value.isNotBlank()))
        return value
    }

    private fun JSONObject.boolean(key: String, default: Boolean): Boolean {
        if (!has(key)) return default
        return get(key) as Boolean
    }
}
