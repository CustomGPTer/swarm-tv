package uk.jj.swarm

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** All app settings. Plain SharedPreferences; [theme] and [tick] are observable. */
object Prefs {
    private lateinit var sp: SharedPreferences
    val theme = MutableStateFlow(1)          // 0 light, 1 dark, 2 system
    val tick = MutableStateFlow(0)           // bumps whenever any setting changes

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.getSharedPreferences("swarm", Context.MODE_PRIVATE)
        theme.value = getI("theme", 1).coerceIn(0, 2)
    }

    private fun put(block: SharedPreferences.Editor.() -> Unit) {
        sp.edit().apply(block).apply(); tick.value++
    }

    fun getB(k: String, d: Boolean) = try { sp.getBoolean(k, d) } catch (_: ClassCastException) { d }
    fun getI(k: String, d: Int) = try { sp.getInt(k, d) } catch (_: ClassCastException) { d }
    fun getS(k: String, d: String) = try { sp.getString(k, d) ?: d } catch (_: ClassCastException) { d }
    fun getF(k: String, d: Float) = try { sp.getFloat(k, d) } catch (_: ClassCastException) { d }
    fun setB(k: String, v: Boolean) = put { putBoolean(k, v) }
    fun setI(k: String, v: Int) { put { putInt(k, v) }; if (k == "theme") theme.value = v }
    fun setS(k: String, v: String) = put { putString(k, v) }
    fun setF(k: String, v: Float) = put { putFloat(k, v) }
    /** Saves without telling the torrent engine that a setting changed (for remembered filters and counters). */
    fun setQuiet(k: String, v: String) { sp.edit().putString(k, v).apply() }
    fun getL(k: String, d: Long) = try { try { sp.getLong(k, d) } catch (_: ClassCastException) { d } } catch (e: ClassCastException) { d }
    fun setLQuiet(k: String, v: Long) { sp.edit().putLong(k, v).apply() }
    fun setBQuiet(k: String, v: Boolean) { sp.edit().putBoolean(k, v).apply() }

    // Bandwidth
    val wifiOnly get() = getB("wifiOnly", true)
    val dlLimitKb get() = getI("dlLimitKb", 0)
    val ulLimitKb get() = getI("ulLimitKb", 0)
    val activeLimit get() = getI("activeLimit", 0)
    val maxConnections get() = getI("maxConnections", 200)
    /** Monthly mobile-data limit in MB. 0 is off (the default). Only matters when Wifi Networks Only is off. */
    val dataCapMb get() = getI("dataCapMb", 0)

    // Storage
    val defaultBase: String get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Swarm TV").absolutePath
    val baseDir get() = getS("baseDir", defaultBase)
    val autoSort get() = getB("autoSort", true)
    /** Downloads are kept privately inside Swarm (hidden from the gallery and other apps) until added to the gallery. */
    val privateDownloads get() = getB("privateDownloads", true)
    val port get() = getI("port", 0)

    // Behaviour
    val sequentialDefault get() = getB("sequentialDefault", false)
    val addTrackers get() = getB("addTrackers", true)
    val trackers get() = getS("trackers", DEFAULT_TRACKERS)
    val encryption get() = getI("encryption", 1)   // 0 off, 1 prefer, 2 require
    val seedMode get() = getI("seedMode", 1)       // 0 stop, 1 ratio, 2 forever
    val seedRatio get() = getF("seedRatio", 1.0f)
    val seedWifiOnly get() = getB("seedWifiOnly", true)
    /** Stop seeding a finished torrent after this many hours of seeding. 0 is no time limit (the default). */
    val seedHours get() = getI("seedHours", 0)
    /** Swarm TV: pause every download and seed the moment a VPN that was on disconnects, and carry on when it's back. */
    /** Swarm TV: torrent traffic only through the VPN's own connection. Optional, off to start with. */
    /** Swarm TV: optional SOCKS5 proxy. */
    val proxyOn get() = getB("proxyOn", false)
    val proxyHost get() = getS("proxyHost", "")
    val proxyPort get() = getS("proxyPort", "1080").trim().toIntOrNull() ?: 0
    val proxyUser get() = getS("proxyUser", "")
    val proxyPass get() = getS("proxyPass", "")
    /** Swarm TV: app lock with a PIN, and fingerprint if the phone has one. */
    val lockOn get() = getB("lockOn", false)
    val lockBio get() = getB("lockBio", true)
    /** Swarm TV: a second set of speed limits, by schedule or by hand. Optional, off to start with. */
    val altOn get() = getB("altOn", false)
    val altDlKb get() = getI("altDlKb", 512)
    val altUlKb get() = getI("altUlKb", 128)
    val altSched get() = getB("altSched", false)
    val altStart get() = getI("altStart", 7)
    val altEnd get() = getI("altEnd", 23)
    val altNow get() = getB("altNow", false)
    /** Swarm TV: pause downloads when the phone has less than this free (MB). 0 is off. */
    val minFreeMb get() = getI("minFreeMb", 1024)
    /** Swarm TV: .torrent files saved into this folder are added by themselves. */
    val watchOn get() = getB("watchOn", false)
    val watchDir get() = getS("watchDir", File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Torrents").absolutePath)
    /** Swarm TV: take a torrent off the list once it has finished seeding (files kept). */
    val autoRemove get() = getB("autoRemove", false)
    /** Swarm TV: shows as "Files" on the home screen. */
    val safety get() = getB("safety", true)
    val adultFilter get() = getB("adultFilter", true)

    // Power / schedule
    val autoShutdown get() = getB("autoShutdown", false)
    val batterySaver get() = getI("batterySaver", 0) // 0 off, else pause below this %
    val schedOn get() = getB("schedOn", false)
    val schedStart get() = getI("schedStart", 1)
    val schedEnd get() = getI("schedEnd", 7)
    val chargingOnly get() = getB("chargingOnly", false)

    // DHT crawler: 0 off, 1 charging + Wi-Fi and while open, 2 only while open, 3 always
    val crawlMode get() = getI("crawlMode", 0)
    val indexMax get() = getI("indexMax", 300_000)
    /** How many DHT nodes the crawler keeps in touch with, as a step on the slider (see [Dht.levels]). 2 (Normal) is the amount used before the slider. */
    val dhtLevel get() = getI("dhtLevel", 2).coerceIn(0, Dht.levels.size - 1)

    // Translation of Russian, Chinese and Japanese titles (off until switched on)
    val translate get() = getB("translate", false)

    // Players
    val bgVideo get() = getB("bgVideo", false)
    val resumeMusic get() = getB("resumeMusic", true)

    val onboarded get() = getB("onboarded", false)
    val blocklistUrl get() = getS("blocklistUrl", "")

    /** Steps on the speed-limit sliders, in KB/s. 0 is no limit and sits at the right-hand end. */
    val speedSteps = intArrayOf(50, 100, 250, 500, 750, 1024, 2048, 3072, 5120, 7680, 10240, 15360, 20480, 30720, 51200, 0)

    fun speedStepOf(kb: Int): Int {
        if (kb <= 0) return speedSteps.size - 1
        var best = 0
        for (i in 0 until speedSteps.size - 1) if (kotlin.math.abs(speedSteps[i] - kb) < kotlin.math.abs(speedSteps[best] - kb)) best = i
        return best
    }

    const val DEFAULT_TRACKERS ="""udp://tracker.opentrackr.org:1337/announce
udp://open.stealth.si:80/announce
udp://tracker.torrent.eu.org:451/announce
udp://open.tracker.cl:1337/announce
udp://open.demonii.com:1337/announce
udp://exodus.desync.com:6969/announce
udp://explodie.org:6969/announce"""

    fun trackerList(): List<String> = trackers.lines().map { it.trim() }.filter { it.startsWith("udp://") || it.startsWith("http") }

    /** Everything, for export. */
    fun all(): Map<String, *> = sp.all
    internal fun commitBackup(settings: Map<String, Any?>) {
        val edit = sp.edit()
        for ((key, value) in settings) when (value) {
            null -> edit.remove(key)
            is Boolean -> edit.putBoolean(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            is String -> edit.putString(key, value)
        }
        check(edit.commit()) { "Could not save preferences" }
    }

    internal fun refreshBackup() {
        theme.value = getI("theme", 1).coerceIn(0, 2)
        tick.value++
    }
}

/**
 * The steps on the "DHT nodes" slider. More nodes means the crawler samples more of the DHT, so the index grows
 * faster, at the cost of more data, more battery and a busier phone.
 *  - [nodes]: how many DHT nodes the crawler keeps on its list to ask (it learns them from the nodes it asks)
 *  - [perSecond]: how many nodes it asks for samples each second
 *  - [fetchers]: how many torrents' details it fetches at once
 *  - [dhtKb]: the DHT's own upload cap, KB/s
 */
object Dht {
    data class Level(val nodes: Int, val perSecond: Int, val fetchers: Int, val dhtKb: Int, val name: String)
    val levels = listOf(
        Level(300, 6, 6, 20, "Light"),
        Level(1_000, 16, 16, 30, "Low"),
        Level(1_500, 24, 24, 40, "Normal"),
        Level(5_000, 48, 32, 80, "More"),
        Level(15_000, 96, 40, 160, "Lots"),
        Level(40_000, 160, 48, 300, "Maximum"),
    )
    val now: Level get() = levels[Prefs.dhtLevel]
    val maxFetchers: Int get() = levels.maxOf { it.fetchers }

    /** Well-known starting points on the DHT. More than libtorrent's default list, so it joins faster and wider. */
    const val BOOTSTRAP = "router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881,dht.libtorrent.org:25401,dht.aelitis.com:6881,router.bitcomet.com:6881"
}
