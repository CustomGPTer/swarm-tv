package uk.jj.swarm

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import uk.jj.swarm.play.NoPicture
import uk.jj.swarm.play.Picture
import uk.jj.swarm.play.Picture.Found

/** A video that would play as sound over a black screen is noticed, and one that plays properly is left alone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PictureTest {
    private fun format(mime: String, codecs: String? = null, color: ColorInfo? = null) = Format.Builder().setSampleMimeType(mime).setCodecs(codecs).setColorInfo(color).setWidth(1280).setHeight(720).build()
    private val sound = format(MimeTypes.AUDIO_AAC, "mp4a.40.2")
    private fun tracks(vararg t: Pair<Format, Int>) = Tracks(t.map { (f, support) -> Tracks.Group(TrackGroup(f), false, intArrayOf(support), booleanArrayOf(true)) })

    private fun decoder(mime: String, vararg profiles: Int) {
        val f = MediaFormat.createVideoFormat(mime, 1920, 1080)
        val levels = profiles.map { p -> CodecProfileLevel().apply { profile = p; level = if (mime == MimeTypes.VIDEO_H265) CodecProfileLevel.HEVCHighTierLevel62 else CodecProfileLevel.AVCLevel52 } }.toTypedArray()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName("c2.test.${mime.substringAfter('/')}.decoder").setCapabilities(
            MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder().setMediaFormat(f).setProfileLevels(levels).setColorFormats(intArrayOf(0x7F420888)).build()).build())
    }

    @Before @After fun clear() { ShadowMediaCodecList.reset(); MediaCodecUtil.clearDecoderInfoCache() }

    @Test fun aPictureThePlayerLeftOutIsNoticed() {
        val only = tracks(sound to C.FORMAT_HANDLED)
        assertEquals(Found.NONE, Picture.look(only, false) { true })
        assertEquals("music isn't meant to have one", Found.FINE, Picture.look(only, true) { true })
        assertEquals("nothing listed yet", Found.FINE, Picture.look(Tracks.EMPTY, false) { true })
        assertTrue(Picture.hasSound(only)); assertFalse(Picture.hasSound(tracks(sound to C.FORMAT_UNSUPPORTED_SUBTYPE))); assertFalse(Picture.hasSound(Tracks.EMPTY))
    }

    @Test fun whatThePlayerCanShowIsLeftAlone() {
        val h264 = format(MimeTypes.VIDEO_H264, "avc1.640028")
        assertEquals(Found.FINE, Picture.look(tracks(h264 to C.FORMAT_HANDLED, sound to C.FORMAT_HANDLED), false, Picture::decodes))
        assertEquals("a silent video", Found.FINE, Picture.look(tracks(h264 to C.FORMAT_HANDLED), false, Picture::decodes))
        assertEquals("bigger than the device promises", Found.FINE, Picture.look(tracks(h264 to C.FORMAT_EXCEEDS_CAPABILITIES, sound to C.FORMAT_HANDLED), false, Picture::decodes))
        assertEquals("a picture with sound that won't play", Found.FINE, Picture.look(tracks(h264 to C.FORMAT_HANDLED, sound to C.FORMAT_UNSUPPORTED_SUBTYPE), false, Picture::decodes))
        assertEquals(Found.NONE, Picture.look(tracks(h264 to C.FORMAT_UNSUPPORTED_SUBTYPE, sound to C.FORMAT_HANDLED), false, Picture::decodes))
    }

    @Test fun aColourDepthTheDeviceIsNotMadeForIsDoubtful() {
        val ten = format(MimeTypes.VIDEO_H264, "avc1.6E0028")
        decoder(MimeTypes.VIDEO_H264, CodecProfileLevel.AVCProfileBaseline, CodecProfileLevel.AVCProfileMain, CodecProfileLevel.AVCProfileHigh)
        for (support in listOf(C.FORMAT_EXCEEDS_CAPABILITIES, C.FORMAT_HANDLED))
            assertEquals(Found.DOUBTFUL, Picture.look(tracks(ten to support, sound to C.FORMAT_HANDLED), false, Picture::decodes))
        clear()
        decoder(MimeTypes.VIDEO_H264, CodecProfileLevel.AVCProfileHigh, CodecProfileLevel.AVCProfileHigh10)
        assertEquals("a device that is made for it", Found.FINE, Picture.look(tracks(ten to C.FORMAT_HANDLED, sound to C.FORMAT_HANDLED), false, Picture::decodes))
    }

    @Test fun hdrStaysOnADecoderForTenBitColour() {
        val hdr = ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorRange(C.COLOR_RANGE_LIMITED).setColorTransfer(C.COLOR_TRANSFER_ST2084).build()
        decoder(MimeTypes.VIDEO_H265, CodecProfileLevel.HEVCProfileMain, CodecProfileLevel.HEVCProfileMain10)
        assertTrue(Picture.decodes(format(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", hdr)))
        assertTrue(Picture.decodes(format(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0")))
        assertFalse("4:2:2 and 12-bit, which Android has no name for", Picture.decodes(format(MimeTypes.VIDEO_H265, "hvc1.4.10.L93.9D.8")))
        clear(); decoder(MimeTypes.VIDEO_H265, CodecProfileLevel.HEVCProfileMain)
        assertFalse(Picture.decodes(format(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", hdr)))
        assertTrue(Picture.decodes(format(MimeTypes.VIDEO_H265, "hvc1.1.6.L93.B0")))
    }

    @Test fun onlyUnusualColourIsChecked() {
        for (c in listOf("avc1.42C01E", "avc1.4D401F", "avc1.640028", "hvc1.1.6.L93.B0", "hev1.A1.6.L93", "vp09.00.41.08", "av01.0.08M.08", "mp4v.20.9", "vp8", "", "avc1", "avc1.zz", null))
            assertFalse("$c", Picture.isDemanding(c))
        for (c in listOf("avc1.6E0028", "avc1.7A001E", "avc1.F4000D", "avc1.2C0028", "hvc1.2.4.L150.B0", "hev1.4.10.L93.9D.8", "vp09.02.10.10", "av01.0.08M.10", "av01.1.08M.08"))
            assertTrue(c, Picture.isDemanding(c))
    }

    @Test fun reasonsAreInPlainWords() {
        fun words(code: Int, cause: Throwable? = null) = Picture.reason(PlaybackException("x", cause, code))
        assertEquals(Picture.DAMAGED, words(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, java.io.IOException("{contentIsMalformed=true}")))
        assertTrue(words(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED).startsWith("This player can't open this kind of file"))
        for (c in listOf(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED)) assertEquals("This device couldn't decode this video.", words(c))
        // what the download side says is kept
        assertEquals("Timed out waiting", words(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, java.io.IOException("Timed out waiting")))
    }

    @Test fun noPictureIsNoticedButWaitingIsNot() {
        fun ticks(n: Int, playing: Boolean, stalled: Boolean, w: NoPicture = NoPicture()) = (1..n).any { w.tooLong(playing, stalled) }
        assertFalse(ticks(7, playing = true, stalled = false)); assertTrue(ticks(8, playing = true, stalled = false))
        assertFalse(ticks(19, playing = false, stalled = true)); assertTrue(ticks(20, playing = false, stalled = true))
        assertFalse("a download that is slow to arrive", ticks(1000, playing = false, stalled = false))
        // stops and starts while a download arrives
        val w = NoPicture(); repeat(50) { assertFalse(ticks(15, playing = false, stalled = true, w)); assertFalse(w.tooLong(playing = false, stalled = false)) }
    }
}
