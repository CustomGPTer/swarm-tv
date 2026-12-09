package uk.jj.swarm

import android.app.Application
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowStatFs
import uk.jj.swarm.engine.Net
import uk.jj.swarm.search.Rss
import uk.jj.swarm.search.SourceHealth

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReleasePolicyTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun excludesRoutesThatCouldEscapeTheTunnel() {
        val links = LinkProperties()
        links.addRoute(LoopbackVpn.route("0.0.0.0", 0, RouteInfo.RTN_UNICAST))
        assertTrue(Net.covers(links, false))
        links.addRoute(LoopbackVpn.route("198.51.100.0", 24, RouteInfo.RTN_THROW))
        assertFalse(Net.covers(links, false))
        val unreachable = LinkProperties()
        unreachable.addRoute(LoopbackVpn.route("::", 0, RouteInfo.RTN_UNREACHABLE))
        assertFalse(Net.covers(unreachable, true))
        val halves = LinkProperties()
        halves.addRoute(LoopbackVpn.route("::", 1, RouteInfo.RTN_UNICAST))
        halves.addRoute(LoopbackVpn.route("8000::", 1, RouteInfo.RTN_UNICAST))
        assertTrue(Net.covers(halves, true))
    }

    @Test fun transportDoesNotTrustVpnMetering() {
        val caps = ShadowNetworkCapabilities.newInstance()
        val shadow = shadowOf(caps)
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        assertEquals(Net.Transport.UNKNOWN, Net.classifyTransport(caps))
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        assertEquals(Net.Transport.LOCAL, Net.classifyTransport(caps))
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        assertEquals(Net.Transport.CELLULAR, Net.classifyTransport(caps))
    }

    @Test fun invalidBackupLeavesPreferencesAndDatabaseUnchanged() {
        Prefs.init(context)
        val db = Db.get(context)
        val old = Prefs.getB("wifiOnly", true)
        val sourceCount = db.sources().size
        assertTrue(Actions.importJson(context, """{"app":"Swarm TV","version":1,"settings":{"wifiOnly":${!old}},"sources":[{}]}""").startsWith("Could not"))
        assertTrue(Actions.importJson(context, """{"app":"Swarm TV","version":1,"settings":{"theme":"dark"}}""").startsWith("Could not"))
        assertEquals(old, Prefs.getB("wifiOnly", true))
        assertEquals(sourceCount, db.sources().size)
        assertTrue(Prefs.all()["theme"] !is String)
    }

    @Test fun backupRemovesSecretsAndPortableRestoreSkipsDevicePaths() {
        Prefs.init(context)
        val db = Db.get(context)
        db.addSource("torznab", "Test source", "https://example.test/torznab/api?api_key=no-export", "also-no-export")
        db.addFeed("Private feed", "https://example.test/rss?token=no-export", "", true)
        val text = Actions.exportJson(context)
        assertFalse(text.contains("no-export"))
        assertFalse(text.contains("api_key"))
        val sources = org.json.JSONObject(text).getJSONArray("sources")
        assertTrue((0 until sources.length()).any {
            sources.getJSONObject(it).optString("url") == "https://example.test/torznab/api"
        })
        val previous = Prefs.getS("removableDownloadRoot", "")
        val magnet = "magnet:?xt=urn:btmh:1220" + "ab".repeat(32)
        val json = """{"app":"Swarm Pro","version":1,"settings":{"removableDownloadRoot":"/storage/legacy"},"torrents":["${magnet}&tr=https://tracker.test/token"]}"""
        assertTrue(Actions.importJson(context, json).startsWith("Backup imported."))
        assertEquals(previous, Prefs.getS("removableDownloadRoot", ""))
        assertTrue(db.pendingBackups(20).contains(magnet))
    }

    @Test fun rssRetryKeepsItemsBeyondOneBatch() {
        Prefs.init(context)
        val db = Db.get(context)
        db.addFeed("Rss retry fixture", "https://example.test/retry.xml", "", true)
        val feed = db.feeds().single { it.name == "Rss retry fixture" }
        repeat(12) { db.enqueueRss(feed.id, Rss.Item("Item $it", "https://example.test/$it.torrent", 0)) }
        val first = db.pendingRss(feed.id, 10)
        assertEquals(10, first.size)
        db.retryRss(feed.id, first.first().link)
        first.drop(1).forEach { db.completeRss(feed.id, it.link) }
        assertEquals(listOf("Item 10", "Item 11", "Item 0"), db.pendingRss(feed.id, 10).map { it.title })
        assertFalse(db.rssSeen("${feed.id}|${first.first().link}"))
        db.deleteFeed(feed.id)
    }

    @Test fun zeroFreeSpaceAffectsOnlyThatDestination() {
        val empty = java.io.File(context.filesDir, "full").apply { mkdirs() }
        val free = java.io.File(context.filesDir, "free").apply { mkdirs() }
        ShadowStatFs.registerStats(empty.path, 10, 0, 0)
        ShadowStatFs.registerStats(free.path, 100, 100, 100)
        assertNotNull(TvTransferPolicy.hold(context, empty.path, 0))
        assertNull(TvTransferPolicy.hold(context, free.path, 0))
    }

    @Test fun blockedSourceCheckPreservesLastHealth() = runBlocking {
        Prefs.init(context)
        SourceHealth.init(context)
        val mark = Prefs.getL("healthAt", 0)
        val before = SourceHealth.checks.value
        assertTrue(SourceHealth.checkAll(context, force = true).startsWith("Connect"))
        assertEquals(mark, Prefs.getL("healthAt", 0))
        assertEquals(before, SourceHealth.checks.value)
    }

    @Test fun phoneHandoffAcceptsV1HybridAndV2Magnets() {
        val v1 = "xt=urn:btih:" + "ab".repeat(20)
        val v2 = "xt=urn:btmh:1220" + "cd".repeat(32)
        assertTrue(Magnet.isLink("magnet:?$v1"))
        assertTrue(Magnet.isLink("magnet:?$v2"))
        assertTrue(Magnet.isLink("magnet:?$v1&$v2"))
        assertFalse(Magnet.isLink("magnet:?xt=urn:btmh:1220ffff"))
    }
}
