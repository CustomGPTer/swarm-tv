package uk.jj.swarm

import org.json.JSONObject

/**
 * The filters on the Search and DHT tabs: file type, size range, age, seeders, video quality and words to leave out.
 * Each tab keeps its own set, remembered between visits. A saved search (watchlist) keeps a copy of the set it was saved with.
 */
data class Filter(
    val type: String = "All",
    val minSize: Int = 0,          // index into [SIZES]; 0 means no minimum
    val maxSize: Int = SIZES.lastIndex,   // index into [SIZES]; last means no maximum
    val age: Int = 0,              // index into [AGES]
    val seeds: Int = 0,            // index into [SEEDS]
    val quality: String = "",      // "", "SD", "720p", "1080p", "4K"
    val exclude: String = "",      // words to leave out, separated by spaces or commas
) {
    companion object {
        /** Size slider stops, in bytes. The first is "no minimum" and the last "no maximum". */
        val SIZES = longArrayOf(0, 10L shl 20, 50L shl 20, 100L shl 20, 250L shl 20, 500L shl 20, 1L shl 30, 2L shl 30, 4L shl 30, 8L shl 30, 16L shl 30, 32L shl 30, 64L shl 30, Long.MAX_VALUE)
        /** Age choices: label to days (0 = any). */
        val AGES = listOf("Any age" to 0, "Last day" to 1, "Last week" to 7, "Last month" to 31, "Last year" to 366)
        /** Seeder choices: label to the least seeders (0 = any). */
        val SEEDS = listOf("Any" to 0, "1+" to 1, "5+" to 5, "10+" to 10, "50+" to 50, "100+" to 100)
        val QUALITIES = listOf("", "SD", "720p", "1080p", "4K")

        fun sizeLabel(i: Int): String = when (i) { 0 -> "No minimum"; SIZES.lastIndex -> "No maximum"; else -> Fmt.size(SIZES[i]) }

        fun fromJson(s: String?): Filter = try {
            if (s.isNullOrBlank()) Filter() else JSONObject(s).let { o ->
                Filter(o.optString("type", "All").takeIf { it in Kind.TYPES } ?: "All",
                    o.optInt("min", 0).coerceIn(0, SIZES.lastIndex), o.optInt("max", SIZES.lastIndex).coerceIn(0, SIZES.lastIndex),
                    o.optInt("age", 0).coerceIn(0, AGES.lastIndex), o.optInt("seeds", 0).coerceIn(0, SEEDS.lastIndex),
                    o.optString("quality", "").takeIf { it in QUALITIES } ?: "", o.optString("exclude", ""))
            }
        } catch (e: Exception) { Filter() }

        /** The set a tab last used ("search" or "dht"). */
        fun saved(tab: String): Filter = fromJson(Prefs.getS("filter_$tab", ""))
        fun save(tab: String, f: Filter) = Prefs.setQuiet("filter_$tab", f.toJson())
    }

    fun toJson(): String = JSONObject().put("type", type).put("min", minSize).put("max", maxSize).put("age", age).put("seeds", seeds)
        .put("quality", quality).put("exclude", exclude).toString()

    val minBytes get() = SIZES[minSize]
    val maxBytes get() = if (maxSize >= SIZES.lastIndex) Long.MAX_VALUE else SIZES[maxSize]
    val ageDays get() = AGES[age].second
    val minSeeds get() = SEEDS[seeds].second
    val words: List<String> get() = exclude.lowercase().split(Regex("[,\\s]+")).map { it.trim().removePrefix("-") }.filter { it.length >= 2 }

    /** How many of the settings in the Filters sheet are switched on (the type has its own chips, so it is not counted). */
    val count: Int get() = listOf((minSize > 0) || (maxSize < SIZES.lastIndex), (age > 0), seeds > 0, quality.isNotEmpty(), words.isNotEmpty()).count { it }
    val isEmpty get() = type == "All" && count == 0

    /** A short line describing the set, for the watchlist. */
    fun summary(): String = buildList {
        if (type != "All") add(type)
        if (minSize > 0 && maxSize < SIZES.lastIndex) add("${Fmt.size(minBytes)}–${Fmt.size(maxBytes)}")
        else if (minSize > 0) add("over ${Fmt.size(minBytes)}") else if (maxSize < SIZES.lastIndex) add("under ${Fmt.size(maxBytes)}")
        if (age > 0) add(AGES[age].first.lowercase())
        if (seeds > 0) add("${SEEDS[seeds].first} seeders")
        if (quality.isNotEmpty()) add(quality)
        if (words.isNotEmpty()) add("not " + words.joinToString(", "))
    }.joinToString(" · ")

    /**
     * True when a result passes. Unknown values (size, age or seeders a source did not give) fail only the filters that need them.
     * [webSeeded] results (for example the Internet Archive's) always count as having seeders.
     */
    fun matches(title: String, english: String?, category: String, size: Long, seeders: Int, published: Long, webSeeded: Boolean = false, now: Long = System.currentTimeMillis()): Boolean {
        if (type != "All" && category != type) return false
        if (minSize > 0 && (size <= 0 || size < minBytes)) return false
        if (maxSize < SIZES.lastIndex && (size <= 0 || size > maxBytes)) return false
        if (ageDays > 0 && (published <= 0 || now - published > ageDays * 86_400_000L)) return false
        if (minSeeds > 0 && !webSeeded && seeders < minSeeds) return false
        if (quality.isNotEmpty() && Kind.quality(title) != quality) return false
        val w = words
        if (w.isNotEmpty()) {
            val t = (title + " " + (english ?: "")).lowercase()
            if (w.any { t.contains(it) }) return false
        }
        return true
    }
}
