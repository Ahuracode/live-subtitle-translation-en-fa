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
    private var isFloat = false
    private var streamOffsetUs = 0L
    private var framesSinceFlush = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        if (!supported || inputAudioFormat.channelCount <= 0) {
            // Inactive processors are skipped by the pipeline: playback is unaffected.
            return AudioFormat.NOT_SET
        }
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        val format = inputAudioFormat
        channels = format.channelCount
        isFloat = format.encoding == C.ENCODING_PCM_FLOAT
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
        val frameBytes = channels * if (isFloat) 4 else 2
        val positionUs = streamOffsetUs + framesSinceFlush * 1_000_000L / inputAudioFormat.sampleRate
        if (sink.isCapturing) capture(inputBuffer, positionUs)
        if (frameBytes > 0) framesSinceFlush += remaining / frameBytes
        // pass the audio through unchanged
        replaceOutputBuffer(remaining).put(inputBuffer).flip()
    }

    private fun capture(inputBuffer: ByteBuffer, positionUs: Long) {
        val resampler = resampler ?: return
        val frameBytes = channels * if (isFloat) 4 else 2
        val frames = inputBuffer.remaining() / frameBytes
        if (frames == 0) return
        if (monoScratch.size < frames) monoScratch = FloatArray(frames)
        val n = PcmConverter.downmixToMono(inputBuffer, channels, isFloat, monoScratch)
        val maxOut = resampler.maxOutput(n)
        if (outScratch.size < maxOut) outScratch = FloatArray(maxOut)
        val produced = resampler.process(monoScratch, 0, n, outScratch)
        if (produced > 0) sink.onPcm(outScratch, produced, positionUs)
    }

    override fun onQueueEndOfStream() {
        sink.onStreamEnd()
    }

    override fun onReset() {
        resampler = null
        monoScratch = FloatArray(0)
        outScratch = FloatArray(0)
    }
}
