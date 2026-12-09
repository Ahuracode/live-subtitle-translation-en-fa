package dev.anilbeesetti.nextplayer.core.livecaptions.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingResamplerTest {
    private fun sine(freq: Double, rate: Int, seconds: Double) =
        FloatArray((rate * seconds).toInt()) { (0.5 * sin(2 * PI * freq * it / rate)).toFloat() }

    private fun resampleAll(r: StreamingResampler, input: FloatArray, chunk: Int): FloatArray {
        val out = ArrayList<Float>()
        var i = 0
        while (i < input.size) {
            val n = minOf(
                chunk,
                input.size - i,
            )
            val buf = FloatArray(r.maxOutput(n))
            val produced = r.process(
                input,
                i,
                n,
                buf,
            )
            for (k in 0 until produced) out += buf[k]
            i += n
        }
        return out.toFloatArray()
    }

    private fun rms(x: FloatArray, from: Int = 0) =
        sqrt(x.drop(from).sumOf { (it * it).toDouble() } / (x.size - from)).toFloat()

    @Test
    fun keepsSpeechBandSignalAndLength() {
        val input = sine(
            440.0,
            48_000,
            1.0,
        )
        val out = resampleAll(
            StreamingResampler(48_000),
            input,
            960,
        )
        assertTrue(
            "length ${out.size}",
            abs(out.size - 16_000) <= 20,
        )
        // amplitude 0.5 sine → RMS 0.354
        assertEquals(
            0.354f,
            rms(
                out,
                100,
            ),
            0.01f,
        )
        // frequency preserved: count zero crossings (~880 per second)
        val crossings = (1 until out.size).count { (out[it - 1] < 0) != (out[it] < 0) }
        assertTrue(
            "crossings $crossings",
            abs(crossings - 880) <= 4,
        )
    }

    @Test
    fun removesContentAboveNewNyquist() {
        // 12 kHz cannot be represented at 16 kHz; without a low-pass it would alias to 4 kHz
        val out = resampleAll(
            StreamingResampler(48_000),
            sine(
                12_000.0,
                48_000,
                0.5,
            ),
            1024,
        )
        assertTrue(
            "aliased rms ${rms(
                out,
                100,
            )}",
            rms(
                out,
                100,
            ) < 0.01f,
        )
    }

    @Test
    fun chunkSizeDoesNotChangeOutput() {
        val input = sine(
            1_000.0,
            44_100,
            0.3,
        )
        val a = resampleAll(
            StreamingResampler(44_100),
            input,
            100_000,
        )
        val b = resampleAll(
            StreamingResampler(44_100),
            input,
            37,
        )
        assertEquals(
            a.size,
            b.size,
        )
        assertArrayEquals(
            a,
            b,
            1e-5f,
        )
    }

    @Test
    fun sameRateIsIdentity() {
        val input = sine(
            300.0,
            16_000,
            0.1,
        )
        assertArrayEquals(
            input,
            resampleAll(
                StreamingResampler(16_000),
                input,
                160,
            ),
            0f,
        )
    }
}
