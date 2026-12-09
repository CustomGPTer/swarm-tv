package uk.jj.swarm

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.TState
import uk.jj.swarm.play.TorrentDataSource
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/**
 * A video opened from the Video tab arrives as a plain file path, and its torrent may be waiting in the queue
 * behind another download. It must still play now: the path is matched to its torrent, the torrent jumps the
 * queue, and the start of the file can be read well before the download finishes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class QueuedPlayTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }

    private fun waitFor(what: String, seconds: Int, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(200) }
        throw AssertionError("Timed out waiting for: $what")
    }

    private fun film(dir: File, name: String, seed: Int, mb: Int): Pair<ByteArray, TorrentInfo> {
        val folder = File(dir, name).apply { mkdirs() }
        val data = Random(seed).nextBytes(mb * 1024 * 1024 + 777)
        File(folder, "$name.mkv").writeBytes(data)
        return data to TorrentInfo.bdecode(TorrentBuilder().path(folder).pieceSize(1 shl 20).creator("test").generate().entry().bencode())
    }

    @Test fun queuedVideoFromVideoTabPlaysNow() {
        val ctx = RuntimeEnvironment.getApplication()
        val tmp = Files.createTempDirectory("swarmqueue").toFile()
        LoopbackVpn.connect(ctx)
        Prefs.setB("wifiOnly", false); Prefs.setI("minFreeMb", 0); Prefs.setB("addTrackers", false)
        Prefs.setI("seedMode", 0); Prefs.setI("crawlMode", 0); Prefs.setB("autoSort", false)
        Prefs.setI("activeLimit", 1)            // one download at a time: the second torrent waits in the queue
        Prefs.setI("dlLimitKb", 2048)           // the new slider value: 2 MB/s for everything
        val seedDir = File(tmp, "seed")
        val (_, first) = film(seedDir, "First.Film", 1, 60)
        val (data, second) = film(seedDir, "Second.Film", 2, 60)
        val seeder = SessionManager(false)
        val sp = SettingsPack().listenInterfaces("127.0.0.1:0"); sp.setEnableDht(false); sp.setEnableLsd(false)
        seeder.start(SessionParams(sp))
        try {
            val port = seeder.fixturePort()
            seeder.seedFixture(first, File(seedDir, "First.Film").parentFile); seeder.seedFixture(second, File(seedDir, "Second.Film").parentFile)
            waitFor("seeder ready", 60) { listOf(first, second).all { seeder.find(it.infoHash())?.status()?.isSeeding == true } }
            Engine.start(ctx)
            waitFor("engine ready", 30) { Engine.ready.value }
            val h1 = first.infoHash().toHex(); val h2 = second.infoHash().toHex()
            Engine.addMagnet("magnet:?xt=urn:btih:$h1&x.pe=127.0.0.1:$port", "test")
            waitFor("first downloading", 60) { Engine.torrents.value.firstOrNull { it.hash == h1 }?.state == TState.DOWNLOADING }
            Engine.addMagnet("magnet:?xt=urn:btih:$h2&x.pe=127.0.0.1:$port", "test")
            waitFor("second queued", 60) { Engine.torrents.value.firstOrNull { it.hash == h2 }?.let { it.state == TState.QUEUED || it.state == TState.META } == true }
            // The queued one needs its file list before it can be matched; play begins it anyway, as the player does.
            Engine.playBegin(h2)
            waitFor("second has its file list", 60) { Engine.files(h2).isNotEmpty() }
            val path = Engine.filePath(h2, 0)!!
            println("QUEUE file ${path.absolutePath}")
            val found = Engine.locate(path)
            assertNotNull("the Video tab path was not matched to its torrent", found)
            assertEquals(h2, found!!.first)
            val t0 = System.currentTimeMillis()
            val si = Engine.stream(h2, found.second)!!
            val ds = TorrentDataSource(si)
            ds.open(androidx.media3.datasource.DataSpec.Builder().setUri(android.net.Uri.fromFile(si.file)).setPosition(0).build())
            val buf = ByteArray(1024 * 1024); var n = 0
            while (n < buf.size) { val r = ds.read(buf, n, buf.size - n); if (r < 0) break; n += r }
            ds.close()
            val took = System.currentTimeMillis() - t0
            println("QUEUE start of queued film read in $took ms"); System.out.flush()
            assertTrue("wrong bytes", buf.contentEquals(data.copyOfRange(0, buf.size)))
            assertTrue("took $took ms", took < 30_000)
            val p2 = Engine.torrents.value.first { it.hash == h2 }.progress
            assertTrue("played only after finishing ($p2)", p2 < 0.9f)
            Engine.playEnd(h2)
            // Settings: every step of both new sliders must turn into engine settings without a problem.
            for (l in Dht.levels.indices) { Prefs.setI("dhtLevel", l); Engine.sm.applySettings(Engine.settingsPack()) }
            for (kb in Prefs.speedSteps) { Prefs.setI("dlLimitKb", kb); Engine.sm.applySettings(Engine.settingsPack()) }
            Prefs.setI("dlLimitKb", 1024); Engine.sm.applySettings(Engine.settingsPack())
            assertEquals(1024 * 1024, Engine.sm.settings().downloadRateLimit())
            assertEquals(5, Prefs.speedStepOf(1000))
            assertEquals(Prefs.speedSteps.size - 1, Prefs.speedStepOf(0))
        } finally { try { seeder.stop() } catch (t: Throwable) { }; Engine.stopSession() }
    }
}
