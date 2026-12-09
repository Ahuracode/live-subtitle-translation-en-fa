package dev.anilbeesetti.nextplayer.core.livecaptions.audio

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Fixed-size circular buffer of 16 kHz mono float PCM with absolute sample indices, so readers can
 * map any sample to a media time. When the writer gets ahead of the reader by more than the
 * capacity, the oldest samples are overwritten and the reader skips forward ([read] reports it).
 *
 * One writer (the player's audio thread) and one reader (the recognition thread).
 */
class PcmRingBuffer(val capacity: Int) {
    private val data = FloatArray(capacity)

    /** Total samples written since the last [clear]. */
    @Volatile
    var writeIndex: Long = 0
        private set

    private val lock = ReentrantLock()
    private val dataAvailable = lock.newCondition()

    /** Incremented by every [clear]: tells a reader whether indices still mean the same audio. */
    @Volatile
    var clearCount: Int = 0
        private set

    fun clear() = lock.withLock {
        writeIndex = 0
        clearCount++
    }

    fun write(src: FloatArray, offset: Int, count: Int) {
        lock.withLock {
            var remaining = count
            var srcPos = offset
            // only the last `capacity` samples of a huge write can survive
            if (remaining > capacity) {
                val skip = remaining - capacity
                srcPos += skip
                writeIndex += skip
                remaining = capacity
            }
            while (remaining > 0) {
                val pos = (writeIndex % capacity).toInt()
                val n = minOf(
                    remaining,
                    capacity - pos,
                )
                System.arraycopy(
                    src,
                    srcPos,
                    data,
                    pos,
                    n,
                )
                srcPos += n
                remaining -= n
                writeIndex += n
            }
            dataAvailable.signalAll()
        }
    }

    /**
     * Copies samples starting at absolute index [from] into [dst]. Returns the absolute index of
     * the first sample copied (greater than [from] when older samples were overwritten) and the
     * count copied, packed as a [ReadResult].
     */
    fun read(from: Long, dst: FloatArray, maxCount: Int = dst.size): ReadResult = lock.withLock {
        val oldest = (writeIndex - capacity).coerceAtLeast(0)
        val start = maxOf(
            from,
            oldest,
        )
        val count = minOf(
            maxCount.toLong(),
            writeIndex - start,
        ).toInt().coerceAtLeast(0)
        var copied = 0
        while (copied < count) {
            val pos = ((start + copied) % capacity).toInt()
            val n = minOf(
                count - copied,
                capacity - pos,
            )
            System.arraycopy(
                data,
                pos,
                dst,
                copied,
                n,
            )
            copied += n
        }
        ReadResult(
            start,
            count,
            clearCount,
        )
    }

    /** Waits up to [timeoutMs] for samples past [index]; returns true if available. */
    fun awaitData(index: Long, timeoutMs: Long): Boolean = lock.withLock {
        if (writeIndex <= index) {
            dataAvailable.await(
                timeoutMs,
                TimeUnit.MILLISECONDS,
            )
        }
        writeIndex > index
    }

    /** Wakes up a reader blocked in [awaitData] (e.g. on discontinuity or shutdown). */
    fun wakeUp() = lock.withLock { dataAvailable.signalAll() }

    /** [clearCount]: the buffer's [clearCount] when the samples were read. */
    data class ReadResult(val startIndex: Long, val count: Int, val clearCount: Int = 0)
}
