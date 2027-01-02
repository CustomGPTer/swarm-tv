package uk.jj.swarm

import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import uk.jj.swarm.play.Parsers
import uk.jj.swarm.play.Picture
import java.io.EOFException

/** An MP4 saved from a web stream plays, where it used to stop with "Unexpected ArrayIndexOutOfBoundsException". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WebStreamMp4Test {
    private fun file(name: String) = checkNotNull(javaClass.classLoader!!.getResourceAsStream(name)).use { it.readBytes() }

    private class Counter : TrackOutput by DiscardingTrackOutput() {
        private val discard = DiscardingTrackOutput()
        var samples = 0; var bytes = 0L; var format: Format? = null; val times = ArrayList<Long>()
        override fun format(f: Format) { format = f }
        override fun sampleData(i: androidx.media3.common.DataReader, n: Int, eof: Boolean, part: Int) = discard.sampleData(i, n, eof, part)
        override fun sampleData(d: androidx.media3.common.util.ParsableByteArray, n: Int, part: Int) = discard.sampleData(d, n, part)
        override fun sampleMetadata(t: Long, flags: Int, size: Int, offset: Int, crypto: TrackOutput.CryptoData?) { assertNull(crypto); samples++; bytes += size; times += t }
    }

    /** Reads the whole file the way the player does; returns samples, bytes and times for each track. */
    private fun readAll(b: ByteArray, factory: ExtractorsFactory): List<Triple<Int, Long, List<Long>>> {
        val source = ByteArrayDataSource(b).apply { open(androidx.media3.datasource.DataSpec(Uri.parse("swarm://play"))) }
        val input = DefaultExtractorInput(source, 0, b.size.toLong())
        val parser = factory.createExtractors(Uri.parse("file:///a.mp4"), emptyMap()).first {
            try { it.sniff(input) } catch (_: EOFException) { false } finally { input.resetPeekPosition() }
        }
        val tracks = java.util.TreeMap<Int, Counter>()
        parser.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int) = tracks.getOrPut(id) { Counter() }
            override fun endTracks() {}
            override fun seekMap(m: SeekMap) {}
        })
        val at = PositionHolder()
        while (true) when (parser.read(input, at)) { Extractor.RESULT_END_OF_INPUT -> break; Extractor.RESULT_SEEK -> fail("unexpected jump") }
        return tracks.values.map { assertNotNull(it.format); Triple(it.samples, it.bytes, it.times) }
    }

    @Test fun sectionsPointingAtAMissingDescriptionAreRead() {
        val good = readAll(file("stream-saved-good.mp4"), DefaultExtractorsFactory())
        assertEquals(listOf(24, 45), good.map { it.first })
        assertEquals("a normal file reads the same", good, readAll(file("stream-saved-good.mp4"), Parsers()))
        for (name in listOf("stream-saved-default.mp4", "stream-saved-sections.mp4")) {
            // What happened before. If this starts to pass, Media3 has fixed it and Parsers can go.
            val e = assertThrows(ArrayIndexOutOfBoundsException::class.java) { readAll(file(name), DefaultExtractorsFactory()) }
            assertEquals("Index 1 out of bounds for length 1", e.message)
            assertEquals(name, good, readAll(file(name), Parsers()))
        }
    }

    /** Stands in for the phone's decoders: takes every sample of one type as fast as it arrives, and counts them. */
    private class Taker(type: Int) : BaseRenderer(type) {
        private val holder = FormatHolder(); private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        @Volatile var taken = 0; private var done = false
        override fun getName() = "taker"
        override fun supportsFormat(format: Format) =
            RendererCapabilities.create(if (MimeTypes.getTrackType(format.sampleMimeType) == trackType) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE)
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            while (!done) {
                buffer.clear()
                when (readSource(holder, buffer, 0)) {
                    C.RESULT_NOTHING_READ -> return
                    C.RESULT_BUFFER_READ -> if (buffer.isEndOfStream) done = true else taken++
                }
            }
        }
        override fun isReady() = done || isSourceReady   // the player only reports a loading error to a decoder left waiting
        override fun isEnded() = done
    }

    /** Opens the file in the real player: the error it stops with, or null once every picture and sound has come through. */
    private fun open(name: String, factory: ExtractorsFactory): PlaybackException? {
        val picture = Taker(C.TRACK_TYPE_VIDEO); val sound = Taker(C.TRACK_TYPE_AUDIO)
        val p = ExoPlayer.Builder(RuntimeEnvironment.getApplication(), RenderersFactory { _, _, _, _, _ -> arrayOf(picture, sound) }).build()
        try {
            var error: PlaybackException? = null
            p.addListener(object : Player.Listener { override fun onPlayerError(e: PlaybackException) { error = e } })
            val b = file(name)
            p.setMediaSource(ProgressiveMediaSource.Factory(DataSource.Factory { ByteArrayDataSource(b) }, factory).createMediaSource(MediaItem.fromUri("swarm://play")))
            p.prepare(); p.playWhenReady = true
            val end = System.nanoTime() + 20_000_000_000L
            while (error == null && (picture.taken < 24 || sound.taken < 45) && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10)); Thread.sleep(10) }
            if (error == null) assertEquals(name, 24 to 45, picture.taken to sound.taken)
            return error
        } finally { p.release() }
    }

    @Test fun thePlayerPlaysIt() {
        for (name in listOf("stream-saved-default.mp4", "stream-saved-sections.mp4")) {
            assertNull(name, open(name, Parsers()))
            // The same failure as before, with the standard parsers, and what the screen would now say about one like it.
            val e = checkNotNull(open(name, DefaultExtractorsFactory()))
            assertTrue(e.cause!!.message!!, e.cause!!.message!!.startsWith("Unexpected ArrayIndexOutOfBoundsException"))
            assertEquals("This player couldn't read this file. It may be damaged.", Picture.reason(e))
        }
    }
}
