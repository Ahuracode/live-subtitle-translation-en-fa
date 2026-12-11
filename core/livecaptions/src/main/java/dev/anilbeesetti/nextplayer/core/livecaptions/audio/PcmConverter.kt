package dev.anilbeesetti.nextplayer.core.livecaptions.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Converts interleaved PCM (16-bit or float) to normalized mono float in [-1, 1]. */
object PcmConverter {
    private const val CENTER = 1.414f // +3 dB: dialogue lives in the center channel
    private const val FRONT = 1f
    private const val SURROUND = 0.707f // -3 dB
    private const val LFE = 0f // no speech in the subwoofer channel

    /**
     * Mono downmix weight per channel, in the channel order Android / Media3 use for PCM
     * (WAVE order: FL, FR, FC, LFE, BL, BR, SL, SR), using the usual ITU-style coefficients:
     * fronts 1, center +3 dB, surrounds -3 dB, LFE dropped. Layouts with no standard meaning
     * (mono, stereo, unusual counts) average all channels equally. The weights are normalized to
     * sum to 1, so a signal present in every channel keeps its level.
     */
    fun downmixWeights(channels: Int): FloatArray {
        val raw = when (channels) {
            3 -> floatArrayOf(
                FRONT,
                FRONT,
                CENTER,
            )

            4 -> floatArrayOf(
                FRONT,
                FRONT,
                SURROUND,
                SURROUND,
            )

            // quad
            5 -> floatArrayOf(
                FRONT,
                FRONT,
                CENTER,
                SURROUND,
                SURROUND,
            )

            6 -> floatArrayOf(
                FRONT,
                FRONT,
                CENTER,
                LFE,
                SURROUND,
                SURROUND,
            )

            // 5.1
            7 -> floatArrayOf(
                FRONT,
                FRONT,
                CENTER,
                LFE,
                SURROUND,
                SURROUND,
                SURROUND,
            )

            // 6.1
            8 -> floatArrayOf(
                FRONT,
                FRONT,
                CENTER,
                LFE,
                SURROUND,
                SURROUND,
                SURROUND,
                SURROUND,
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
