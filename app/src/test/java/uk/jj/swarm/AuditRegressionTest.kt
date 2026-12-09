package uk.jj.swarm

import android.app.Application
import android.content.ContextWrapper
import android.os.Environment
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import uk.jj.swarm.play.automaticPictureInPicture
import uk.jj.swarm.play.matchesSubtitle
import uk.jj.swarm.search.Http
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuditRegressionTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun aWatchScanReadsAllPagesAndLeavesLaterInsertionsForTheNextRun() {
        val db = Db.get(context)
        repeat(205) { count -> assertTrue(db.dhtInsert("%040x".format(count), "Linux release $count", 100, 1, "")) }
        val snapshot = db.dhtSnapshot()
        val late = "%040x".format(205)
        assertTrue(db.dhtInsert(late, "Linux release 205", 100, 1, ""))
        val first = db.dhtWatchPage("Linux", 0, snapshot)
        val second = db.dhtWatchPage("Linux", first.last().id, snapshot)
        assertEquals(200, first.size)
        assertEquals(5, second.size)
        assertEquals(205, (first + second).map { it.hash }.toSet().size)
        assertEquals(listOf(late), db.dhtWatchPage("Linux", snapshot, db.dhtSnapshot()).map { it.hash })
    }

    @Test fun deletingOneFileKeepsTheRestOfItsJournalAcrossReopening() {
        val db = Db.get(context)
        val root = File(context.filesDir, "previous destination").path
        val first = "$root/first.mkv"
        val second = "$root/second.mkv"
        db.transaction { db.journalDelete(listOf(Db.FileDeletion("hash", root, first), Db.FileDeletion("hash", root, second))) }
        db.finishDelete("hash", first)
        db.close()
        assertEquals(listOf(Db.FileDeletion("hash", root, second)), db.pendingDeletes("hash"))
        db.finishDelete("hash", second)
        assertFalse(db.hasDeletion("hash"))
    }

    @Test fun backupPreservesPublicCategoriesAndFlagsRedactedEndpoints() {
        Prefs.init(context)
        val db = Db.get(context)
        val publicAddress = "https://example.test/rss?category=linux"
        val privateAddress = "https://example.test/account/rss?cat=42&token=must-stay-private"
        db.addFeed("Public", publicAddress, "", true)
        db.addFeed("Authenticated", privateAddress, "", true)
        val exported = Backup.export(context)
        assertFalse(exported.contains("must-stay-private"))
        val rows = JSONObject(exported).getJSONArray("feeds")
        val byName = (0 until rows.length()).map(rows::getJSONObject).associateBy { it.getString("name") }
        val publicFeed = byName.getValue("Public")
        assertEquals(publicAddress, publicFeed.getString("url"))
        assertTrue(publicFeed.getBoolean("auto"))
        assertFalse(publicFeed.getBoolean("review"))
        val privateFeed = byName.getValue("Authenticated")
        assertEquals(privateAddress.substringBefore("&"), privateFeed.getString("url"))
        assertFalse(privateFeed.getBoolean("auto"))
        assertTrue(privateFeed.getBoolean("review"))
    }

    @Test fun redirectsAndInlineV2MagnetsUseTheDownloadPolicy() {
        val v1 = "cd".repeat(20)
        val v2 = "ab".repeat(32)
        val link = "magnet:?xt=urn:btmh:1220$v2"
        assertEquals(link, Magnet.extract("""<a href="$link">Download</a>"""))
        assertEquals("$link&xt=urn:btih:$v1", Magnet.extract("""<a href="$link&amp;xt=urn:btih:$v1">Download</a>"""))
        assertFalse(Http.permitsDownloadRedirect("https://example.test/one", "http://example.test/two"))
        assertTrue(Http.permitsDownloadRedirect("http://example.test/one", "https://example.test/two"))
    }

    @Test fun watchIntakeRejectsOverLimitTorrentFiles() {
        val limit = Actions.MAX_TORRENT_BYTES
        assertEquals(limit, Actions.readTorrent(ByteArrayInputStream(ByteArray(limit))).size)
        assertThrows(Actions.TorrentTooLarge::class.java) {
            Actions.readTorrent(ByteArrayInputStream(ByteArray(limit + 1)))
        }
    }

    @Test fun privateCopyOnlyCompletesAfterOriginalIsGone() {
        val original = File(context.filesDir, "Gallery.mp4").apply { writeText("private move fixture") }
        val copy = File(context.cacheDir, original.name)
        assertTrue(Store.copyForPrivateMove(original, copy))
        assertEquals(original.readText(), copy.readText())
        assertFalse(Store.completePrivateMove(context, original, copy))
        assertFalse(Store.copyForPrivateMove(original, copy))
        assertTrue(copy.isFile)
        assertTrue(original.delete())
        assertTrue(Store.completePrivateMove(context, original, copy))
    }

    @Test fun looseMediaRootsFollowMountedDrivesInsteadOfTheCurrentDestination() {
        Prefs.init(context)
        TvTransferPolicy.choose("")
        val primary = requireNotNull(context.getExternalFilesDir(null))
        val external = File(context.cacheDir, "previous USB root").apply { mkdirs() }
        val usbDownloads = File(external, "Downloads").apply { mkdirs() }
        val video = File(usbDownloads, "Kept on USB.mkv").apply { writeText("media fixture") }
        val removableContext = object : ContextWrapper(context) {
            override fun getExternalFilesDirs(type: String?) = arrayOf(primary, external)
        }
        ShadowEnvironment.setExternalStorageState(external, Environment.MEDIA_MOUNTED)
        assertTrue(Store.roots(removableContext).any { it == usbDownloads && video.isFile })
        ShadowEnvironment.setExternalStorageState(external, Environment.MEDIA_UNMOUNTED)
        assertFalse(Store.roots(removableContext).contains(usbDownloads))
        assertTrue(video.isFile)
    }

    @Test fun backgroundAndPipControlsAndSubtitleVariantsAreIndependent() {
        assertFalse(automaticPictureInPicture(false, true, true))
        assertFalse(automaticPictureInPicture(true, false, true))
        assertFalse(automaticPictureInPicture(true, true, false))
        assertTrue(automaticPictureInPicture(true, true, true))
        assertTrue(matchesSubtitle("Series.S01E01", "Series.S01E01.en-GB.forced"))
        assertTrue(matchesSubtitle("Film", "Film.FR.sdh"))
        assertFalse(matchesSubtitle("Series.S01E01", "Series.S01E010.en"))
        assertFalse(matchesSubtitle("Film", "Film.2.en"))
        assertFalse(matchesSubtitle("Film", "Film Sequel.en"))
    }
}
