package uk.jj.swarm

import android.app.Application
import org.junit.Assert.*
import org.junit.BeforeClass
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import uk.jj.swarm.engine.Engine
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.jj.swarm.search.Http
import uk.jj.swarm.search.Rss
import uk.jj.swarm.search.Search

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WatchAndFeedRegressionTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }

    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun anIndexedEntryGainingSeedersIsAnnouncedOnceAcrossTheIndexAndSources() {
        val db = Db.get(context)
        val filter = Filter(seeds = 1)
        db.addWatch("linux", filter)
        fun watch() = db.watches().single { it.query == "linux" }
        fun run() = collectWatchMatches(db, watch(), emptyList())
        assertEquals(0, run().count)
        val hash = "ab".repeat(20)
        assertTrue(db.dhtInsert(hash, "Linux test release", 1024, 1, ""))
        assertEquals(0, run().count)
        assertTrue(watch().dhtCursor > 0)
        db.dhtSetSwarm(hash, filter.minSeeds + 2, 0)
        assertEquals(WatchMatches(1, listOf("Linux test release")), run())
        assertEquals(0, run().count)
        val source = Search.indexHit(requireNotNull(db.dhtGet(hash))).copy(source = "Local fixture", hash = hash.uppercase())
        assertEquals(0, collectWatchMatches(db, watch(), listOf(source)).count)
        db.dhtSetScrape(hash, filter.minSeeds + 5, 0)
        assertEquals(0, run().count)
    }

    @Test fun aFirstWatchCheckSetsABaselineForExistingResults() {
        val db = Db.get(context)
        val hash = "de".repeat(20)
        assertTrue(db.dhtInsert(hash, "Linux archived release", 1024, 1, ""))
        db.addWatch("archived")
        val watch = db.watches().single { it.query == "archived" }
        val indexed = Search.indexHit(requireNotNull(db.dhtGet(hash)))
        assertEquals(0, collectWatchMatches(db, watch, emptyList()).count)
        val next = db.watches().single { it.id == watch.id }
        assertEquals(0, collectWatchMatches(db, next, listOf(indexed.copy(source = "Fixture"))).count)
    }

    @Test fun rssAndAtomTakeTorrentEnclosuresOverArticlesAndInvalidMagnets() {
        val atom = """<feed xmlns="http://www.w3.org/2005/Atom">
            <entry><title>Open media sample</title>
              <link rel="alternate" href="https://example.test/article"/>
              <link rel="enclosure" type="application/x-bittorrent" href="file?id=4"/>
              <link href="magnet:?xt=invalid"/>
              <updated>2026-12-08T08:35:00Z</updated>
            </entry></feed>"""
        val item = Rss.parse(atom, "https://example.test/download/feed.atom").single()
        assertEquals("https://example.test/download/file?id=4", item.link)
        assertTrue(item.date > 0)
        val rss = """<rss><channel><item><title>Open media sample</title>
            <link>https://example.test/article</link>
            <enclosure url="https://example.test/download.torrent" type="application/x-bittorrent"/>
            </item></channel></rss>"""
        assertEquals("https://example.test/download.torrent", Rss.parse(rss).single().link)
        assertTrue(Rss.parse("<rss><item><title>No download</title><guid>4321</guid></item></rss>",
            "https://example.test/rss").isEmpty())
    }

    @Test fun aCurrentBackupRoundTripsExistingLongNamesFiltersAndTheAppliedRatio() {
        Prefs.init(context)
        Prefs.setF("seedRatio", 2f)
        val db = Db.get(context)
        val label = "Long podcast title ".repeat(20).trim()
        val filter = "interesting ".repeat(100).trim()
        db.addFeed(label, "https://example.test/feed.rss", filter, true)
        val document = Backup.export(context)
        db.deleteFeed(db.feeds().single().id)
        Prefs.setF("seedRatio", 1f)
        assertTrue(Backup.restore(context, document).startsWith("Backup imported."))
        val row = db.feeds().single()
        assertEquals(label, row.name)
        assertEquals(filter, row.filter)
        assertTrue(row.auto)
        assertEquals(2f, Prefs.seedRatio)
    }

    @Test fun backupKeepsDistinctFiltersAndDhtChoicesForOneQuery() {
        Prefs.init(context)
        val db = Db.get(context)
        val query = "Two filters fixture"
        val expected = setOf(Filter(type = "Software", seeds = 2) to true, Filter() to true, Filter() to false)
        expected.forEach { (filter, dht) -> db.addWatch(query, filter, dht) }
        val backup = Backup.export(context)
        db.watches().filter { it.query == query }.forEach { db.deleteWatch(it.id) }
        repeat(2) {
            assertTrue(Backup.restore(context, backup).startsWith("Backup imported."))
            val restored = db.watches().filter { it.query == query }
            assertEquals(expected.size, restored.size)
            assertEquals(expected, restored.map { it.filter to it.dht }.toSet())
        }
    }

    @Test fun onlyAValidFeedSetsTheFirstBaseline() {
        val db = Db.get(context)
        val address = "https://example.test/feed"
        db.addFeed("Fixture", address, "", true)
        fun feed() = db.feeds().single { it.url == address }
        fun fetch(body: String) = recordFeedResponse(db, feed(), Http.Resp(200, body, address))
        val old = "<item><title>Old item</title><enclosure url='https://example.test/old.torrent'/></item>"
        val new = "<item><title>New item</title><enclosure url='https://example.test/new.torrent'/></item>"
        assertTrue(fetch("<html><body>Maintenance</body></html>").isEmpty())
        assertEquals(0L, feed().lastCheck)
        assertTrue(fetch("<rss><channel>").isEmpty())
        assertEquals(0L, feed().lastCheck)
        assertEquals("Old item", fetch("<rss><channel>$old</channel></rss>").single().title)
        assertTrue(feed().lastCheck > 0)
        assertTrue(db.pendingRss(feed().id, 10).isEmpty())
        assertEquals("New item", fetch("<rss><channel>$old$new</channel></rss>").single().title)
        assertEquals("New item", db.pendingRss(feed().id, 10).single().title)
        assertEquals(emptyList<Rss.Item>(), Rss.checkedItems("<feed xmlns='http://www.w3.org/2005/Atom'/>", address))
    }

    @Test fun aSearchResultPrefersMatchingTorrentBytesAndRejectsMismatchedFileAndRedirect() {
        fun descriptor(name: String, payload: Byte): ByteArray {
            val file = context.filesDir.resolve(name).apply { writeBytes(ByteArray(32768) { payload }) }
            return TorrentBuilder().path(file).generate().entry().bencode()
        }
        val expected = descriptor("Selected release", 19)
        val other = descriptor("Another release", 20)
        val added = Actions.AddedHit("Added to Torrents", "test")
        val info = TorrentInfo.bdecode(expected)
        val link = Engine.descriptorMagnet(info)
        val otherLink = Engine.descriptorMagnet(TorrentInfo.bdecode(other))
        val fullV2 = "magnet:?xt=urn:btmh:1220${info.infoHashes().swig().v2.to_hex()}"
        for (identity in listOf(link, fullV2, Magnet.build(info.infoHashes().v1.toHex().uppercase(), "Selected"))) {
            val verified = Actions.queueSourceResult(Http.Download(bytes = expected), identity,
                addBytes = { assertArrayEquals(expected, it); added },
                addMagnet = { throw AssertionError("Torrent descriptor was skipped") })
            assertEquals(added, verified)
        }
        val fallback = Actions.queueSourceResult(Http.Download(bytes = other, magnet = otherLink), link,
            addBytes = { throw AssertionError("An unrelated descriptor was accepted") },
            addMagnet = { assertEquals(link, it); added })
        assertEquals(added.hash, fallback?.hash)
        assertTrue(requireNotNull(fallback).message.contains("torrent file did not match"))
        val unavailable = Actions.queueSourceResult(Http.Download(bytes = expected), link,
            addBytes = { null }, addMagnet = { assertEquals(link, it); added })
        assertTrue(requireNotNull(unavailable).message.contains("torrent file was unavailable"))
    }
}
