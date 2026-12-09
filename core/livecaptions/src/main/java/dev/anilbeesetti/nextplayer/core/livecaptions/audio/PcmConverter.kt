package dev.anilbeesetti.nextplayer.core.livecaptions.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Converts interleaved PCM (16-bit or float) to normalized mono float in [-1, 1]. */
object PcmConverter {
    /**
     * Reads all frames between [buffer]'s position and limit without moving its position and
     * writes their channel average into [out]. Returns the number of frames written.
     */
    fun downmixToMono(buffer: ByteBuffer, channels: Int, isFloat: Boolean, out: FloatArray): Int {
        val b = buffer.duplicate().order(ByteOrder.nativeOrder())
        val bytesPerSample = if (isFloat) 4 else 2
        val frames = minOf(b.remaining() / (bytesPerSample * channels), out.size)
        val scale = 1f / channels
        var i = 0
        if (isFloat) {
            val fb = b.asFloatBuffer()
            while (i < frames) {
                var sum = 0f
                for (c in 0 until channels) sum += fb.get()
                out[i++] = (sum * scale).coerceIn(-1f, 1f)
            }
        } else {
            val sb = b.asShortBuffer()
            val norm = scale / 32768f
            while (i < frames) {
                var sum = 0
                for (c in 0 until channels) sum += sb.get()
                out[i++] = sum * norm
            }
        }
        return frames
    }
}
