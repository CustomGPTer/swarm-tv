package uk.jj.swarm

import android.app.Application
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HybridPreviewRegressionTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }

    @Test fun previewDoesNotRemoveAnExistingTransfer() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        TvTransferPolicy.choose("")
        Prefs.setI("minFreeMb", 0)
        Prefs.setB("addTrackers", false)
        val original = Store.privateRoot(ctx)
        val media = java.io.File(original, "Disposable hybrid.bin").apply { writeBytes(ByteArray(32768) { 2 }) }
        val bytes = TorrentBuilder().path(media).creator("fixture").generate().entry().bencode()
        val torrent = TorrentInfo.bdecode(bytes)
        assertTrue(torrent.hasV1() && torrent.hasV2())
        val hash = torrent.infoHashes().v1.toHex()
        val v2hash = torrent.infoHashes().swig().v2.to_hex()
        val magnet = "magnet:?xt=urn:btmh:1220$v2hash"
        val preferred = AddTorrentParams.parseMagnetUri(magnet).infoHashes.best.toHex()
        assertNotEquals("The v2 lookup key differs from the v1 registry key", preferred, hash)
        Db.get(ctx).saveTorrent(TRow(hash, media.name, System.currentTimeMillis(), true, false, false, true, false, "Fixture", original.path))
        val resumes = java.io.File(ctx.filesDir, "resume").apply { mkdirs() }
        java.io.File(resumes, "$hash.torrent").writeBytes(bytes)
        try {
            Engine.start(ctx)
            val handleBy = System.nanoTime() + 10_000_000_000L
            while (Engine.find(hash) == null && System.nanoTime() < handleBy) Thread.sleep(50)
            assertNotNull(Engine.find(hash))
            Engine.peek(magnet, 2)
            Thread.sleep(1500)
            assertTrue("Preview retained the registered torrent and payload", Engine.find(hash) != null && media.exists())
        } finally { Engine.stopSession() }
    }
}
