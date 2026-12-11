package dev.anilbeesetti.nextplayer.core.livecaptions.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * A pass-through [AudioProcessor] for the player's [androidx.media3.exoplayer.audio.DefaultAudioSink]
 * that copies the decoded PCM, downmixed to mono and resampled to 16 kHz, to a [CaptionsAudioSink].
 *
 * It sits before the speed (Sonic) processor, so the tapped audio is at media speed, and Media3
 * tells it the media position of the first frame after every flush
 * ([AudioProcessor.StreamMetadata.positionOffsetUs]); counting frames from there gives every
 * sample's presentation time without any wall-clock assumptions.
 *
 * The audio itself is never modified. With audio passthrough / offload (non-PCM) or tunneling the
 * sink skips processors, and no captions can be produced.
 */
@UnstableApi
class LiveCaptionsAudioTap(private val sink: CaptionsAudioSink) : BaseAudioProcessor() {

    private var resampler: StreamingResampler? = null
    private var monoScratch = FloatArray(0)
    private var outScratch = FloatArray(0)
    private var channels = 0
    private var weights = FloatArray(0)
    private var format = PcmConverter.SampleFormat.PCM_16BIT
    private var streamOffsetUs = 0L
    private var framesSinceFlush = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (sampleFormat(inputAudioFormat.encoding) == null || inputAudioFormat.channelCount <= 0) {
            // Inactive processors are skipped by the pipeline: playback is unaffected, but no
            // captions can be made from this audio.
            sink.onCaptureUnsupported()
            return AudioFormat.NOT_SET
        }
        sink.onAudioFormat(
            inputAudioFormat.sampleRate,
            inputAudioFormat.channelCount,
            sampleFormat(inputAudioFormat.encoding)!!.name,
        )
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        if (!isActive) {
            // unsupported format (inactive, skipped by the pipeline): nothing will be captured
            resampler = null
            return
        }
        val format = inputAudioFormat
        channels = format.channelCount
        weights = PcmConverter.downmixWeights(channels)
        this.format = sampleFormat(format.encoding) ?: PcmConverter.SampleFormat.PCM_16BIT
        if (resampler?.inputRate != format.sampleRate) {
            resampler = StreamingResampler(inputRate = format.sampleRate)
        } else {
            resampler?.reset()
        }
        streamOffsetUs = streamMetadata.positionOffsetUs.let { if (it == C.TIME_UNSET) 0 else it }
        framesSinceFlush = 0
        sink.onStreamStart(streamMetadata.positionOffsetUs)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val frameBytes = channels * format.bytes
        val positionUs =
            streamOffsetUs + framesSinceFlush * 1_000_000L / inputAudioFormat.sampleRate
        if (sink.isCapturing) {
            capture(
                inputBuffer,
                positionUs,
            )
        }
        if (frameBytes > 0) framesSinceFlush += remaining / frameBytes
        // pass the audio through unchanged
        replaceOutputBuffer(remaining).put(inputBuffer).flip()
    }

    private fun capture(inputBuffer: ByteBuffer, positionUs: Long) {
        val resampler = resampler ?: return
        val frameBytes = channels * format.bytes
        val frames = inputBuffer.remaining() / frameBytes
        if (frames == 0) return
        if (monoScratch.size < frames) monoScratch = FloatArray(frames)
        val n = PcmConverter.downmixToMono(
            inputBuffer,
            channels,
            format,
            monoScratch,
            weights,
        )
        val maxOut = resampler.maxOutput(n)
        if (outScratch.size < maxOut) outScratch = FloatArray(maxOut)
        val produced = resampler.process(
            monoScratch,
            0,
            n,
            outScratch,
        )
        if (produced > 0) {
            sink.onPcm(
                outScratch,
                produced,
                positionUs,
            )
        }
    }

    override fun onQueueEndOfStream() {
        sink.onStreamEnd()
    }

    override fun onReset() {
        resampler = null
        monoScratch = FloatArray(0)
        outScratch = FloatArray(0)
    }

    private fun sampleFormat(encoding: Int): PcmConverter.SampleFormat? = when (encoding) {
        C.ENCODING_PCM_16BIT -> PcmConverter.SampleFormat.PCM_16BIT
        C.ENCODING_PCM_FLOAT -> PcmConverter.SampleFormat.FLOAT
        C.ENCODING_PCM_24BIT -> PcmConverter.SampleFormat.PCM_24BIT
        C.ENCODING_PCM_32BIT -> PcmConverter.SampleFormat.PCM_32BIT
        C.ENCODING_PCM_8BIT -> PcmConverter.SampleFormat.PCM_8BIT
        else -> null // big-endian and other encodings: not converted
    }
}
