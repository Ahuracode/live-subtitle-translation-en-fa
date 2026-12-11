package dev.anilbeesetti.nextplayer.core.livecaptions.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmRingBufferTest {
    @Test
    fun readsByAbsoluteIndexAndSkipsOverwrittenSamples() {
        val ring = PcmRingBuffer(capacity = 10)
        ring.write(
            FloatArray(8) { it.toFloat() },
            0,
            8,
        )
        ring.write(
            FloatArray(8) { (it + 8).toFloat() },
            0,
            8,
        ) // 16 written, 0..5 overwritten
        val dst = FloatArray(10)
        val r = ring.read(
            from = 2,
            dst = dst,
        )
        assertEquals(
            6L,
            r.startIndex,
        )
        assertEquals(
            10,
            r.count,
        )
        assertEquals(
            6f,
            dst[0],
        )
        assertEquals(
            15f,
            dst[9],
        )
    }

    @Test
    fun hugeWriteKeepsOnlyTheNewestCapacity() {
        val ring = PcmRingBuffer(capacity = 4)
        ring.write(
            FloatArray(10) { it.toFloat() },
            0,
            10,
        )
        val dst = FloatArray(4)
        val r = ring.read(
            0,
            dst,
        )
        assertEquals(
            6L,
            r.startIndex,
        )
        assertEquals(
            listOf(
                6f,
                7f,
                8f,
                9f,
            ),
            dst.toList(),
        )
        assertEquals(
            10L,
            ring.writeIndex,
        )
    }

    @Test
    fun clearRestartsIndices() {
        val ring = PcmRingBuffer(capacity = 4)
        ring.write(
            FloatArray(3),
            0,
            3,
        )
        ring.clear()
        assertEquals(
            0L,
            ring.writeIndex,
        )
        assertEquals(
            0,
            ring.read(
                0,
                FloatArray(4),
            ).count,
        )
    }
}
