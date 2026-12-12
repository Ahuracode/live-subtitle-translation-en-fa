package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A phone that recognizes slower than real time (2.5x here) must keep its captions near the
 * playback position. Before the catch-up, the recognizer drifted further behind with every chunk
 * (and after the 30 s ring overflowed it restarted at the oldest audio kept, staying ~30 s late):
 * captions arrived long after their speech, and finals were dropped as stale.
 */
class SlowRecognizerCatchUpTest {

    /** One committed sentence per pushed chunk, 250 ms of compute per 100 ms of audio. */
    private class SlowRecognizer : SpeechRecognizer {
        override val chunkMs = 100
        override fun newSession(languages: String?, startLanguage: String?) =
            object : RecognizerSession {
                var samples = 0L
                var n = 0
                override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                    Thread.sleep(250)
                    val start = samples / 16_000.0
                    samples += count
                    return listOf(
                        AsrEvent.Commit(
                            listOf(
                                AsrWord(
                                    "w${n++}.",
                                    start,
                                    samples / 16_000.0,
                                ),
                            ),
                        ),
                    )
                }
                override fun finish() = emptyList<AsrEvent>()
                override val language: String? = "en"
                override fun close() {}
            }
        override fun close() {}
    }

    @Test
    fun slowerThanRealTimeRecognitionCatchesUpWithThePlayback() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            object : EngineFactory {
                override fun createRecognizer(): SpeechRecognizer = SlowRecognizer()
                override fun createTranslator() = SentenceTranslator { "fa:$it" }
            },
            subtitles,
            LiveCaptionsConfig(
                maxRecognitionLagMs = 1_500,
                overlapMs = 300,
                speculativeTranslation = false,
            ),
        )
        engine.start()
        val deadline = System.currentTimeMillis() + 5_000
        while (!engine.isReady && System.currentTimeMillis() < deadline) Thread.sleep(10)
        // 4 s of audio at the playback rate
        val chunk = FloatArray(1_600)
        val started = System.nanoTime()
        for (i in 0 until 40) {
            engine.onPcm(
                chunk,
                chunk.size,
                i * 100_000L,
            )
            val sleep = (i + 1) * 100L - (System.nanoTime() - started) / 1_000_000
            if (sleep > 0) Thread.sleep(sleep)
        }
        // without catching up, the recognizer is at ~1.6 s of the 4 s now and needs 6 more seconds
        val end = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < end &&
            subtitles.current().finals.none { it.endTimeMs >= 2_500 }
        ) {
            Thread.sleep(20)
        }
        val newestEnd = subtitles.current().finals.maxOfOrNull { it.endTimeMs } ?: -1
        val catchUps = engine.stats.asrCatchUps.get()
        engine.close()
        assertTrue(
            "captions ${4_000 - newestEnd}ms behind the newest audio of 4000ms",
            newestEnd >= 2_500,
        )
        assertTrue(
            "never caught up (catch-ups=$catchUps)",
            catchUps >= 1,
        )
        assertTrue(engine.stats.realTimeFactor() > 1.5)
    }
}
