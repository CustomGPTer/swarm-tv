package uk.jj.swarm

import android.app.Application
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.Entry
import org.libtorrent4j.Priority
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SelectionRestoreRegressionTest {
    companion object { @BeforeClass @JvmStatic fun native() = NativeLib.load() }

    @Test fun newerPerFileSelectionsOverrideAReadableStaleResumeFile() {
        val context = RuntimeEnvironment.getApplication()
        Prefs.init(context)
        TvTransferPolicy.choose("")
        val original = Store.privateRoot(context)
        val content = File(original, "Test selection").apply { mkdirs() }
        File(content, "First.bin").writeBytes(ByteArray(32768) { 1 })
        File(content, "Second.bin").writeBytes(ByteArray(32768) { 2 })
        val bytes = TorrentBuilder().path(content).creator("fixture").generate().entry().bencode()
        val info = TorrentInfo.bdecode(bytes)
        val hash = info.infoHash().toHex()
        val files = info.files()
        val first = (0 until files.numFiles()).single { files.fileName(it) == "First.bin" }
        val second = (0 until files.numFiles()).single { files.fileName(it) == "Second.bin" }
        val previous = AddTorrentParams().apply {
            torrentInfo = info
            savePath = original.path
            filePriorities(Array(files.numFiles()) { Priority.DEFAULT })
        }
        val resumes = File(context.filesDir, "resume").apply { mkdirs() }
        val resume = AddTorrentParams.writeResumeData(previous)
        val infoEntry = requireNotNull(Entry.bdecode(bytes).dictionary()["info"])
        resume.swig().dict().put("info", infoEntry.swig())
        val stale = resume.bencode()
        assertNotNull(Engine.paramsFromResume(stale).torrentInfo)
        File(resumes, "$hash.resume").writeBytes(stale)
        File(resumes, "$hash.torrent").writeBytes(bytes)
        val preferences = org.json.JSONArray()
        repeat(files.numFiles()) { index ->
            preferences.put(if (index == second) Priority.TOP_PRIORITY.swig().toInt() else Priority.IGNORE.swig().toInt())
        }
        File(resumes, "$hash.selection").writeText(preferences.toString())
        Db.get(context).saveTorrent(TRow(hash, info.name(), System.currentTimeMillis(), true, false, false, true, false, "Fixture", original.path))
        try {
            Engine.start(context)
            val timeout = System.nanoTime() + 10_000_000_000L
            while (Engine.find(hash) == null && System.nanoTime() < timeout) Thread.sleep(25)
            val handle = requireNotNull(Engine.find(hash))
            assertEquals(Priority.IGNORE, handle.filePriority(first))
            assertEquals(Priority.TOP_PRIORITY, handle.filePriority(second))
        } finally { Engine.stopSession() }
    }
}
