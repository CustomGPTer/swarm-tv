package uk.jj.swarm

import android.app.Application
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LegacyDeleteRegressionTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }

    @Test fun legacyRowWithUnknownStorageKeepsUnrelatedFiles() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        TvTransferPolicy.choose("")
        Prefs.setB("autoSort", false)
        val current = Store.privateRoot(ctx)
        val unrelated = java.io.File(current, "Disposable clip.mkv").apply { writeText("different test contents") }
        val original = java.io.File(ctx.cacheDir, "previous destination").apply { mkdirs() }
        val media = java.io.File(original, unrelated.name).apply { writeBytes(ByteArray(32768) { 4 }) }
        val descriptor = TorrentBuilder().path(media).creator("fixture").generate().entry().bencode()
        val hash = TorrentInfo.bdecode(descriptor).infoHash().toHex()
        Db.get(ctx).saveTorrent(TRow(hash, media.name, System.currentTimeMillis(), false, false, false, true, false, "Fixture"))
        val resumes = java.io.File(ctx.filesDir, "resume").apply { mkdirs() }
        java.io.File(resumes, "$hash.torrent").writeBytes(descriptor)
        try {
            Engine.start(ctx)
            val limit = System.nanoTime() + 15_000_000_000L
            while (System.nanoTime() < limit && Engine.torrents.value.none { it.hash == hash }) Thread.sleep(100)
            assertTrue(Engine.torrents.value.any { it.hash == hash && it.error?.contains("Original download path unavailable") == true })
            assertNull(Engine.find(hash))
            assertTrue(unrelated.isFile)
            val outcome = Engine.remove(hash, true)
            assertTrue("An unrelated file in the current destination was preserved", unrelated.exists())
            assertTrue("The original test payload still exists", media.exists())
            assertEquals(0, outcome.files)
            assertTrue(outcome.refused)
            assertTrue(Engine.has(hash))
            assertFalse(Engine.remove(hash, false).refused)
            assertFalse(Engine.has(hash))
            assertTrue(unrelated.isFile)
            assertTrue(outcome.left.isEmpty())
        } finally { Engine.stopSession() }
    }
}
