package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The default (non-verbose) log must say at which stage captions stop on a device: audio level,
 * recognizer output, Persian texts, and why the overlay shows nothing.
 */
class StageDiagnosticsTest {

    private class Lines {
        val all: MutableList<String> = Collections.synchronizedList(ArrayList())
        val logger = CaptionsLogger { level, _, message, _ -> all += "${level.letter} $message" }
        fun has(text: String) = synchronized(all) { all.any { text in it } }
        override fun toString() = synchronized(all) { all.joinToString("\n") }
    }

    /** One word per 500 ms of audio, committed at once. */
    private fun wordsFactory(silent: Boolean = false) = object : EngineFactory {
        override fun createRecognizer() = object : SpeechRecognizer {
            override val chunkMs = 100
            override fun newSession(languages: String?, startLanguage: String?) =
                object : RecognizerSession {
                    var samples = 0L
                    var emitted = 0
                    override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                        samples += count
                        if (silent) return emptyList()
                        val out = ArrayList<AsrEvent>()
                        while ((emitted + 1) * 8_000L <= samples) {
                            val t = emitted * 0.5
                            out += AsrEvent.Partial(
                                listOf(
                                    AsrWord(
                                        "w$emitted",
                                        t,
                                        t + 0.4,
                                    ),
                                ),
                                emptyList(),
                            )
                            out += AsrEvent.Commit(
                                listOf(
                                    AsrWord(
                                        "w$emitted.",
                                        t,
                                        t + 0.4,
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

        override fun createTranslator() = SentenceTranslator { "fa:$it" }
    }

    private fun waitFor(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout")
            Thread.sleep(20)
        }
    }

    private fun feed(
        engine: LiveCaptionsEngine,
        seconds: Int,
        amplitude: Float,
        startUs: Long = 0,
    ) {
        val chunk = FloatArray(1_600) { if (it % 2 == 0) amplitude else -amplitude }
        for (i in 0 until seconds * 10) {
            engine.onPcm(
                chunk,
                chunk.size,
                startUs + i * 100_000L,
            )
        }
    }

    @Test
    fun everyStageIsCountedInTheDefaultLog() {
        val lines = Lines()
        val engine = LiveCaptionsEngine(
            wordsFactory(),
            SubtitleManager(),
            LiveCaptionsConfig(statsIntervalMs = 50),
            logger = lines.logger,
        )
        engine.start()
        waitFor { engine.isReady }
        feed(
            engine,
            3,
            amplitude = 0.1f,
        )
        waitFor { engine.stats.persianTexts.get() > 0 && lines.has("committed words=6") }
        engine.close()
        val text = lines.toString()
        assertTrue(
            text,
            lines.has("AUDIO_PCM_RECEIVED audio 3000ms"),
        )
        // -20 dBFS square wave: peak and RMS both -20
        assertTrue(
            text,
            lines.has("level peak=-20dBFS rms=-20dBFS"),
        )
        assertTrue(
            text,
            lines.has("ASR_PARTIAL first partial"),
        )
        assertTrue(
            text,
            lines.has("ASR_FINAL first committed words"),
        )
        assertTrue(
            text,
            lines.has("ASR_PARTIAL recognized"),
        )
        assertTrue(
            text,
            lines.has("ASR_FINAL committed words=6"),
        )
        val snapshot = engine.stats.snapshot()
        assertEquals(
            3000,
            snapshot.audioMs,
        )
        assertEquals(
            6,
            snapshot.committedWords,
        )
        assertTrue(
            snapshot.toString(),
            snapshot.finals > 0 && snapshot.persian > 0,
        )
        // nothing verbose-only leaked into the default log
        assertTrue(
            text,
            lines.all.none { it.startsWith("D ") || it.startsWith("V ") },
        )
    }

    @Test
    fun aRecognizerThatHearsNothingIsReported() {
        val lines = Lines()
        val engine = LiveCaptionsEngine(
            wordsFactory(silent = true),
            SubtitleManager(),
            // 21 s of audio arrive at once here: no catch-up skipping
            LiveCaptionsConfig(
                statsIntervalMs = 50,
                maxRecognitionLagMs = Long.MAX_VALUE,
            ),
            logger = lines.logger,
        )
        engine.start()
        waitFor { engine.isReady }
        feed(
            engine,
            21,
            amplitude = 0.001f,
        )
        waitFor { lines.has("returned no event") }
        engine.close()
        assertTrue(
            lines.toString(),
            lines.has("peak -60dBFS"),
        )
    }

    @Test
    fun theTimelineDescriptionShowsTheCaptionsAroundThePlayer() {
        fun seg(id: Long, start: Long, end: Long, fa: String?) = SubtitleSegment(
            id = id,
            originalText = "x",
            translatedText = fa,
            startTimeMs = start,
            endTimeMs = end,
            language = CaptionLanguage.ENGLISH,
            confidence = 1f,
            status = if (fa == null) SegmentStatus.TRANSLATING else SegmentStatus.DONE,
            words = emptyList(),
            isFinal = true,
            availableAtMs = end + 500,
        )
        val snapshot = CaptionSnapshot(
            finals = listOf(
                seg(
                    1,
                    1_000,
                    2_000,
                    "سلام",
                ),
                seg(
                    2,
                    120_000,
                    121_000,
                    null,
                ),
            ),
            draft = null,
        )
        // the player is far from the captions: the line names their times
        val text = CaptionTimeline.describe(
            snapshot,
            30_000,
        )
        assertEquals(
            "pos 30.0s; 2 finals, nearest #1 1.0s-2.0s (until 4.3s) fa; draft none",
            text,
        )
        assertEquals(
            "no caption at this position",
            CaptionTimeline.hiddenReason(
                snapshot,
                30_000,
            ),
        )
        assertTrue(
            CaptionTimeline.describe(
                snapshot,
                120_500,
            ).contains("#2 120.0s-121.0s (until 123.3s) no-fa TRANSLATING"),
        )
    }
}
