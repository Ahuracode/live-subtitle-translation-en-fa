package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pipeline behaviour with fake engines: timing on the media clock, translation, seeks. */
class LiveCaptionsEngineTest {

    /** Emits one sentence "word<n>." per second of audio, timed in session seconds. */
    private class FakeRecognizer(private val persian: Boolean = false) : SpeechRecognizer {
        override val chunkMs = 100
        override fun newSession(languages: String?, startLanguage: String?) = object : RecognizerSession {
            var samples = 0L
            var emitted = 0
            override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                samples += count
                val out = ArrayList<AsrEvent>()
                while ((emitted + 1) * 16_000L <= samples) {
                    val t = emitted.toDouble()
                    val text = if (persian) "سلام$emitted." else "word$emitted."
                    out += AsrEvent.Commit(listOf(AsrWord(text, t + 0.2, t + 0.8)))
                    emitted++
                }
                return out
            }
            override fun finish() = emptyList<AsrEvent>()
            override val language: String? = if (persian) "fa" else "en"
            override fun close() {}
        }
        override fun close() {}
    }

    private class Factory(
        private val persian: Boolean = false,
        private val translate: (String) -> String = { "fa:$it" },
    ) : EngineFactory {
        override fun createRecognizer(): SpeechRecognizer = FakeRecognizer(persian)
        override fun createLanguageIdentifier(): LanguageIdentifier? = null
        override fun createTranslator(): SentenceTranslator = SentenceTranslator { translate(it) }
    }

    private fun feed(engine: LiveCaptionsEngine, seconds: Int, startUs: Long) {
        val chunk = FloatArray(1_600)
        for (i in 0 until seconds * 10) engine.onPcm(chunk, chunk.size, startUs + i * 100_000L)
    }

    private fun waitFor(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout")
            Thread.sleep(20)
        }
    }

    @Test
    fun englishSentencesAreTimedOnTheMediaClockAndTranslated() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(Factory(), subtitles)
        engine.start()
        feed(engine, seconds = 3, startUs = 10_000_000L)
        waitFor { subtitles.current().finals.count { it.status == SegmentStatus.DONE } == 3 }
        val finals = subtitles.current().finals
        assertEquals(listOf(10_200L, 11_200L, 12_200L), finals.map { it.startTimeMs })
        assertEquals("fa:word0.", finals[0].translatedText)
        assertEquals(CaptionLanguage.ENGLISH, finals[0].language)
        engine.close()
    }

    @Test
    fun persianIsNotTranslated() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(Factory(persian = true, translate = { error("must not translate") }), subtitles)
        engine.start()
        feed(engine, seconds = 2, startUs = 0)
        waitFor { subtitles.current().finals.size == 2 }
        assertTrue(subtitles.current().finals.all { it.language == CaptionLanguage.PERSIAN && it.translatedText == null })
        engine.close()
    }

    @Test
    fun resultsForTheOldPositionNeverAppearAfterSeek() {
        val subtitles = SubtitleManager()
        val translationStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = LiveCaptionsEngine(
            Factory(translate = {
                if (translationStarted.count > 0) {
                    translationStarted.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    "late"
                } else {
                    "fresh"
                }
            }),
            subtitles,
        )
        engine.start()
        feed(engine, seconds = 1, startUs = 0)
        assertTrue(translationStarted.await(5, TimeUnit.SECONDS))
        engine.onStreamStart(120_000_000L) // seek to 2:00 while translating
        release.countDown()
        feed(engine, seconds = 1, startUs = 120_000_000L)
        waitFor { subtitles.current().finals.any { it.startTimeMs >= 120_000 && it.status == SegmentStatus.DONE } }
        Thread.sleep(200)
        assertTrue(subtitles.current().finals.none { it.translatedText == "late" })
        assertTrue(subtitles.current().finals.any { it.translatedText == "fresh" })
        engine.close()
    }

    @Test
    fun captionsStartedMidStreamUseThePlayerPosition() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(Factory(), subtitles)
        engine.start()
        // no onStreamStart: captions were turned on during playback at 0:42
        feed(engine, seconds = 1, startUs = 42_000_000L)
        waitFor { subtitles.current().finals.isNotEmpty() }
        assertEquals(42_200L, subtitles.current().finals[0].startTimeMs)
        engine.close()
    }

    @Test
    fun translationQueueIsBounded() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            Factory(translate = { Thread.sleep(300); "t" }),
            subtitles,
            LiveCaptionsConfig(translationQueueCapacity = 2),
        )
        engine.start()
        feed(engine, seconds = 8, startUs = 0)
        waitFor(10_000) { subtitles.current().finals.size == 8 && subtitles.current().finals.none { it.status == SegmentStatus.TRANSLATING } }
        val skipped = subtitles.current().finals.count { it.status == SegmentStatus.TRANSLATION_SKIPPED }
        assertTrue("some sentences should be skipped, got $skipped", skipped > 0)
        engine.close()
    }
}
