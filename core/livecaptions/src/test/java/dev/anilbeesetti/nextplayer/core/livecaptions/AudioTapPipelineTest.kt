package dev.anilbeesetti.nextplayer.core.livecaptions

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.LiveCaptionsAudioTap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real Android audio path up to the overlay, with fakes only at the native boundary: PCM goes
 * through [LiveCaptionsAudioTap] the way Media3's DefaultAudioSink drives it (configure, flush
 * with TIME_UNSET on every sink flush, flush with the media position before the first buffer,
 * drain + flush for parameter changes), then the engine, the fake recognizer and translator, and
 * the overlay's [CaptionTimeline] at the player's position.
 */
class AudioTapPipelineTest {

    /** One committed word per 500 ms of session audio, timed in session seconds. */
    private class WordsRecognizer : SpeechRecognizer {
        override val chunkMs = 100
        override fun newSession(languages: String?, startLanguage: String?) =
            object : RecognizerSession {
                var samples = 0L
                var emitted = 0
                override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                    samples += count
                    val out = ArrayList<AsrEvent>()
                    while ((emitted + 1) * 8_000L <= samples) {
                        val t = emitted * 0.5
                        out += AsrEvent.Commit(
                            listOf(
                                AsrWord(
                                    "w$emitted.",
                                    t + 0.05,
                                    t + 0.45,
                                ),
                            ),
                        )
                        emitted++
                    }
                    return out
                }

                override fun finish() = emptyList<AsrEvent>()
                override val language: String = "en"
                override fun close() {}
            }

        override fun close() {}
    }

    private val factory = object : EngineFactory {
        override fun createRecognizer(): SpeechRecognizer = WordsRecognizer()
        override fun createTranslator() = SentenceTranslator { "fa:$it" }
    }

    private fun waitFor(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout")
            Thread.sleep(20)
        }
    }

    private fun metadata(positionUs: Long) =
        AudioProcessor.StreamMetadata.Builder().setPositionOffsetUs(positionUs).build()

    /** [ms] of a 300 Hz tone, interleaved 16-bit, [amplitude] in the channels of [voiced]. */
    private fun pcm16(
        ms: Int,
        rate: Int,
        channels: Int,
        amplitude: Double,
        voiced: Set<Int> = (0 until channels).toSet(),
        startFrame: Long = 0,
    ): ByteBuffer {
        val frames = rate * ms / 1000
        val b = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val v = (amplitude * sin(2 * PI * 300 * (startFrame + i) / rate) * 32767).toInt()
            for (c in 0 until channels) b.putShort((if (c in voiced) v else 0).toShort())
        }
        b.flip()
        return b
    }

    private fun LiveCaptionsAudioTap.play(
        seconds: Double,
        rate: Int = 48_000,
        channels: Int = 2,
        amplitude: Double = 0.3,
        voiced: Set<Int> = (0 until channels).toSet(),
    ) {
        val steps = (seconds * 100).toInt() // 10 ms buffers
        for (i in 0 until steps) {
            queueInput(
                pcm16(
                    10,
                    rate,
                    channels,
                    amplitude,
                    voiced,
                    i * rate / 100L,
                ),
            )
            getOutput() // the sink would take it
        }
    }

    private fun newPipeline(): Triple<LiveCaptionsEngine, SubtitleManager, LiveCaptionsAudioTap> {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            factory,
            subtitles,
        )
        engine.start()
        waitFor { engine.isReady }
        return Triple(
            engine,
            subtitles,
            LiveCaptionsAudioTap(engine),
        )
    }

    @Test
    fun captionsFromTheTappedAudioAreOnThePlayersClock() {
        val (engine, subtitles, tap) = newPipeline()
        tap.configure(
            AudioProcessor.AudioFormat(
                48_000,
                2,
                C.ENCODING_PCM_16BIT,
            ),
        )
        // DefaultAudioSink: TIME_UNSET on the sink flush, then the resume position (12 s)
        tap.flush(metadata(C.TIME_UNSET))
        tap.flush(metadata(12_000_000))
        tap.play(3.0)
        waitFor { subtitles.current().finals.any { it.translatedText != null } }
        engine.close()
        val finals = subtitles.current().finals
        // media time of the resumed position, not seconds since the stream started
        assertTrue(
            finals.toString(),
            finals.all { it.startTimeMs in 12_000..15_000 },
        )
        // the overlay finds Persian where the player is
        val first = finals.first { it.translatedText != null }
        assertNotNull(
            CaptionTimeline.describe(
                subtitles.current(),
                first.startTimeMs + 100,
            ),
            CaptionTimeline.persianAt(
                subtitles.current(),
                first.startTimeMs + 100,
            ),
        )
        // the resampler holds back a few samples
        assertTrue(engine.stats.snapshot().audioMs in 2_980L..3_000L)
    }

    @Test
    fun aFlushWithoutSeekKeepsTheStream() {
        val (engine, subtitles, tap) = newPipeline()
        tap.configure(
            AudioProcessor.AudioFormat(
                44_100,
                2,
                C.ENCODING_PCM_16BIT,
            ),
        )
        tap.flush(metadata(C.TIME_UNSET))
        tap.flush(metadata(0))
        tap.play(
            2.0,
            rate = 44_100,
        )
        waitFor { engine.stats.asrCommitWords.get() >= 3 }
        val generation = subtitles.generation
        val continued = engine.stats.continuedStreams.get()
        // speed change / timestamp correction: Media3 drains the processors and flushes them
        // with the position the audio continues at
        tap.queueEndOfStream()
        tap.flush(metadata(2_000_000))
        tap.play(
            2.0,
            rate = 44_100,
        )
        waitFor { engine.stats.asrCommitWords.get() >= 6 }
        engine.close()
        assertEquals(
            "captions were reset by a flush that is no seek",
            generation,
            subtitles.generation,
        )
        assertEquals(
            continued + 1,
            engine.stats.continuedStreams.get(),
        )
        val finals = subtitles.current().finals
        assertTrue(
            finals.toString(),
            finals.any { it.startTimeMs >= 2_000 },
        )
        assertTrue(
            finals.toString(),
            finals.any { it.startTimeMs < 2_000 },
        )
    }

    @Test
    fun aSeekStartsANewStreamAtTheNewPosition() {
        val (engine, subtitles, tap) = newPipeline()
        tap.configure(
            AudioProcessor.AudioFormat(
                48_000,
                2,
                C.ENCODING_PCM_16BIT,
            ),
        )
        tap.flush(metadata(C.TIME_UNSET))
        tap.flush(metadata(0))
        tap.play(2.0)
        waitFor { engine.stats.asrCommitWords.get() >= 3 }
        val generation = subtitles.generation
        tap.flush(metadata(C.TIME_UNSET))
        tap.flush(metadata(60_000_000))
        tap.play(2.0)
        waitFor {
            subtitles.current().finals.any {
                it.startTimeMs >= 60_000 &&
                    it.translatedText != null
            }
        }
        engine.close()
        assertTrue(subtitles.generation > generation)
        assertNotNull(
            CaptionTimeline.persianAt(
                subtitles.current(),
                60_200,
            ),
        )
    }

    @Test
    fun centerChannelDialogueReachesTheRecognizerAtItsLevel() {
        val (engine, _, tap) = newPipeline()
        // 5.1 (FL FR FC LFE BL BR) with the voice only in the center, as in films
        tap.configure(
            AudioProcessor.AudioFormat(
                48_000,
                6,
                C.ENCODING_PCM_16BIT,
            ),
        )
        tap.flush(metadata(0))
        tap.play(
            1.0,
            channels = 6,
            amplitude = 0.5,
            voiced = setOf(2),
        )
        val level = engine.stats.takeLevel()
        engine.close()
        assertNotNull(level)
        // 0.5 * 0.7 = 0.35, -9 dBFS (the old all-channel downmix gave 0.146, -17 dBFS)
        assertTrue(
            level.toString(),
            level!!.peakDb >= -10,
        )
    }
}
