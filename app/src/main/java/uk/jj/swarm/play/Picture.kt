package uk.jj.swarm.play

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.util.CodecSpecificDataUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.upstream.Loader

/**
 * Whether a video will really show a picture, so the player can say so when it won't. Without this it played the sound
 * over a black screen and said nothing.
 */
@OptIn(UnstableApi::class)
internal object Picture {
    enum class Found {
        /** There is a picture, and this device can show it (or there isn't meant to be one). */
        FINE,
        /** No picture that can be shown. The player leaves a picture type it doesn't know off its list without an error. */
        NONE,
        /** More colour than this device's decoder is made for. The player tries it all the same, and it is often black. */
        DOUBTFUL
    }

    /** [sound]: the file is music, so no picture is expected. [decodes] answers for a picture on this device. */
    fun look(tracks: Tracks, sound: Boolean, decodes: (Format) -> Boolean): Found {
        if (tracks.isEmpty || sound) return Found.FINE
        val picture = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (picture.isEmpty() || !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) return Found.NONE
        return if (picture.any { g -> (0 until g.length).any { g.isTrackSupported(it, true) && decodes(g.getTrackFormat(it)) } }) Found.FINE else Found.DOUBTFUL
    }

    /** True if there is sound to go on listening to. */
    fun hasSound(tracks: Tracks) = tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, true)

    /**
     * True for a picture with more than ordinary 8-bit 4:2:0 colour, from the codec text in the file ("avc1.6E0028" is
     * 10-bit H.264). Only these are checked against the decoder's list: devices are made for the ordinary ones, and some
     * leave those off the list.
     */
    fun isDemanding(codecs: String?): Boolean {
        val p = codecs?.trim()?.split('.') ?: return false
        val profile = p.getOrNull(1) ?: return false
        return when (p[0]) {
            "avc1", "avc2", "avc3", "avc4" -> profile.take(2).toIntOrNull(16)?.let { it !in setOf(66, 77, 88, 100) } ?: false
            "hvc1", "hev1" -> profile.trimStart('A', 'B', 'C') !in setOf("1", "3")
            "vp09" -> profile != "00"
            "av01" -> (p.getOrNull(3) ?: "08") != "08" || profile != "0"
            else -> false
        }
    }

    /** Whether a decoder on this device is made for this picture. */
    fun decodes(f: Format): Boolean {
        if (!isDemanding(f.codecs)) return true
        // A decoder for plain 10-bit also shows HDR, though not every device lists that separately.
        return listOf(f, f.buildUpon().setColorInfo(null).build()).any { g ->
            CodecSpecificDataUtil.getCodecProfileAndLevel(g) != null && try {
                MediaCodecUtil.getDecoderInfosSoftMatch(MediaCodecSelector.DEFAULT, g, false, false).any { it.isFormatFunctionallySupported(g) }
            } catch (_: MediaCodecUtil.DecoderQueryException) { true }
        }
    }

    /** What went wrong, in plain words where the error is about the file itself. */
    fun reason(error: PlaybackException): String = when {
        error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> DAMAGED
        error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "This player can't open this kind of file, or the file is damaged."
        error.errorCode in 4000..4999 -> "This device couldn't decode this video."
        error.cause is Loader.UnexpectedLoaderException -> "This player couldn't read this file. It may be damaged."
        else -> error.cause?.message ?: error.message ?: "Unknown error"
    }

    const val DAMAGED = "This file looks damaged, so it can't be read."
}

/**
 * Notices a player that is running with nothing to see. It is asked every [step] ms, and answers true once there has
 * been no picture for too long.
 */
internal class NoPicture(private val step: Long = 500) {
    private var soundOnly = 0L
    private var waiting = 0L

    /**
     * [playing]: the clock is moving, and there is a picture that hasn't appeared. [stalled]: it isn't moving, though the
     * file has been read and nothing is being waited for.
     */
    fun tooLong(playing: Boolean, stalled: Boolean): Boolean {
        if (playing) soundOnly += step
        waiting = if (stalled) waiting + step else 0
        return soundOnly >= PLAYING || waiting >= STALLED
    }

    companion object { const val PLAYING = 4_000L; const val STALLED = 10_000L }
}
