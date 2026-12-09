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
import org.robolectric.shadows.ShadowStatFs
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.TState
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestorePathTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }

    @Test fun corruptResumeKeepsOriginalStorageAndMissingLegacyPathGetsAnError() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        TvTransferPolicy.choose("")
        val original = File(Store.privateRoot(ctx), "Original").apply { mkdirs() }
        ShadowStatFs.registerStats(original.path, 2000000, 1700000, 1700000)
        val file = File(original, "Demo.bin").apply { writeBytes(ByteArray(32768) { 7 }) }
        val descriptor = TorrentBuilder().path(file).creator("fixture").generate().entry().bencode()
        val hash = TorrentInfo.bdecode(descriptor).infoHash().toHex()
        val now = System.currentTimeMillis()
        val db = Db.get(ctx)
        db.saveTorrent(TRow(hash, file.name, now, true, false, false, true, false, "Fixture", original.path))
        val legacyHash = "ab".repeat(20)
        db.saveTorrent(TRow(legacyHash, "Old transfer", now, false, false, false, true, false, "Fixture"))
        val resumes = File(ctx.filesDir, "resume").apply { mkdirs() }
        File(resumes, "$hash.resume").writeText("broken resume data")
        File(resumes, "$hash.torrent").writeBytes(descriptor)
        try {
            Engine.start(ctx)
            val limit = System.nanoTime() + 15_000_000_000L
            while (System.nanoTime() < limit && Engine.torrents.value.none { it.hash == legacyHash }) Thread.sleep(100)
            assertEquals(original.absolutePath, Engine.find(hash)?.savePath())
            assertEquals(TState.ERROR, Engine.torrents.value.first { it.hash == legacyHash }.state)
            assertTrue(file.exists())
        } finally { Engine.stopSession() }
    }

    @Test fun nativeTorrentRegistryPrefersV1ForHybridLinks() {
        val v1 = "abcd".repeat(10)
        val v2 = "bced".repeat(16)
        val one = AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btih:$v1")
        val two = AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btmh:1220$v2")
        val both = AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btih:$v1&xt=urn:btmh:1220$v2")
        assertEquals(v1, Engine.registryHash(one.infoHashes))
        assertEquals(v2.take(40), Engine.registryHash(two.infoHashes))
        assertEquals(v1, Engine.registryHash(both.infoHashes))
    }
}
