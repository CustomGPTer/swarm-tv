package uk.jj.swarm

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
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
import org.robolectric.annotation.Config
import uk.jj.swarm.play.Parsers
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException

/** A damaged MP4 can no longer keep the player opening for ever. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DamagedFilesTest {
    private val tiny = checkNotNull(javaClass.classLoader!!.getResourceAsStream("tiny.mp4")).use { it.readBytes() }

    private fun box(type: String, vararg parts: ByteArray, size: Int? = null): ByteArray {
        val body = parts.fold(ByteArray(0)) { a, b -> a + b }
        return ByteArrayOutputStream().also { o -> DataOutputStream(o).run { writeInt(size ?: (8 + body.size)); write(type.toByteArray(Charsets.ISO_8859_1)); write(body) } }.toByteArray()
    }
    private fun int(vararg v: Int) = ByteArrayOutputStream().also { o -> DataOutputStream(o).run { v.forEach { writeInt(it) } } }.toByteArray()
    private fun kind(of: String) = box("hdlr", int(0, 0), of.toByteArray(), ByteArray(13))
    private val hdlr = kind("mdir")
    private fun data(text: String) = box("data", int(1, 0), text.toByteArray())
    private fun meta(vararg inside: ByteArray) = box("meta", int(0), hdlr, *inside)

    private fun intAt(b: ByteArray, i: Int) = java.nio.ByteBuffer.wrap(b).getInt(i)
    /** Where the first [type] in the index starts. */
    private fun find(b: ByteArray, type: String) = String(b, Charsets.ISO_8859_1).let { it.indexOf(type, it.lastIndexOf("moov")) - 4 }

    /** The sample video with [extra] added at the end of its index, which is at the end of the file. */
    private fun with(extra: ByteArray): ByteArray {
        val at = find(tiny, "moov"); assertEquals("the index is last", tiny.size, at + intAt(tiny, at))
        return (tiny + extra).also { java.nio.ByteBuffer.wrap(it).putInt(at, intAt(tiny, at) + extra.size) }
    }

    /** The sample video with [extra] added to the end of the description of its picture. */
    private fun withDescription(extra: ByteArray): ByteArray {
        val entry = find(tiny, "avc1"); val end = entry + intAt(tiny, entry)
        val b = tiny.copyOfRange(0, end) + extra + tiny.copyOfRange(end, tiny.size)
        val moov = find(tiny, "moov"); val trak = find(tiny, "trak")
        for (at in listOf(moov, trak, find(tiny, "mdia"), find(tiny, "minf"), find(tiny, "stbl"), find(tiny, "stsd"), entry)) java.nio.ByteBuffer.wrap(b).putInt(at, intAt(tiny, at) + extra.size)
        return b
    }

    private class Counter : TrackOutput by DiscardingTrackOutput() {
        private val discard = DiscardingTrackOutput(); var samples = 0; var bytes = 0L; var format: Format? = null
        override fun format(f: Format) { format = f }
        override fun sampleData(i: DataReader, n: Int, eof: Boolean, part: Int) = discard.sampleData(i, n, eof, part)
        override fun sampleData(d: ParsableByteArray, n: Int, part: Int) = discard.sampleData(d, n, part)
        override fun sampleMetadata(t: Long, flags: Int, size: Int, offset: Int, crypto: TrackOutput.CryptoData?) { samples++; bytes += size }
    }

    private sealed class Result { data class Read(val tracks: List<Pair<Int, Long>>) : Result(); data class Failed(val e: Throwable) : Result(); data object Endless : Result() }

    /** Reads the whole file as the player does, giving up on it after [limit] ms. */
    private fun read(b: ByteArray, factory: ExtractorsFactory, limit: Long = 5000): Result {
        var result: Result = Result.Endless
        val t = Thread {
            result = try {
                var at = 0L
                val source = DataReader { o, off, n -> if (at >= b.size) C.RESULT_END_OF_INPUT else minOf(n, (b.size - at).toInt()).also { System.arraycopy(b, at.toInt(), o, off, it); at += it } }
                var input = DefaultExtractorInput(source, 0, b.size.toLong())
                val parser = factory.createExtractors(Uri.parse("file:///a.mp4"), emptyMap()).first { try { it.sniff(input) } catch (_: EOFException) { false } finally { input.resetPeekPosition() } }
                val tracks = java.util.TreeMap<Int, Counter>()
                parser.init(object : ExtractorOutput { override fun track(id: Int, type: Int) = tracks.getOrPut(id) { Counter() }; override fun endTracks() {}; override fun seekMap(m: SeekMap) {} })
                val go = PositionHolder()
                while (true) when (parser.read(input, go)) { Extractor.RESULT_END_OF_INPUT -> break; Extractor.RESULT_SEEK -> { at = go.position; input = DefaultExtractorInput(source, at, b.size.toLong()) } }
                Result.Read(tracks.values.map { assertNotNull(it.format); it.samples to it.bytes })
            } catch (e: ThreadDeath) { throw e } catch (e: Throwable) { Result.Failed(e) }
        }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        t.join(limit)
        // There is no way to stop a thread that is going round for ever, which is why the check has to come first.
        return if (t.isAlive) Result.Endless else result
    }

    /** Entries with a size that leads nowhere, in each place the main player steps through without checking. */
    private val damagedTags by lazy {
        val none = int(0); val long = ByteArray(40)
        mapOf(
            "tags" to box("udta", box("free", long, size = 0)),
            "tags, all zeros" to box("udta", ByteArray(16)),
            "tags, a size below zero" to box("udta", box("free", long), box("free", long, size = -48)),
            "meta" to box("udta", meta(box("free", long, size = 0))),
            "title" to box("udta", meta(box("ilst", box("\u00a9nam", data("A name"), size = 0), long))),
            "a maker's own tag" to box("udta", meta(box("ilst", box("----", box("mean", none, "a.b".toByteArray()), box("name", none, "c".toByteArray()), box("what", long, size = 0))))),
            "Samsung" to box("udta", box("smta", none, box("free", long, size = 0))),
            "numbered tags" to box("meta", int(0), kind("mdta"), box("keys", int(0, 1), box("mdta", "k".toByteArray())), box("ilst", box("\u0000\u0000\u0000\u0001", data("v")), box("\u0000\u0000\u0000\u0001", box("free", long, size = 0)))),
        )
    }

    @Test fun damagedTagsAreLeftOutAndTheVideoPlays() {
        val good = read(tiny, DefaultExtractorsFactory()) as Result.Read
        assertEquals(2, good.tracks.size); assertEquals(10, good.tracks[0].first)
        assertEquals("a sound file reads the same", good, read(tiny, Parsers()))
        for ((what, extra) in damagedTags) {
            // Media3's own readers go round for ever on every one of these. That isn't shown here, because a thread
            // that is going round can't be stopped, and would slow down every test after this one.
            assertEquals(what, good, read(with(extra), Parsers()))
        }
    }

    @Test fun aDamagedDescriptionIsAnErrorNotAnEndlessWait() {
        val long = ByteArray(40)
        val locked = box("sinf", box("frma", "avc1".toByteArray()), box("schm", int(0), "cenc".toByteArray(), int(0x10000)), box("schi", box("free", long, size = 0)))
        for ((what, extra) in mapOf("360° video" to box("sv3d", box("free", long, size = 0)), "copy protection" to box("sinf", box("free", long, size = 0)), "its key" to locked)) {
            val r = read(withDescription(extra), Parsers())
            assertTrue("$what: $r", (r as? Result.Failed)?.e is ParserException)
        }
        // A sound description still plays, including one with this part in it.
        assertTrue(read(withDescription(box("sv3d", box("svhd", int(0)), box("proj", box("prhd", ByteArray(16))))), Parsers()) is Result.Read)
    }

    @Test fun damagedSubtitlesKeepTheirWords() {
        val text = "Hello".toByteArray(); val line = byteArrayOf(0, 5) + text
        val styles = box("styl", byteArrayOf(0, 1, 0, 0, 0, 5, 0, 1, 1, 12, -1, -1, -1, -1)); val cue = box("vttc", box("sttg", "line:1".toByteArray()), box("payl", text))
        fun words(mime: String, b: ByteArray, before: Int = 0): List<String> {
            var made: androidx.media3.extractor.text.SubtitleParser.Factory? = null
            // The same one the file parsers are given.
            Parsers().javaClass.getDeclaredField("subtitles").apply { isAccessible = true }.get(Parsers()).let { made = it as androidx.media3.extractor.text.SubtitleParser.Factory }
            val p = made!!.create(Format.Builder().setSampleMimeType(mime).build()); val out = ArrayList<String>()
            val all = ByteArray(before) + b
            val t = Thread { p.parse(all, before, b.size, androidx.media3.extractor.text.SubtitleParser.OutputOptions.allCues()) { c -> out += c.cues.map { it.text.toString() } } }.apply { isDaemon = true; start() }
            t.join(5000); assertFalse("still going", t.isAlive); return out
        }
        val tx = androidx.media3.common.MimeTypes.APPLICATION_TX3G; val web = androidx.media3.common.MimeTypes.APPLICATION_MP4VTT
        for (before in listOf(0, 9)) {
            for (extra in listOf(ByteArray(0), styles, styles + styles, box("free", ByteArray(20), size = 0), styles + box("free", ByteArray(20), size = -30), ByteArray(12))) assertEquals(listOf("Hello"), words(tx, line + extra, before))
            for (extra in listOf(ByteArray(0), box("vtta", ByteArray(4)), box("vtta", ByteArray(20), size = 0), box("vtta", ByteArray(20), size = -20), ByteArray(12))) assertEquals(listOf("Hello"), words(web, cue + extra, before))
        }
        assertEquals(listOf("Hello", "Hello"), words(web, cue + cue))
    }

    @Test fun soundTagsAreKept() {
        val seen = ArrayList<String>()
        val tags = box("udta", meta(box("ilst", box("\u00a9nam", data("A name")), box("----", box("mean", int(0), "com.a".toByteArray()), box("name", int(0), "b".toByteArray()), data("c")))))
        for (factory in listOf(DefaultExtractorsFactory(), Parsers())) {
            val b = with(tags); var at = 0L
            val source = DataReader { o, off, n -> if (at >= b.size) -1 else minOf(n, (b.size - at).toInt()).also { System.arraycopy(b, at.toInt(), o, off, it); at += it } }
            var input = DefaultExtractorInput(source, 0, b.size.toLong())
            val parser = factory.createExtractors(Uri.parse("file:///a.mp4"), emptyMap()).first { try { it.sniff(input) } catch (_: EOFException) { false } finally { input.resetPeekPosition() } }
            var text = ""
            parser.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int) = object : TrackOutput by DiscardingTrackOutput() { private val d = DiscardingTrackOutput()
                    override fun format(f: Format) { text += " " + f.metadata }
                    override fun sampleData(i: DataReader, n: Int, eof: Boolean, part: Int) = d.sampleData(i, n, eof, part) }
                override fun endTracks() {}; override fun seekMap(m: SeekMap) {} })
            val go = PositionHolder()
            while (text.isEmpty()) if (parser.read(input, go) == Extractor.RESULT_SEEK) { at = go.position; input = DefaultExtractorInput(source, at, b.size.toLong()) }
            seen += text
        }
        assertTrue(seen[0], seen[0].contains("A name")); assertEquals(seen[0], seen[1])
    }

    @Test fun aParserThatStopsAskingIsNoticedAndADownloadIsNot() {
        val p = Parsers(); var slow = -1L
        val b = tiny; var at = 0
        val source = DataReader { o, off, n ->
            if (at > 100 && slow < 0) { Thread.sleep(300); slow = p.stuckFor() }   // the download is late
            if (at >= b.size) -1 else minOf(n, b.size - at).also { System.arraycopy(b, at, o, off, it); at += it } }
        val input = DefaultExtractorInput(source, 0, b.size.toLong())
        val parser = p.createExtractors(Uri.parse("file:///a.mp4"), emptyMap()).first { try { it.sniff(input) } catch (_: EOFException) { false } finally { input.resetPeekPosition() } }
        var worked = 0L
        parser.init(object : ExtractorOutput { override fun track(id: Int, type: Int) = DiscardingTrackOutput(); override fun seekMap(m: SeekMap) {}
            override fun endTracks() { Thread.sleep(300); worked = p.stuckFor() } })   // the parser is busy
        val go = PositionHolder(); assertEquals(0, p.stuckFor())
        at = 0; val again = DefaultExtractorInput(source, 0, b.size.toLong()); parser.seek(0, 0)
        while (parser.read(again, go) == Extractor.RESULT_CONTINUE) { }
        assertTrue("waiting for a download: $slow", slow in 0..50)
        assertTrue("working on its own: $worked", worked >= 250)
        assertEquals(0, p.stuckFor())
    }
}
