package uk.jj.swarm

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The database upgrade from 1.4 and the DHT index filters, on a real SQLite database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FilterDbTest {
    @Test fun upgradeAndFilters() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        Prefs.init(ctx)
        // A 1.4 database (version 1) with one entry and one saved search.
        val f = ctx.getDatabasePath("swarm.db"); f.parentFile!!.mkdirs(); f.delete()
        SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            db.execSQL("CREATE TABLE torrents(hash TEXT PRIMARY KEY, name TEXT, added INTEGER, user_paused INTEGER DEFAULT 0, seed_done INTEGER DEFAULT 0, force_seed INTEGER DEFAULT 0, sorted INTEGER DEFAULT 0, completed INTEGER DEFAULT 0, source TEXT DEFAULT '')")
            db.execSQL("CREATE TABLE dht(id INTEGER PRIMARY KEY AUTOINCREMENT, hash TEXT UNIQUE, name TEXT, size INTEGER, nfiles INTEGER, files TEXT, first_seen INTEGER, seeders INTEGER DEFAULT -1, leechers INTEGER DEFAULT -1, scraped INTEGER DEFAULT 0)")
            db.execSQL("CREATE INDEX dht_seen ON dht(first_seen)")
            db.execSQL("CREATE VIRTUAL TABLE dht_fts USING fts4(name, files, tokenize=unicode61)")
            db.execSQL("CREATE TABLE dht_tried(hash TEXT PRIMARY KEY, tries INTEGER, last INTEGER)")
            db.execSQL("CREATE TABLE sources(id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, name TEXT, url TEXT, apikey TEXT DEFAULT '', enabled INTEGER DEFAULT 1)")
            db.execSQL("CREATE TABLE watch(id INTEGER PRIMARY KEY AUTOINCREMENT, query TEXT, last_check INTEGER DEFAULT 0, seen TEXT DEFAULT '')")
            db.execSQL("CREATE TABLE rss(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, url TEXT, filter TEXT DEFAULT '', auto INTEGER DEFAULT 0, last_check INTEGER DEFAULT 0)")
            db.execSQL("CREATE TABLE rss_seen(k TEXT PRIMARY KEY)")
            db.execSQL("CREATE TABLE positions(path TEXT PRIMARY KEY, pos INTEGER, dur INTEGER)")
            db.execSQL("CREATE TABLE history(q TEXT PRIMARY KEY, t INTEGER)")
            db.execSQL("INSERT INTO dht(hash,name,size,nfiles,files,first_seen,seeders) VALUES('${"a".repeat(40)}','Old Film 1080p',2000000000,1,'Old Film.mkv\t2000000000\n',${System.currentTimeMillis()},20)")
            db.execSQL("INSERT INTO dht_fts(docid,name,files) VALUES(1,'Old Film 1080p','Old Film.mkv')")
            db.execSQL("INSERT INTO watch(query) VALUES('old film')")
            db.version = 1
        }
        val db = Db.get(ctx)
        // The old entry and saved search survive; the entry has no type until the background labeller runs.
        assertEquals(1L, db.dhtCount())
        assertEquals("old film", db.watches().single().query)
        assertTrue(db.watches().single().filter.isEmpty)
        val raw = db.dhtUnlabelled(10); assertEquals(1, raw.size)
        db.dhtSetLabels(raw.map { (id, name, files) -> Triple(id, Kind.category(name, DhtRow("", name, 0, 0, files, 0, 0, 0).fileList), TitleScript.detect(name)) })
        assertEquals(0, db.dhtUnlabelled(10).size)

        // New entries get their type as they are added.
        val now = System.currentTimeMillis()
        assertTrue(db.dhtInsert("b".repeat(40), "Album FLAC", 300_000_000, 2, "01.flac\t150000000\n02.flac\t150000000\n"))
        assertTrue(db.dhtInsert("c".repeat(40), "Война и мир 720p", 1_500_000_000, 1, "voina.mkv\t1500000000\n"))
        assertTrue(db.dhtInsert("d".repeat(40), "Big Game FitGirl Repack", 9_000_000_000, 2, "setup.exe\t5000000\nfg-01.bin\t8995000000\n"))
        assertTrue(db.dhtInsert("e".repeat(40), "Film CAM 1080p", 1_000_000_000, 1, "film.mp4\t1000000000\n"))

        fun names(q: String, f: Filter) = db.dhtSearch(q, 0, 200, f).map { it.name }.toSet()
        assertEquals(setOf("Old Film 1080p", "Война и мир 720p", "Film CAM 1080p"), names("", Filter(type = "Video")))
        assertEquals(setOf("Album FLAC"), names("", Filter(type = "Audio")))
        assertEquals(setOf("Big Game FitGirl Repack"), names("", Filter(type = "Games")))
        assertEquals(setOf("Big Game FitGirl Repack"), names("", Filter(minSize = 9)))             // 8 GB and bigger
        assertEquals(setOf("Album FLAC"), names("", Filter(maxSize = 5)))                           // up to 500 MB
        assertEquals(setOf("Old Film 1080p", "Film CAM 1080p"), names("", Filter(type = "Video", quality = "1080p")))
        assertEquals(setOf("Old Film 1080p"), names("", Filter(type = "Video", quality = "1080p", exclude = "cam")))
        assertEquals(setOf("Old Film 1080p"), names("film", Filter(seeds = 3)))                   // 10+ seeders: only the old one has 20
        assertEquals(5, names("", Filter(age = 1)).size)                                             // all were found today
        assertEquals(0, db.dhtSearch("", 0, 200, Filter(age = 1), now = now + 3 * 86_400_000L).size)  // and none of them in the last day, three days from now

        // English titles join the search index, so English words find the Russian entry.
        val ru = db.dhtUnlabelled(10).filter { it.second.startsWith("Война") }
        assertEquals(1, ru.size)
        db.dhtSetLabels(db.dhtUnlabelled(10).map { (id, name, files) -> Triple(id, Kind.category(name, DhtRow("", name, 0, 0, files, 0, 0, 0).fileList), TitleScript.detect(name)) })
        val untranslated = db.dhtUntranslated("ru", 10); assertEquals(1, untranslated.size)
        db.dhtSetEnglish(listOf(untranslated[0].first to "War and Peace 720p"))
        assertEquals(setOf("Война и мир 720p"), names("peace", Filter()))
        assertEquals("War and Peace 720p", db.dhtSearch("peace", 0, 10, Filter()).single().english)
        db.dhtClearEnglish()
        assertEquals(emptySet<String>(), names("peace", Filter()))
        assertEquals(1, db.dhtUntranslated("ru", 10).size)

        // Saved searches keep their filters; the translation cache round-trips.
        db.addWatch("game", Filter(type = "Games", seeds = 2))
        assertEquals(Filter(type = "Games", seeds = 2), db.watches().first { it.query == "game" }.filter)
        db.trPut(mapOf("流浪地球" to "The Wandering Earth"))
        assertEquals(mapOf("流浪地球" to "The Wandering Earth"), db.trGet(listOf("流浪地球", "other")))
    }
}
