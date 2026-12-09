package dev.anilbeesetti.nextplayer.core.livecaptions.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmConverterTest {
    private fun floats(vararg v: Float): ByteBuffer =
        ByteBuffer.allocate(v.size * 4).order(ByteOrder.nativeOrder()).apply {
            v.forEach { putFloat(it) }
            flip()
        }

    @Test
    fun stereoIsAveraged() {
        val out = FloatArray(1)
        PcmConverter.downmixToMono(
            floats(
                0.2f,
                0.4f,
            ),
            2,
            true,
            out,
        )
        assertEquals(
            0.3f,
            out[0],
            1e-6f,
        )
    }

    @Test
    fun surroundDropsLfeAndFavoursTheCenter() {
        val w = PcmConverter.downmixWeights(6) // FL FR FC LFE BL BR
        assertEquals(
            1f,
            w.sum(),
            1e-5f,
        )
        assertEquals(
            0f,
            w[3],
            0f,
        )
        assertTrue(w[2] > w[0])
        assertTrue(w[0] > w[4])
        val out = FloatArray(1)
        // only the subwoofer plays: nothing reaches the recognizer
        PcmConverter.downmixToMono(
            floats(
                0f,
                0f,
                0f,
                1f,
                0f,
                0f,
            ),
            6,
            true,
            out,
        )
        assertEquals(
            0f,
            out[0],
            0f,
        )
        // dialogue in the center comes through louder than the same level in a surround
        PcmConverter.downmixToMono(
            floats(
                0f,
                0f,
                0.5f,
                0f,
                0f,
                0f,
            ),
            6,
            true,
            out,
        )
        val center = out[0]
        PcmConverter.downmixToMono(
            floats(
                0f,
                0f,
                0f,
                0f,
                0.5f,
                0f,
            ),
            6,
            true,
            out,
        )
        assertTrue(center > out[0])
    }

    @Test
    fun signalInEveryChannelKeepsItsLevel() {
        val out = FloatArray(1)
        PcmConverter.downmixToMono(
            floats(
                0.5f,
                0.5f,
                0.5f,
                0.5f,
                0.5f,
                0.5f,
            ),
            6,
            true,
            out,
        )
        assertEquals(
            0.5f,
            out[0],
            1e-5f,
        )
    }

    @Test
    fun sixteenBit() {
        val b = ByteBuffer.allocate(4).order(ByteOrder.nativeOrder())
        b.putShort(16384).putShort(-16384).flip()
        val out = FloatArray(1)
        PcmConverter.downmixToMono(
            b,
            2,
            false,
            out,
        )
        assertEquals(
            0f,
            out[0],
            1e-6f,
        )
    }

    private fun bytes(vararg v: Int): ByteBuffer =
        ByteBuffer.allocate(v.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            v.forEach { put(it.toByte()) }
            flip()
        }

    @Test
    fun pcm24BitIsSignExtendedLittleEndian() {
        val out = FloatArray(4)
        val n = PcmConverter.downmixToMono(
            // 0x400000 (+0.5), 0xC00000 (-0.5), 0x7FFFFF (max), 0x800000 (min)
            bytes(
                0x00,
                0x00,
                0x40,
                0x00,
                0x00,
                0xC0,
                0xFF,
                0xFF,
                0x7F,
                0x00,
                0x00,
                0x80,
            ),
            1,
            PcmConverter.SampleFormat.PCM_24BIT,
            out,
        )
        assertEquals(
            4,
            n,
        )
        assertEquals(
            0.5f,
            out[0],
            1e-6f,
        )
        assertEquals(
            -0.5f,
            out[1],
            1e-6f,
        )
        assertEquals(
            1f,
            out[2],
            1e-6f,
        )
        assertEquals(
            -1f,
            out[3],
            1e-6f,
        )
    }

    @Test
    fun pcm24BitStereoIsMixedAndIgnoresAPartialFrame() {
        val out = FloatArray(4)
        val n = PcmConverter.downmixToMono(
            // L = +0.5, R = -0.25, then two stray bytes of an incomplete frame
            bytes(
                0x00,
                0x00,
                0x40,
                0x00,
                0x00,
                0xE0,
                0x12,
                0x34,
            ),
            2,
            PcmConverter.SampleFormat.PCM_24BIT,
            out,
        )
        assertEquals(
            1,
            n,
        )
        assertEquals(
            0.125f,
            out[0],
            1e-6f,
        )
    }

    @Test
    fun pcm8BitAnd32BitAreScaled() {
        val out = FloatArray(3)
        PcmConverter.downmixToMono(
            bytes(
                128,
                0,
                192,
            ),
            1,
            PcmConverter.SampleFormat.PCM_8BIT,
            out,
        )
        assertEquals(
            0f,
            out[0],
            1e-6f,
        )
        assertEquals(
            -1f,
            out[1],
            1e-6f,
        )
        assertEquals(
            0.5f,
            out[2],
            1e-6f,
        )
        val ints = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).apply {
            putInt(Int.MIN_VALUE)
            putInt(1 shl 30)
            flip()
        }
        PcmConverter.downmixToMono(
            ints,
            1,
            PcmConverter.SampleFormat.PCM_32BIT,
            out,
        )
        assertEquals(
            -1f,
            out[0],
            1e-6f,
        )
        assertEquals(
            0.5f,
            out[1],
            1e-6f,
        )
    }

    @Test
    fun conversionDoesNotMoveTheBufferPosition() {
        val buffer = bytes(
            0x00,
            0x00,
            0x40,
        )
        PcmConverter.downmixToMono(
            buffer,
            1,
            PcmConverter.SampleFormat.PCM_24BIT,
            FloatArray(1),
        )
        assertEquals(
            0,
            buffer.position(),
        )
    }
}
