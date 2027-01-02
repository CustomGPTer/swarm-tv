package uk.jj.swarm.play

import androidx.annotation.OptIn
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi

/**
 * Checks the sizes inside an MP4's sections before the player reads them.
 *
 * Each section is a list of entries, and every entry starts with its own size. In a few of them Media3 steps on by that
 * size without checking it. A size of zero or less brings it back to where it has already been, so a damaged file kept
 * it going round for ever: no error, and a player that said "Opening…" until it was closed.
 *
 * The walk here takes the same steps as Media3's BoxParser, MetadataUtil and SmtaAtomUtil (1.8.0), and only asks
 * whether they would end. It changes nothing in a file whose sizes are sound.
 */
@OptIn(UnstableApi::class)
internal object BoxCheck {
    private const val HEADER = 8
    private val UDTA = code("udta"); private val META = code("meta"); private val HDLR = code("hdlr"); private val ILST = code("ilst")
    private val SMTA = code("smta"); private val SAUT = code("saut"); private val OWN = code("----"); private val MEAN = code("mean")
    private val NAME = code("name"); private val DATA = code("data"); private val STSD = code("stsd"); private val SINF = code("sinf")
    private val SCHI = code("schi"); private val TENC = code("tenc"); private val SV3D = code("sv3d"); private val PROJ = code("proj")
    private val FREE = code("free"); private val VTTC = code("vttc")

    private fun code(s: String) = s.fold(0) { n, c -> (n shl 8) or c.code }

    /**
     * [b] is one whole section, header included. Damaged tags (title, artist, place) are blanked, so the video still
     * plays without them. A damaged description of the picture or sound stops the read, and the player says the file is
     * damaged.
     */
    fun check(b: ByteArray) {
        if (b.size < HEADER) return
        val w = Walk(b)
        when (w.int(4)) {
            UDTA -> if (w.ends { tags() }.not()) blank(b)
            ILST -> if (w.ends { keyed() }.not()) blank(b)
            STSD -> if (w.ends { descriptions() }.not()) throw ParserException.createForMalformedContainer("An entry in the file has no size", null)
        }
    }

    /**
     * The same for one line of subtitles kept inside an MP4: how much of it can be read. What comes after that is only
     * its colours and styles, or damage.
     */
    fun subtitle(b: ByteArray, offset: Int, length: Int, web: Boolean): Int {
        var at = offset; val end = offset + length
        fun int(i: Int) = if (i < offset || i > end - 4) throw PastEnd() else ((b[i].toInt() and 255) shl 24) or ((b[i + 1].toInt() and 255) shl 16) or ((b[i + 2].toInt() and 255) shl 8) or (b[i + 3].toInt() and 255)
        try {
            if (!web) {
                if (length < 2) return length
                val text = ((b[at].toInt() and 255) shl 8) or (b[at + 1].toInt() and 255)
                if (text == 0) return length
                at += 2 + text
            }
            while (if (web) at < end else end - at >= HEADER) {
                val size = int(at); val type = int(at + 4)
                if (web && type == VTTC) {
                    var left = size - HEADER; at += HEADER
                    while (left > 0) { val n = int(at); if (n < HEADER) throw PastEnd(); at += n; left -= n }
                    continue
                }
                if (size <= 0) return at - offset
                if (size > end - at) throw PastEnd()
                at += size
            }
        } catch (_: PastEnd) { }   // an ordinary error in the parser
        return length
    }

    /** Leaves the section as a single empty entry of the same length. */
    private fun blank(b: ByteArray) {
        b.fill(0, HEADER, b.size)
        val n = b.size - HEADER
        if (n < HEADER) return
        for (i in 0 until 4) { b[HEADER + i] = (n ushr (24 - 8 * i)).toByte(); b[HEADER + 4 + i] = (FREE ushr (24 - 8 * i)).toByte() }
    }

    private class Endless : Exception() { override fun fillInStackTrace(): Throwable = this }
    private class PastEnd : Exception() { override fun fillInStackTrace(): Throwable = this }

    private class Walk(private val b: ByteArray) {
        fun int(at: Int): Int {
            if (at < 0 || at > b.size - 4) throw PastEnd()
            return ((b[at].toInt() and 255) shl 24) or ((b[at + 1].toInt() and 255) shl 16) or ((b[at + 2].toInt() and 255) shl 8) or (b[at + 3].toInt() and 255)
        }

        /** False only if Media3 would go round for ever. Running off the end is an ordinary error there, so that is fine. */
        fun ends(walk: Walk.() -> Unit): Boolean = try { walk(); true } catch (_: PastEnd) { true } catch (_: Endless) { false }

        /** The place after the entry at [at]. */
        private fun next(at: Int): Int {
            val size = int(at)
            if (size <= 0) throw Endless()
            if (size > b.size - at) throw PastEnd()
            return at + size
        }

        /** Goes through entries from [from] while the place is before [end]; [each] returns true to stop early. */
        private inline fun entries(from: Int, end: Int, each: (at: Int, type: Int) -> Boolean) {
            var at = from
            while (at < end) {
                if (each(at, int(at + 4))) return
                at = next(at)
            }
        }

        /** "udta": tags, possibly holding "meta" or Samsung's "smta". */
        fun tags() {
            var at = HEADER
            while (b.size - at >= HEADER) {
                when (int(at + 4)) { META -> meta(at, at + int(at)); SMTA -> samsung(at, at + int(at)) }
                at = next(at)
            }
        }

        private fun meta(at: Int, end: Int) {
            var from = at + HEADER
            if (int(from + 4) != HDLR) from += 4
            entries(from, end) { p, type -> if (type == ILST) list(p, p + int(p)); type == ILST }
        }

        private fun list(at: Int, end: Int) = entries(at + HEADER, end) { p, type ->
            if (type == OWN) entries(p + HEADER, p + int(p)) { q, t ->
                // For these two a size too small for its own header is an ordinary error.
                if ((t == MEAN || t == NAME) && int(q) < 12) throw PastEnd()
                false
            }
            false
        }

        private fun samsung(at: Int, end: Int) = entries(at + 12, end) { _, type -> type == SAUT }

        /** "ilst" on its own: entries named by number, each holding "data". */
        fun keyed() {
            var at = HEADER
            while (b.size - at > HEADER) {
                if (int(at + 4) > 0) entries(at + HEADER, at + int(at)) { _, type -> type == DATA }
                at = next(at)
            }
        }

        /** "stsd": only the three parts of it that Media3 steps through without checking. */
        fun descriptions() {
            for (i in 12..b.size - 4) when (int(i)) {
                SINF -> entries(i + 4, i - 4 + int(i - 4)) { p, type ->
                    if (type == SCHI) entries(p + HEADER, p + int(p)) { _, t -> t == TENC }
                    false
                }
                SV3D -> entries(i + 4, i - 4 + int(i - 4)) { _, type -> type == PROJ }
            }
        }
    }
}
