package uk.jj.swarm.play

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.flow.MutableStateFlow
import uk.jj.swarm.Db
import uk.jj.swarm.Kind
import uk.jj.swarm.Prefs
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.StreamInfo
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/**
 * Lets the video player read a file that is still downloading. When the player asks for a part that has not
 * arrived yet, the read waits and tells the torrent engine to fetch those pieces first.
 */
@UnstableApi
class TorrentDataSource(private val info: StreamInfo) : BaseDataSource(true) {
    private val cache = uk.jj.swarm.engine.PieceCache.of(info)
    private var raf: RandomAccessFile? = null
    private var uri: Uri? = null
    private var pos = 0L
    private var remaining = 0L
    private var opened = false
    private var lastPiece = -1

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        pos = dataSpec.position
        if (pos > info.size) throw IOException("Position past end of file")
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(dataSpec.length, info.size - pos) else info.size - pos
        if (remaining > 0) waitPiece(((info.fileOffset + pos) / info.pieceLength).toInt())
        var waited = 0
        while (!info.file.exists()) { sleep(200); waited += 200; if (waited > 90000) throw IOException("The file has not started downloading yet") }
        raf = RandomAccessFile(info.file, "r")
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val abs = info.fileOffset + pos
        val piece = (abs / info.pieceLength).toInt()
        waitPiece(piece)
        // Each time the player moves into a new piece, ask for the ones after it, so it rarely has to stop and wait.
        if (piece != lastPiece) { lastPiece = piece; cache.want(piece + 1, info.window, info.lastPiece) }
        val pieceEnd = (piece + 1).toLong() * info.pieceLength - info.fileOffset
        val n = minOf(length.toLong(), remaining, pieceEnd - pos).toInt()
        val f = raf ?: throw IOException("closed")
        var r = -1; var tries = 0
        while (r <= 0) {
            f.seek(pos)
            r = f.read(buffer, offset, n)
            if (r <= 0) { if (++tries > 100) throw IOException("Could not read downloaded data"); sleep(100) }
        }
        pos += r; remaining -= r
        bytesTransferred(r)
        return r
    }

    private fun waitPiece(p: Int) {
        if (cache.has(p)) return
        cache.want(p, info.window, info.lastPiece)
        StreamStatus.waiting(info, p)
        try {
            var waited = 0
            while (!cache.has(p)) {
                sleep(250); waited += 250
                if (waited % 5000 == 0) cache.want(p, info.window, info.lastPiece)
                if (waited == 20000) cache.urgent(p)
                if (waited > 180000) throw IOException("Timed out waiting for this part of the video. Check seeders and connection.")
            }
        } finally { StreamStatus.arrived(info, p) }
    }

    private fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (e: InterruptedException) { throw InterruptedIOException() } }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try { raf?.close() } catch (e: Exception) { }
        raf = null
        if (opened) { opened = false; transferEnded() }
    }
}

/** What the player is waiting for, so the screen can say so and not just spin. */
object StreamStatus {
    @Volatile private var info: StreamInfo? = null
    @Volatile private var piece = -1
    @Volatile private var since = 0L

    fun waiting(i: StreamInfo, p: Int) { info = i; piece = p; since = System.currentTimeMillis() }
    fun arrived(i: StreamInfo, p: Int) { if (piece == p) piece = -1 }
    fun clear() { piece = -1; info = null }

    /** Two short lines for the screen, or null when nothing is being waited for. */
    fun text(): String? {
        val i = info ?: return null
        val p = piece
        if (p < 0) return null
        val tailFrom = i.lastPiece - ((8L * 1024 * 1024) / i.pieceLength).toInt().coerceAtLeast(1)
        val what = when {
            p - i.firstPiece <= i.window -> "Getting the start of the video"
            p >= tailFrom -> "Getting the index at the end of the file"
            else -> "Waiting for the next part to download"
        }
        val t = Engine.torrents.value.firstOrNull { it.hash == i.hash }
        val secs = (System.currentTimeMillis() - since) / 1000
        val blocked = Engine.blocked.value
        val swarm = when {
            blocked != null -> "Downloads are on hold: $blocked. Change this in Settings to watch now."
            t == null -> ""
            t.state == uk.jj.swarm.engine.TState.PAUSED -> "The torrent is paused. Resume it to carry on."
            t.state == uk.jj.swarm.engine.TState.ERROR -> "The torrent has a problem: ${t.error ?: "unknown"}"
            t.seeds + t.peers == 0 -> "Not connected to anyone sharing it right now"
            else -> "${t.seeds + t.peers} connected · ${uk.jj.swarm.Fmt.speed(t.dl.toLong())}"
        }
        return what + (if (secs >= 5) " (${secs}s)" else "…") + (if (swarm.isEmpty()) "" else "\n" + swarm)
    }
}

@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {
    private var status: android.widget.TextView? = null
    private var streaming = false
    private var opened = false
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private val statusTick = object : Runnable {
        override fun run() {
            val p = player
            val busy = p == null || p.playbackState == Player.STATE_BUFFERING || p.playbackState == Player.STATE_IDLE
            val t = if (!opened) (openNote ?: "Opening…") else if (busy && streaming) StreamStatus.text() else null
            status?.let { v -> v.text = t ?: ""; v.visibility = if (t == null) android.view.View.GONE else android.view.View.VISIBLE }
            if (p != null) checkPicture(p)
            ui.postDelayed(this, 500)
        }
    }
    private var player: ExoPlayer? = null
    private var path = ""

    // For noticing a video that plays with nothing to see, and saying so.
    private val parsers = Parsers()
    private val noPicture = NoPicture()
    private var found = Picture.Found.FINE
    private var firstPicture = false
    private var told = false
    private var box: AlertDialog? = null
    private var waitingBox = false

    /**
     * Says so, once, when there is sound but no picture to go with it: one this player doesn't know or the device can't
     * decode, or one that should have appeared by now. Waiting for a download is none of these, and neither is playing
     * on with the screen off or in a small window.
     */
    private fun checkPicture(p: ExoPlayer) {
        if (told || !opened || p.playerError != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val sound = Picture.hasSound(p.currentTracks)
        when (found) {
            Picture.Found.NONE -> return tell("Can't show the picture",
                (if (sound) "This player can play the sound, but it can't show the picture." else "This player can't show this video.") +
                    " The picture is in a format it doesn't know or this device can't decode, or the file has no picture.\n\nAnother player app may be able to show it.",
                if (sound) "Just the sound" else null)
            Picture.Found.DOUBTFUL -> return tell("The picture may not show",
                "This video has more colour detail than this device's decoder is made for, so the picture may be black or wrong.\n\nAnother player app may be able to show it.", "Play anyway")
            Picture.Found.FINE -> { }
        }
        if (firstPicture || !p.playWhenReady) return
        val stuck = parsers.stuckFor() > 1000
        val all = p.totalBufferedDuration >= 3000 || (p.duration > 0 && p.bufferedPosition >= p.duration)
        val playing = p.isPlaying && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
        if (!noPicture.tooLong(playing, p.playbackState == Player.STATE_BUFFERING && (all || stuck))) return
        if (stuck) { told = true; cantPlay(Picture.DAMAGED); return }
        waitingBox = true
        tell("No picture yet", (if (playing) "The sound is playing, but no picture has appeared." else "This device hasn't shown any picture for this video yet.") +
            "\n\nAnother player app may be able to show it.", if (playing) "Just the sound" else "Keep waiting")
    }

    /** Stops the video while it says [message]. [carryOn] is the button for playing it here all the same. */
    private fun tell(title: String, message: String, carryOn: String?) {
        told = true
        player?.pause()
        ask(title, message, carryOn)
    }

    private fun cantPlay(reason: String) = ask("Can't play this video", "$reason\n\nYou can try another player app.", null)

    private fun ask(title: String, message: String, carryOn: String?) {
        box?.dismiss()
        val b = AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("Open with…") { _, _ -> openElsewhere(); finish() }
            .setNegativeButton("Close") { _, _ -> finish() }
            .setOnCancelListener { finish() }
        if (carryOn != null) b.setNeutralButton(carryOn) { _, _ -> waitingBox = false; player?.play() }
        box = b.show().apply {
            listOf(AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE).forEach { which -> getButton(which)?.let { it.foreground = selected() } }
            getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
        }
    }

    /** An outline for the button the remote is on, which can be seen from across the room. */
    private fun selected() = android.graphics.drawable.StateListDrawable().apply {
        val d = resources.displayMetrics.density
        addState(intArrayOf(android.R.attr.state_focused), android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 6 * d; setColor(0x33FFFFFF); setStroke((2 * d).toInt().coerceAtLeast(2), 0xFFFFFFFF.toInt())
        })
    }

    private fun openElsewhere() {
        if (!path.startsWith("content://")) return uk.jj.swarm.Actions.openExternal(this, File(path))
        try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(path), "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (e: Exception) { }
    }

    @Volatile private var playHash: String? = null
    @Volatile private var openNote: String? = null

    /**
     * Gets the file ready to play from the torrent. A torrent added a moment ago may not have its file list yet:
     * wait for it (saying so on screen) rather than falling back to reading a file that is still empty.
     */
    private fun waitStream(hash: String, index: Int): StreamInfo? {
        // Make sure it is running and not waiting in the queue. Ended in onDestroy.
        if (playHash == null) { playHash = hash; Engine.playBegin(hash) }
        var waited = 0
        while (!isFinishing && !isDestroyed) {
            Engine.stream(hash, index)?.let { openNote = null; return it }
            openNote = "Getting the torrent's details…"
            if (waited > 120_000) break
            Thread.sleep(500); waited += 500
        }
        openNote = null
        return null
    }
    private var musicWasPlaying = false

    companion object {
        fun startUri(ctx: Context, uri: Uri) {
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("path", uri.toString()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }

        @Volatile private var lastStart = 0L
        @Volatile private var pending: String? = null     // asked to open, not on screen yet
        @Volatile private var showing: String? = null     // on screen now

        fun start(ctx: Context, file: File, title: String, hash: String? = null, index: Int = -1) {
            // A second tap while the player is opening, or already showing the same file, must not open another one.
            val now = android.os.SystemClock.elapsedRealtime()
            val path = file.absolutePath
            if (showing == path || (pending == path && now - lastStart < 8000)) return
            lastStart = now; pending = path
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("path", path).putExtra("title", title).putExtra("hash", hash).putExtra("index", index)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .apply { if (ctx !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val p = intent.getStringExtra("path") ?: return
        if (p == path) return            // the same video is already on screen
        setIntent(intent); recreate()
    }

    /** The screen stays on while a video plays, or is waiting for more of it to arrive, and may go off as usual once it is paused. */
    private fun stayAwake(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars()); systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        path = intent.getStringExtra("path") ?: run { finish(); return }
        val hash = intent.getStringExtra("hash")
        val index = intent.getIntExtra("index", -1)
        val file = File(path)
        val isContent = path.startsWith("content://")
        val mediaUri = if (isContent) Uri.parse(path) else Uri.fromFile(file)

        musicWasPlaying = Music.isPlaying()
        if (musicWasPlaying) Music.pause()

        val p = ExoPlayer.Builder(this, DefaultRenderersFactory(this).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON))
            .setMediaSourceFactory(DefaultMediaSourceFactory(this, parsers))
            .setUsePlatformDiagnostics(false)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true).build()
        player = p
        val view = PlayerView(this)
        view.player = p
        view.setShowSubtitleButton(true)
        view.setShowNextButton(false); view.setShowPreviousButton(false)
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        view.controllerShowTimeoutMs = 3500
        setContentView(view)

        // Status line under the spinner: says what is being waited for.
        val st = android.widget.TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 14f; gravity = android.view.Gravity.CENTER_HORIZONTAL
            setShadowLayer(4f, 0f, 1f, 0xFF000000.toInt()); text = "Opening…"
        }
        status = st
        val d = resources.displayMetrics.density
        addContentView(st, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.CENTER).apply { topMargin = (86 * d).toInt(); leftMargin = (24 * d).toInt(); rightMargin = (24 * d).toInt() })
        showing = path; if (pending == path) pending = null
        ui.post(statusTick)

        p.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (!events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) return
                val busy = player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING
                if (busy || !player.playWhenReady) stayAwake(player.playWhenReady)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (isFinishing || player !== p) return
                cantPlay(Picture.reason(error))
            }
            override fun onTracksChanged(tracks: Tracks) {
                found = Picture.look(tracks, !isContent && Kind.isAudio(file.name), Picture::decodes)
                ui.post { if (player === p) checkPicture(p) }
            }
            override fun onRenderedFirstFrame() {
                firstPicture = true
                // It turned up after all.
                if (waitingBox) { waitingBox = false; box?.dismiss(); box = null; p.play() }
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) { Db.get(this@PlayerActivity).savePosition(path, 0, p.duration.coerceAtLeast(0)); finish() }
            }
        })

        // Asking the engine about the file, and the database for the place last reached, can both take a moment
        // when the phone is busy. Neither may hold up the screen, so they run on their own thread.
        Thread({
            // A video opened from the Video tab or another app may still be downloading. If it belongs to one of
            // Swarm's torrents, read it through the torrent so it plays now rather than once it has finished.
            var h = hash; var ix = index
            if (!isContent && (h == null || ix < 0)) try { Engine.locate(file)?.let { h = it.first; ix = it.second } } catch (t: Throwable) { }
            val stream = try { if (!isContent && h != null && ix >= 0 && !Engine.fileComplete(h!!, ix)) waitStream(h!!, ix) else null } catch (t: Throwable) { null }
            val subs = ArrayList<MediaItem.SubtitleConfiguration>()
            if (stream == null && !isContent) try {
                val base = file.nameWithoutExtension
                file.parentFile?.listFiles()?.forEach { f ->
                    if (f.isFile && matchesSubtitle(base, f.nameWithoutExtension) && f != file) {
                        val mime = when (f.extension.lowercase()) { "srt" -> MimeTypes.APPLICATION_SUBRIP; "vtt" -> MimeTypes.TEXT_VTT; "ass", "ssa" -> MimeTypes.TEXT_SSA; else -> null }
                        if (mime != null) subs += MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f)).setMimeType(mime).setLabel(f.name.removePrefix(base).trim('.', ' ').ifBlank { "Subtitles" }).setSelectionFlags(0).build()
                    }
                }
            } catch (t: Throwable) { }
            val saved = try { Db.get(this).position(path) } catch (t: Throwable) { 0L }
            ui.post {
                if (isFinishing || isDestroyed || player !== p) return@post
                if (stream != null) {
                    streaming = true; Engine.streaming.incrementAndGet()
                    if (playHash == null) { playHash = stream.hash; Engine.playBegin(stream.hash) }
                    Toast.makeText(this, "Playing while it downloads. It may pause to wait for data.", Toast.LENGTH_LONG).show()
                    p.setMediaSource(ProgressiveMediaSource.Factory(DataSource.Factory { TorrentDataSource(stream) }, parsers).createMediaSource(MediaItem.fromUri(Uri.fromFile(file))))
                } else {
                    val b = MediaItem.Builder().setUri(mediaUri)
                    if (subs.isNotEmpty()) b.setSubtitleConfigurations(subs)
                    p.setMediaItem(b.build())
                }
                if (saved > 5000) p.seekTo(saved)
                p.prepare()
                p.playWhenReady = true
                opened = true
            }
        }, "swarm-player-open").start()
    }

    private fun savePos() {
        val p = player ?: return
        if (!opened) return
        val pos = p.currentPosition; val dur = p.duration
        val at = path; val app = applicationContext
        // The database can be busy. Never make the screen wait for it.
        Thread {
            try { if (dur > 0) Db.get(app).savePosition(at, if (pos > dur - 15000) 0 else pos, dur) else if (pos > 0) Db.get(app).savePosition(at, pos, 0) } catch (t: Throwable) { }
        }.start()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (automaticPictureInPicture(Prefs.bgVideo, Prefs.getB("autoPip", false), player?.isPlaying == true))
            try { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) } catch (e: Exception) { }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        (findViewById<android.view.View>(android.R.id.content) as? android.view.ViewGroup)?.getChildAt(0)?.let { v -> (v as? PlayerView)?.useController = !isInPictureInPictureMode }
    }

    override fun onStop() {
        super.onStop()
        savePos()
        if (!Prefs.bgVideo && !isInPictureInPictureMode) player?.pause()
    }

    override fun onDestroy() {
        savePos()
        ui.removeCallbacksAndMessages(null)
        if (showing == path) showing = null
        if (streaming) { streaming = false; Engine.streaming.decrementAndGet(); StreamStatus.clear() }
        playHash?.let { Engine.playEnd(it) }; playHash = null
        box?.dismiss(); box = null
        // Forgotten first: a player that is slow to let go reports that as an error, which has nothing to do with the video.
        val old = player; player = null
        old?.release()
        if (musicWasPlaying && Prefs.resumeMusic) Music.resume()
        super.onDestroy()
    }
}

internal fun automaticPictureInPicture(background: Boolean, pictureInPicture: Boolean, playing: Boolean): Boolean =
    background && pictureInPicture && playing

internal fun matchesSubtitle(video: String, subtitle: String): Boolean {
    if (video.equals(subtitle, ignoreCase = true)) return true
    if (!subtitle.startsWith("$video.", ignoreCase = true)) return false
    val suffix = subtitle.drop(video.length + 1)
    return suffix.isNotBlank() && suffix.split('.').all {
        it.lowercase() in setOf("forced", "sdh", "cc", "default") || it.matches(Regex("[A-Za-z]{2,3}([_-][A-Za-z]{2})?"))
    }
}

data class Track(val title: String, val artist: String, val album: String, val path: String, val duration: Long, val uri: Uri? = null)
data class MusicState(val title: String = "", val artist: String = "", val playing: Boolean = false, val active: Boolean = false, val position: Long = 0, val duration: Long = 0)

/** One music player for the whole app. The service only keeps it alive and shows the media notification. */
object Music {
    private var player: ExoPlayer? = null
    private var controller: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    val state = MutableStateFlow(MusicState())

    @OptIn(UnstableApi::class)
    fun get(ctx: Context): ExoPlayer {
        player?.let { return it }
        val p = ExoPlayer.Builder(ctx.applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ctx.applicationContext, Parsers()))
            .setUsePlatformDiagnostics(false)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true).build()
        p.addListener(object : Player.Listener {
            override fun onEvents(pl: Player, events: Player.Events) = publish()
        })
        player = p
        return p
    }

    fun publish() {
        val p = player ?: return
        val md = p.mediaMetadata
        state.value = MusicState(md.title?.toString() ?: "", md.artist?.toString() ?: "", p.isPlaying, p.mediaItemCount > 0, p.currentPosition.coerceAtLeast(0), p.duration.coerceAtLeast(0))
    }

    fun play(ctx: Context, tracks: List<Track>, index: Int) {
        if (tracks.isEmpty()) return
        val p = get(ctx)
        p.setMediaItems(tracks.map { t ->
            MediaItem.Builder().setUri(t.uri ?: Uri.fromFile(File(t.path))).setMediaId(t.path)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(t.title).setArtist(t.artist).setAlbumTitle(t.album).build()).build()
        }, index.coerceIn(0, maxOf(0, tracks.size - 1)), 0)
        p.prepare(); p.play()
        if (controller == null) try {
            controller = MediaController.Builder(ctx.applicationContext, SessionToken(ctx.applicationContext, ComponentName(ctx.applicationContext, MusicService::class.java))).buildAsync()
        } catch (e: Exception) { }
    }

    fun isPlaying() = player?.isPlaying == true
    fun pause() { player?.pause() }
    fun resume() { player?.play() }
    fun toggle() { player?.let { if (it.isPlaying) it.pause() else it.play() } }
    fun next() { player?.let { if (it.hasNextMediaItem()) it.seekToNextMediaItem() } }
    fun prev() { player?.let { if (it.currentPosition > 4000 || !it.hasPreviousMediaItem()) it.seekTo(0) else it.seekToPreviousMediaItem() } }
    fun seek(ms: Long) { player?.seekTo(ms) }
    fun shuffle(on: Boolean) { player?.shuffleModeEnabled = on }
    fun stop() { player?.let { it.stop(); it.clearMediaItems() }; publish() }
}

class MusicService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        session = MediaSession.Builder(this, Music.get(this)).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.release(); session = null
        super.onDestroy()
    }
}
