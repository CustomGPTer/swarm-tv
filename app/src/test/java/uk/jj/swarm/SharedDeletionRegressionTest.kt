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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SharedDeletionRegressionTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }

    @Test fun fileRemovalKeepsSharedPayloadAndRestoresInterruptedDeletion() {
        val ctx = RuntimeEnvironment.getApplication()
        Prefs.init(ctx)
        Prefs.setB("addTrackers", true)
        Prefs.setI("minFreeMb", 0)
        TvTransferPolicy.choose("")
        val destination = File(ctx.filesDir, "disposable downloads").apply { mkdirs() }.canonicalFile
        val common = File(destination, "Shared fixture").apply { mkdirs() }
        val shared = File(common, "Common.mp4").apply { writeBytes(ByteArray(65_536) { 7 }) }
        val first = File(common, "Unique one.bin").apply { writeBytes(ByteArray(32_768) { 8 }) }
        val tracker = "https://example.test/announce"
        val seed = "https://example.test/seed/"
        val a = TorrentBuilder().path(common).addTracker(tracker).addUrlSeed(seed).generate().entry().bencode()
        check(first.delete())
        val second = File(common, "Unique two.bin").apply { writeBytes(ByteArray(32_768) { 9 }) }
        val b = TorrentBuilder().path(common).generate().entry().bencode()
        first.writeBytes(ByteArray(32_768) { 8 })

        val recovery = File(destination, "Interrupted deletion").apply { mkdirs() }
        val unfinished = File(recovery, "Remove.mp4").apply { writeBytes(ByteArray(32_768) { 12 }) }
        val kept = File(recovery, "Keep.bin").apply { writeBytes(ByteArray(32_768) { 13 }) }
        val previous = TorrentBuilder().path(recovery).generate().entry().bencode()
        val metadata = TorrentInfo.bdecode(previous)
        val previousHash = metadata.infoHash().toHex()
        val indexToDelete = (0 until metadata.files().numFiles()).single { metadata.files().fileName(it) == unfinished.name }
        val db = Db.get(ctx)
        db.saveTorrent(TRow(previousHash, recovery.name, System.currentTimeMillis(), true, false, false, true, false, "Test", destination.path))
        File(ctx.filesDir, "resume").apply { mkdirs() }.resolve("$previousHash.torrent").writeBytes(previous)
        val retry = Db.FileDeletion(previousHash, destination.path, unfinished.path, indexToDelete, requireNotNull(deletionIdentity(unfinished)))
        val replaced = File(recovery, "Replaced whole-transfer.mp4").apply { writeBytes(ByteArray(32_768) { 14 }) }
        val wholeTicket = Db.FileDeletion("ef".repeat(20), destination.path, replaced.path, identity = requireNotNull(deletionIdentity(replaced)))
        val older = File(recovery, "Older unverified.mp4").apply { writeText("Keep me") }
        val oldTicket = Db.FileDeletion("ad".repeat(20), destination.path, older.path)
        val wholeOriginal = File(destination, "Moved whole-transfer file")
        assertTrue(replaced.renameTo(wholeOriginal))
        replaced.writeBytes(ByteArray(32_768) { 15 })
        assertTrue(replaced.setLastModified(wholeOriginal.lastModified()))

        val singleOriginal = File(destination, "Moved single-file download")
        val keepIndex = (0 until metadata.files().numFiles()).single { metadata.files().fileName(it) == kept.name }
        val singleTicket = Db.FileDeletion(previousHash, destination.path, kept.path, keepIndex, requireNotNull(deletionIdentity(kept)))
        assertTrue(kept.renameTo(singleOriginal))
        kept.writeBytes(ByteArray(32_768) { 16 })
        assertTrue(kept.setLastModified(singleOriginal.lastModified()))
        db.transaction { db.journalDelete(listOf(retry, wholeTicket, oldTicket, singleTicket)) }

        try {
            Engine.start(ctx)
            val timeout = System.nanoTime() + 15_000_000_000L
            while (!Engine.ready.value && System.nanoTime() < timeout) Thread.sleep(25)
            assertTrue(Engine.ready.value)
            assertFalse(unfinished.exists())
            assertArrayEquals(ByteArray(32_768) { 16 }, kept.readBytes())
            assertArrayEquals(ByteArray(32_768) { 15 }, replaced.readBytes())
            assertArrayEquals(ByteArray(32_768) { 14 }, wholeOriginal.readBytes())
            assertArrayEquals(ByteArray(32_768) { 13 }, singleOriginal.readBytes())
            assertEquals("Keep me", older.readText())
            assertFalse(db.hasDeletion(wholeTicket.hash))
            assertFalse(db.hasDeletion(oldTicket.hash))
            assertTrue(Engine.accepted(previousHash))
            assertFalse(db.hasDeletion(previousHash))

            val hashA = requireNotNull(Engine.addTorrentBytes(a, "Test", destination))
            val hashB = requireNotNull(Engine.addTorrentBytes(b, "Test", destination))
            assertTrue(Engine.trackers(hashA).contains(tracker))
            assertTrue(requireNotNull(Engine.find(hashA)).urlSeeds().contains(seed))
            val index = Engine.files(hashA).single { it.path.endsWith("Common.mp4") }.index
            val otherIndex = Engine.files(hashB).single { it.path.endsWith("Common.mp4") }.index
            assertEquals(shared, Engine.filePath(hashB, otherIndex)?.canonicalFile)

            val result = Engine.deleteFile(hashA, index)
            assertEquals(0, result.files)
            assertFalse(result.pending)
            assertFalse(result.refused)
            assertEquals(listOf(shared), result.left)
            assertTrue(shared.isFile)
            assertTrue(Engine.accepted(hashB))
            assertTrue(first.isFile)
            assertFalse(db.hasDeletion(hashA))

            val last = Engine.remove(hashB, true)
            assertFalse(last.pending)
            assertTrue(last.left.isEmpty())
            assertFalse(shared.exists())
            assertFalse(second.exists())
            assertTrue(first.isFile)

            val max = Engine.MAX_TORRENT_LIMIT_KIB
            assertEquals(0, Engine.parseTorrentLimit(""))
            assertNull(Engine.parseTorrentLimit((max + 1).toString()))
            assertNull(Engine.parseTorrentLimit("90000000000"))
            assertNull(Engine.parseTorrentLimit("-5"))
            assertFalse(Engine.setLimits(hashA, max + 1, 1))
            assertTrue(Engine.setLimits(hashA, max, 123))
            assertEquals(max to 123, Engine.limits(hashA))
            assertTrue(Engine.setLimits(hashA, 0, 0))
            assertEquals(0 to 0, Engine.limits(hashA))
        } finally { Engine.stopSession() }
    }
}
