package dev.anilbeesetti.nextplayer.core.livecaptions.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Streaming mono resampler using a windowed-sinc (Blackman) low-pass filter with a precomputed
 * polyphase table. Downsampling (e.g. 44.1/48 kHz to 16 kHz) is band-limited below the new
 * Nyquist frequency, so speech is not aliased before recognition.
 *
 * Not thread-safe; one instance per audio stream. Call [reset] on a discontinuity.
 */
class StreamingResampler(
    val inputRate: Int,
    val outputRate: Int = TARGET_SAMPLE_RATE,
    private val halfTaps: Int = 16,
    private val phases: Int = 256,
) {
    private val step = inputRate.toDouble() / outputRate
    private val cutoff = 0.95 * min(
        1.0,
        outputRate.toDouble() / inputRate,
    )

    // table[phase * width + k] for k in 0 until width = 2 * halfTaps
    private val width = 2 * halfTaps
    private val table = FloatArray((phases + 1) * width).also { t ->
        for (p in 0..phases) {
            val frac = p.toDouble() / phases
            var sum = 0.0
            for (k in 0 until width) {
                // distance from the output point to input tap (k - halfTaps + 1)
                val x = (k - halfTaps + 1) - frac
                val v = sinc(x * cutoff) * cutoff * blackman(
                    x,
                    halfTaps.toDouble(),
                )
                t[p * width + k] = v.toFloat()
                sum += v
            }
            // normalize DC gain to 1
            for (k in 0 until width) t[p * width + k] = (t[p * width + k] / sum).toFloat()
        }
    }

    // History of input samples still needed: kept as a sliding window.
    private var history = FloatArray(4096)
    private var historyLen = 0

    // Position of the next output sample relative to history[0], in units of 1/outputRate input
    // samples: exact integer arithmetic, so the output does not depend on how input is chunked.
    private var positionNum = 0L

    fun reset() {
        historyLen = 0
        positionNum = 0L
    }

    /** Upper bound of output samples [process] can return for [inputCount] new samples. */
    fun maxOutput(inputCount: Int): Int = ((historyLen + inputCount) / step).toInt() + 2

    /**
     * Resamples [count] samples from [input] starting at [offset]. Returns the number of output
     * samples written to [output] (which must hold at least [maxOutput] floats).
     */
    fun process(input: FloatArray, offset: Int, count: Int, output: FloatArray): Int {
        if (inputRate == outputRate) {
            System.arraycopy(
                input,
                offset,
                output,
                0,
                count,
            )
            return count
        }
        ensureCapacity(historyLen + count)
        System.arraycopy(
            input,
            offset,
            history,
            historyLen,
            count,
        )
        historyLen += count

        var produced = 0
        while (true) {
            val base = (positionNum / outputRate).toInt()
            // need taps base - halfTaps + 1 .. base + halfTaps
            if (base + halfTaps >= historyLen) break
            // fractional position → filter phase, linearly interpolated between table rows
            val phasePos = (positionNum % outputRate).toDouble() * phases / outputRate
            val phase = phasePos.toInt()
            val t = (phasePos - phase).toFloat()
            val first = base - halfTaps + 1
            var acc0 = 0f
            var acc1 = 0f
            val row0 = phase * width
            val row1 = row0 + width
            for (k in 0 until width) {
                val idx = first + k
                if (idx >= 0) {
                    val x = history[idx]
                    acc0 += x * table[row0 + k]
                    acc1 += x * table[row1 + k]
                }
            }
            output[produced++] = acc0 + (acc1 - acc0) * t
            positionNum += inputRate
        }
        // drop consumed history, keep what the next outputs need
        val keepFrom = ((positionNum / outputRate).toInt() - halfTaps + 1).coerceAtLeast(0)
        if (keepFrom > 0) {
            val remaining = historyLen - keepFrom
            if (remaining > 0) {
                System.arraycopy(
                    history,
                    keepFrom,
                    history,
                    0,
                    remaining,
                )
            }
            historyLen = remaining.coerceAtLeast(0)
            positionNum -= keepFrom.toLong() * outputRate
        }
        return produced
    }

    private fun ensureCapacity(n: Int) {
        if (n > history.size) {
            history = history.copyOf(
                maxOf(
                    n,
                    history.size * 2,
                ),
            )
        }
    }

    companion object {
        const val TARGET_SAMPLE_RATE = 16_000

        private fun sinc(x: Double): Double = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)

        private fun blackman(x: Double, half: Double): Double {
            val n = (x + half) / (2 * half) // 0..1 over the window
            if (n < 0 || n > 1) return 0.0
            return 0.42 - 0.5 * cos(2 * PI * n) + 0.08 * cos(4 * PI * n)
        }
    }
}
