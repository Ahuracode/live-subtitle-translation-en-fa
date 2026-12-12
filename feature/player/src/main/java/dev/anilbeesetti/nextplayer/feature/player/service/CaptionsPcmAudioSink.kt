package dev.anilbeesetti.nextplayer.feature.player.service

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/**
 * Makes the player decode the audio to PCM while live captions are on.
 *
 * DefaultAudioSink plays an encoded track (AC-3, E-AC-3, DTS, ...) directly when the output
 * accepts it: on HDMI / receivers, and on phones whose audio HAL decodes Dolby itself (many
 * Samsung models report E-AC-3 / AC-3 direct playback), which is exactly the audio of most movies.
 * Encoded audio skips every audio processor, so the captions tap got no PCM at all and the screen
 * stayed empty (the watchdog only reported "audio unavailable" after 4 s). Reporting encoded
 * formats as unsupported while captions are on makes the renderer decode them (MediaCodec or the
 * FFmpeg decoder) and the tap sees the PCM; offload is refused for the same reason.
 *
 * The audio renderer chooses passthrough or decoding when its codec starts, so switching captions
 * on in the middle of a video with passthrough audio takes effect from the next video or when the
 * audio track is selected again.
 */
@OptIn(UnstableApi::class)
class CaptionsPcmAudioSink(sink: AudioSink, private val captionsOn: () -> Boolean) :
    ForwardingAudioSink(sink) {

    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatSupport(format: Format): Int = if (captionsOn() && isEncoded(format)) {
        AudioSink.SINK_FORMAT_UNSUPPORTED
    } else {
        super.getFormatSupport(format)
    }

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport = if (captionsOn()) {
        AudioOffloadSupport.DEFAULT_UNSUPPORTED
    } else {
        super.getFormatOffloadSupport(format)
    }

    companion object {
        /** Compressed audio the sink would pass through instead of PCM from a decoder. */
        fun isEncoded(format: Format): Boolean =
            format.sampleMimeType != null && format.sampleMimeType != MimeTypes.AUDIO_RAW
    }
}
