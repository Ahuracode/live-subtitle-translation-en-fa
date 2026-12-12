package dev.anilbeesetti.nextplayer.feature.player.service

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class CaptionsPcmAudioSinkTest {
    private val eac3 = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_E_AC3)
        .setChannelCount(6)
        .setSampleRate(48_000)
        .build()
    private val pcm = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_16BIT)
        .setChannelCount(2)
        .setSampleRate(48_000)
        .build()

    /** A sink that, like DefaultAudioSink on a Dolby-capable phone, plays everything directly. */
    private fun passthroughSink(): AudioSink = mock(AudioSink::class.java).also {
        `when`(it.getFormatSupport(any())).thenReturn(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY)
        `when`(it.supportsFormat(any())).thenReturn(true)
        `when`(it.getFormatOffloadSupport(any())).thenReturn(
            AudioOffloadSupport.Builder().setIsFormatSupported(true).build(),
        )
    }

    @Test
    fun encodedAudioIsDecodedWhileCaptionsAreOn() {
        val sink = CaptionsPcmAudioSink(passthroughSink()) { true }
        assertEquals(
            AudioSink.SINK_FORMAT_UNSUPPORTED,
            sink.getFormatSupport(eac3),
        )
        assertFalse(sink.supportsFormat(eac3))
        assertFalse(sink.getFormatOffloadSupport(eac3).isFormatSupported)
        // the decoder's PCM output still plays
        assertEquals(
            AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY,
            sink.getFormatSupport(pcm),
        )
        assertTrue(sink.supportsFormat(pcm))
    }

    @Test
    fun passthroughAndOffloadAreUntouchedWithCaptionsOff() {
        var on = false
        val sink = CaptionsPcmAudioSink(passthroughSink()) { on }
        assertEquals(
            AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY,
            sink.getFormatSupport(eac3),
        )
        assertTrue(sink.supportsFormat(eac3))
        assertTrue(sink.getFormatOffloadSupport(eac3).isFormatSupported)
        // follows the switch at the next format query
        on = true
        assertFalse(sink.supportsFormat(eac3))
    }

    @Test
    fun onlyCompressedFormatsCountAsEncoded() {
        assertTrue(CaptionsPcmAudioSink.isEncoded(eac3))
        assertTrue(
            CaptionsPcmAudioSink.isEncoded(
                Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).build(),
            ),
        )
        assertFalse(CaptionsPcmAudioSink.isEncoded(pcm))
        assertFalse(CaptionsPcmAudioSink.isEncoded(Format.Builder().build()))
    }
}
