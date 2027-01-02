package uk.jj.swarm.play

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractorInput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.mp4.Track
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser

/**
 * The player's file parsers, with two gaps closed.
 *
 * 1. MP4 files saved from a web stream are made of many short sections, and each section says which entry in the track's
 * list of descriptions it uses. Some tools remove an entry and leave the sections pointing at the old number. Media3
 * looks that number up without checking it, so the file stopped with "ArrayIndexOutOfBoundsException: length=1;
 * index=1" (Track.getSampleDescriptionEncryptionBox, the same in every version up to 1.11.2). The lookup is only for
 * copy protection, so for a track that has none it is taken away and the file plays.
 *
 * 2. A damaged MP4 could keep the parser going round for ever. See [BoxCheck], and [stuckFor] for anything else.
 */
@UnstableApi
internal class Parsers : ExtractorsFactory {
    private val standard = DefaultExtractorsFactory()
    private var subtitles: SubtitleParser.Factory = CheckedText(DefaultSubtitleParserFactory())
    private var readSubtitles = true
    private var dependencyCodecs = 0

    init { standard.setSubtitleParserFactory(subtitles) }

    @Synchronized override fun setSubtitleParserFactory(factory: SubtitleParser.Factory): ExtractorsFactory = apply {
        subtitles = CheckedText(factory); standard.setSubtitleParserFactory(subtitles)
    }

    @Deprecated("Follows Media3")
    @Suppress("DEPRECATION")
    @Synchronized override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ExtractorsFactory = apply {
        readSubtitles = enabled; standard.experimentalSetTextTrackTranscodingEnabled(enabled)
    }

    @Synchronized override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: @C.VideoCodecFlags Int): ExtractorsFactory = apply {
        dependencyCodecs = codecs; standard.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs)
    }

    override fun createExtractors(): Array<Extractor> = createExtractors(Uri.EMPTY, emptyMap())

    @Synchronized override fun createExtractors(uri: Uri, headers: Map<String, List<String>>): Array<Extractor> {
        val list = standard.createExtractors(uri, headers)
        for (i in list.indices) if (list[i].javaClass == FragmentedMp4Extractor::class.java) list[i] = Sections(
            subtitles,
            FragmentedMp4Extractor.codecsToParseWithinGopSampleDependenciesAsFlags(dependencyCodecs) or
                if (readSubtitles) 0 else FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA
        )
        return Array(list.size) { Watched(list[it]) }
    }

    /** When the parser last asked for more of the file, while it is working on it; 0 while it isn't. */
    @Volatile private var lastAsked = 0L

    /** How long, in milliseconds, a parser has been working without asking for any more of the file. */
    fun stuckFor(): Long = lastAsked.let { if (it == 0L) 0 else (now() - it).coerceAtLeast(0) }

    private fun now() = System.nanoTime() / 1_000_000 or 1

    /** One of Media3's parsers, reading through [Checked]. */
    private inner class Watched(private val parser: Extractor) : Extractor {
        private var from: ExtractorInput? = null
        private var checked: ExtractorInput? = null
        private val mp4 = parser.underlyingImplementation.let { it is Mp4Extractor || it is FragmentedMp4Extractor }

        override fun sniff(input: ExtractorInput) = parser.sniff(input)
        override fun getSniffFailureDetails() = parser.sniffFailureDetails
        override fun init(output: ExtractorOutput) = parser.init(output)
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            val i = checked.takeIf { from === input } ?: Checked(input, mp4).also { from = input; checked = it }
            lastAsked = now()
            try { return parser.read(i, seekPosition) } finally { lastAsked = 0 }
        }
        override fun seek(position: Long, timeUs: Long) { from = null; checked = null; parser.seek(position, timeUs) }
        override fun release() { from = null; checked = null; parser.release() }
        override fun getUnderlyingImplementation(): Extractor = parser.underlyingImplementation
    }

    /** The file as the parser reads it. Waiting for a download doesn't count as being stuck. */
    private inner class Checked(input: ExtractorInput, private val mp4: Boolean) : ForwardingExtractorInput(input) {
        private inline fun <T> asking(ask: () -> T): T { lastAsked = 0; try { return ask() } finally { lastAsked = now() } }

        override fun readFully(target: ByteArray, offset: Int, length: Int) {
            asking { super.readFully(target, offset, length) }
            // The MP4 parsers read each section into an array of exactly its size, after an 8-byte header.
            if (mp4 && offset == 8 && target.size == offset + length) BoxCheck.check(target)
        }
        override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean) = asking { super.readFully(target, offset, length, allowEndOfInput) }
        override fun read(buffer: ByteArray, offset: Int, length: Int) = asking { super.read(buffer, offset, length) }
        override fun skip(length: Int) = asking { super.skip(length) }
        override fun skipFully(length: Int) = asking { super.skipFully(length) }
        override fun skipFully(length: Int, allowEndOfInput: Boolean) = asking { super.skipFully(length, allowEndOfInput) }
        override fun peek(target: ByteArray, offset: Int, length: Int) = asking { super.peek(target, offset, length) }
        override fun peekFully(target: ByteArray, offset: Int, length: Int) = asking { super.peekFully(target, offset, length) }
        override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean) = asking { super.peekFully(target, offset, length, allowEndOfInput) }
        override fun advancePeekPosition(length: Int) = asking { super.advancePeekPosition(length) }
        override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean) = asking { super.advancePeekPosition(length, allowEndOfInput) }
    }

    /** The subtitle types kept inside an MP4 are made of sized entries too, with the same gap. */
    private class CheckedText(private val from: SubtitleParser.Factory) : SubtitleParser.Factory {
        override fun supportsFormat(format: Format) = from.supportsFormat(format)
        override fun getCueReplacementBehavior(format: Format) = from.getCueReplacementBehavior(format)
        override fun create(format: Format): SubtitleParser {
            val parser = from.create(format)
            val web = format.sampleMimeType == MimeTypes.APPLICATION_MP4VTT
            if (!web && format.sampleMimeType != MimeTypes.APPLICATION_TX3G) return parser
            return object : SubtitleParser {
                override fun parse(data: ByteArray, offset: Int, length: Int, outputOptions: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>) =
                    parser.parse(data, offset, BoxCheck.subtitle(data, offset, length, web), outputOptions, output)
                override fun reset() = parser.reset()
                override fun getCueReplacementBehavior() = parser.cueReplacementBehavior
            }
        }
    }

    private class Sections(subtitles: SubtitleParser.Factory, flags: Int) : FragmentedMp4Extractor(subtitles, flags) {
        override fun modifyTrack(track: Track?): Track? = track?.let { withoutUnusedLookup(it) }
    }

    companion object {
        /** More descriptions than any real file lists. */
        private const val MOST = 64

        /** The same track with no copy-protection list, or [t] itself if any of its descriptions is copy-protected. */
        internal fun withoutUnusedLookup(t: Track): Track {
            // The list has no length to ask for, so go through it until it ends.
            for (i in 0 until MOST) {
                val entry = try { t.getSampleDescriptionEncryptionBox(i) } catch (_: IndexOutOfBoundsException) { break }
                if (entry != null) return t
            }
            return Track(t.id, t.type, t.timescale, t.movieTimescale, t.durationUs, t.mediaDurationUs, t.format,
                t.sampleTransformation, null, t.nalUnitLengthFieldLength, t.editListDurations, t.editListMediaTimes)
        }
    }
}
