package uk.jj.swarm

import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentInfo
import java.io.File

/** The fixtures hash their own files before adding them, so the local peer can start in seed mode. */
internal fun SessionManager.seedFixture(info: TorrentInfo, directory: File) {
    val params = AddTorrentParams().apply {
        torrentInfo = info
        savePath = directory.absolutePath
        flags = flags.or_(TorrentFlags.SEED_MODE).and_(TorrentFlags.PAUSED.inv())
    }
    SessionHandle(swig()).asyncAddTorrent(params)
}

internal fun SessionManager.fixturePort(): Int {
    val session = SessionHandle(swig())
    var port = session.listenPort
    repeat(20) {
        if (port > 0) return port
        Thread.sleep(100)
        port = session.listenPort
    }
    org.junit.Assume.assumeTrue("The host must allow libtorrent to bind a loopback listener", port > 0)
    return port
}
