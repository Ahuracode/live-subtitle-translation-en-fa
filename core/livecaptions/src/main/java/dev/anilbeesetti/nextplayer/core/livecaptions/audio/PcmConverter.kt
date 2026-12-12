package dev.anilbeesetti.nextplayer.core.livecaptions.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Converts interleaved PCM (16-bit or float) to normalized mono float in [-1, 1]. */
object PcmConverter {
    /**
     * Surround mixes carry dialogue in the center channel; music and effects in the others.
     * The recognizer only needs the dialogue, so the center gets most of the weight. (The old
     * ITU-style downmix, normalized over every channel, left a center-only voice at 0.29 of its
     * level in 5.1, -10.7 dB: quiet film dialogue then reached the recognizer's voice detector at
     * -35 to -45 dBFS, buried under the music of the other channels.)
     */
    private const val DIALOGUE_CENTER = 0.7f
    private const val DIALOGUE_FRONT = 0.15f

    /**
     * Mono downmix weight per channel, in the channel order Android / Media3 use for PCM
     * (WAVE order: FL, FR, FC, LFE, BL, BR, SL, SR). Layouts with a center channel (3, 5, 6, 7 or
     * 8 channels) take the dialogue from the center plus a little of the fronts (a voice in the
     * center comes through at -3 dB; LFE and surrounds, which carry no dialogue, are dropped).
     * Quad takes the fronts. Mono, stereo and unusual counts average all channels. The weights
     * sum to 1, so the mix never clips.
     */
    fun downmixWeights(channels: Int): FloatArray {
        val raw = when (channels) {
            // FL FR FC, then LFE and surrounds (or BL BR for 5 channels) at 0
            3, 5, 6, 7, 8 -> FloatArray(channels).also {
                it[0] = DIALOGUE_FRONT
                it[1] = DIALOGUE_FRONT
                it[2] = DIALOGUE_CENTER
            }

            // quad: FL FR BL BR
            4 -> floatArrayOf(
                1f,
                1f,
                0f,
                0f,
            )

            else -> FloatArray(channels.coerceAtLeast(1)) { 1f }
        }
        val sum = raw.sum()
        return FloatArray(raw.size) { raw[it] / sum }
    }

    /** Linear PCM sample formats the tap converts (Media3's C.ENCODING_PCM_*). */
    enum class SampleFormat(val bytes: Int) {
        PCM_8BIT(1),
        PCM_16BIT(2),
        PCM_24BIT(3),
        PCM_32BIT(4),
        FLOAT(4),
    }

    /** 16-bit or float input; see the [SampleFormat] overload. */
    fun downmixToMono(
        buffer: ByteBuffer,
        channels: Int,
        isFloat: Boolean,
        out: FloatArray,
        weights: FloatArray = downmixWeights(channels),
    ): Int = downmixToMono(
        buffer,
        channels,
        if (isFloat) SampleFormat.FLOAT else SampleFormat.PCM_16BIT,
        out,
        weights,
    )

    /**
     * Reads all frames between [buffer]'s position and limit without moving its position and
     * writes their weighted channel mix ([downmixWeights]) into [out]. Returns the number of
     * frames written.
     */
    fun downmixToMono(
        buffer: ByteBuffer,
        channels: Int,
        format: SampleFormat,
        out: FloatArray,
        weights: FloatArray = downmixWeights(channels),
    ): Int {
        val b = buffer.duplicate().order(ByteOrder.nativeOrder())
        val frames = minOf(
            b.remaining() / (format.bytes * channels),
            out.size,
        )
        var pos = b.position()
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                val sample = when (format) {
                    SampleFormat.FLOAT -> b.getFloat(pos)

                    SampleFormat.PCM_16BIT -> b.getShort(pos) / 32768f

                    SampleFormat.PCM_32BIT -> b.getInt(pos) / 2147483648f

                    SampleFormat.PCM_8BIT -> ((b.get(pos).toInt() and 0xFF) - 128) / 128f

                    SampleFormat.PCM_24BIT -> {
                        // little endian, sign from the top byte
                        val v = (b.get(pos).toInt() and 0xFF) or
                            ((b.get(pos + 1).toInt() and 0xFF) shl 8) or
                            (b.get(pos + 2).toInt() shl 16)
                        v / 8388608f
                    }
                }
                sum += sample * weights[c]
                pos += format.bytes
            }
            out[i] = sum.coerceIn(
                -1f,
                1f,
            )
        }
        return frames
    }
}
