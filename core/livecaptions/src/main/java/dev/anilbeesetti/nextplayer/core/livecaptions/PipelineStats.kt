package dev.anilbeesetti.nextplayer.core.livecaptions

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Counters of every stage of the live captions pipeline (thread-safe): how much audio arrived
 * and how loud it was, what the recognizer produced, and how many captions got Persian text.
 * They make a device log (and the debug line on the player) say at which stage captions stop,
 * without logging anything per audio buffer.
 */
class PipelineStats {
    /** 16 kHz samples handed to the engine by the audio tap. */
    val pcmSamples = AtomicLong()

    /** Streams started (seek, new item, pipeline flush) and the engine's own resyncs. */
    val streams = AtomicInteger()
    val resyncs = AtomicInteger()

    /** Pipeline flushes that continued the current stream (no seek): nothing was reset. */
    val continuedStreams = AtomicInteger()

    /** 16 kHz samples pushed to the recognizer, and recognizer sessions opened. */
    val asrSamples = AtomicLong()
    val sessions = AtomicInteger()

    /**
     * Time the recognizer spent computing (inside push / finish): divided by the audio it
     * recognized, its real-time factor on this device (above 1: slower than the speech).
     */
    val asrBusyNs = AtomicLong()

    /** Audio the recognizer skipped because it fell too far behind (see maxRecognitionLagMs). */
    val asrSkippedSamples = AtomicLong()
    val asrCatchUps = AtomicInteger()

    /** Sessions finished early because no word became final for maxUncommittedMs. */
    val asrForcedFinals = AtomicInteger()

    /** Times draft translation was paused because the pipeline was behind. */
    val speculativePauses = AtomicInteger()

    /** Recognizer events. */
    val asrPartials = AtomicInteger()
    val asrCommitWords = AtomicInteger()
    val asrEndOfTurns = AtomicInteger()

    /** Captions published: drafts (English still being spoken), finals, and Persian texts. */
    val drafts = AtomicInteger()
    val finals = AtomicInteger()
    val persianTexts = AtomicInteger()

    private val levelLock = Any()
    private var windowPeak = 0f
    private var windowSumSquares = 0.0
    private var windowSamples = 0L

    /** Called on the audio thread for every buffer the engine receives. */
    fun onPcm(samples: FloatArray, count: Int) {
        pcmSamples.addAndGet(count.toLong())
        var peak = 0f
        var sum = 0.0
        for (i in 0 until count) {
            val s = samples[i]
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            sum += s * s
        }
        synchronized(levelLock) {
            if (peak > windowPeak) windowPeak = peak
            windowSumSquares += sum
            windowSamples += count
        }
    }

    /** Peak and RMS level (dBFS) of the audio since the last call; null when none arrived. */
    fun takeLevel(): Level? = synchronized(levelLock) {
        if (windowSamples == 0L) return null
        val level = Level(
            peakDb = dbfs(windowPeak.toDouble()),
            rmsDb = dbfs(sqrt(windowSumSquares / windowSamples)),
        )
        windowPeak = 0f
        windowSumSquares = 0.0
        windowSamples = 0
        level
    }

    data class Level(val peakDb: Int, val rmsDb: Int)

    /** Recognizer compute time / recognized audio time (0 before any audio was recognized). */
    fun realTimeFactor(): Double {
        val samples = asrSamples.get()
        if (samples == 0L) return 0.0
        return asrBusyNs.get() / 1e9 / (samples.toDouble() / SAMPLE_RATE)
    }

    fun snapshot() = Snapshot(
        audioMs = pcmSamples.get() * 1000 / SAMPLE_RATE,
        recognizedMs = asrSamples.get() * 1000 / SAMPLE_RATE,
        partials = asrPartials.get(),
        committedWords = asrCommitWords.get(),
        drafts = drafts.get(),
        finals = finals.get(),
        persian = persianTexts.get(),
        realTimeFactor = realTimeFactor(),
    )

    /** What the debug line on the player shows. */
    data class Snapshot(
        val audioMs: Long = 0,
        val recognizedMs: Long = 0,
        val partials: Int = 0,
        val committedWords: Int = 0,
        val drafts: Int = 0,
        val finals: Int = 0,
        val persian: Int = 0,
        /** See [realTimeFactor]; above 1 the device cannot recognize in real time. */
        val realTimeFactor: Double = 0.0,
    )

    companion object {
        private const val SAMPLE_RATE = 16_000

        /** Level in dBFS, -120 for silence. */
        fun dbfs(amplitude: Double): Int =
            if (amplitude <= 1e-6) -120 else (20 * log10(amplitude)).roundToInt()
    }
}
