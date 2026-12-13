package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.TranslatorStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.persianText
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the blank Persian-only overlay of v0.2.0.
 *
 * Real tinyasr (measured with the en-fa model on English speech) streams words as partial
 * results ("open" = settled, "tail" = still changing) and commits them only at the end of a turn,
 * often 5-15 s after they were spoken. v0.2.0 translated only committed words while a sentence
 * was being spoken, and only Persian is shown, so during speech the screen stayed empty.
 */
class NoCaptionsRegressionTest {

    /**
     * tinyasr-like: one word every 0.4 s; every push reports a partial with all words heard so
     * far (the newest one as "tail"); nothing is committed before [commitAtSec], when words up
     * to [commitWords] are committed. The first word's start jitters by 40 ms between partials,
     * as tinyasr's does.
     */
    private class PartialOnlyRecognizer(
        private val commitAtSec: Double = Double.MAX_VALUE,
        private val commitWords: Int = 0,
        private val lastWord: Int = Int.MAX_VALUE,
    ) : SpeechRecognizer {
        override val chunkMs = 100
        override fun newSession(languages: String?, startLanguage: String?) =
            object : RecognizerSession {
                var samples = 0L
                var pushes = 0
                var committed = false
                override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                    samples += count
                    pushes++
                    val t = samples / 16_000.0
                    val heard = (
                        0..minOf(
                            lastWord,
                            (t / 0.4).toInt() - 1,
                        )
                        ).map { i ->
                        val start = i * 0.4 + if (i == 0 && pushes % 2 == 0) 0.04 else 0.0
                        AsrWord(
                            if (i == commitWords - 1) "w$i." else "w$i",
                            start,
                            i * 0.4 + 0.3,
                        )
                    }
                    val out = ArrayList<AsrEvent>()
                    var rest = heard
                    if (!committed && t >= commitAtSec) {
                        committed = true
                        out += AsrEvent.Commit(heard.take(commitWords))
                    }
                    if (committed) rest = heard.drop(commitWords)
                    if (rest.isNotEmpty()) {
                        out += AsrEvent.Partial(
                            rest.dropLast(1),
                            rest.takeLast(1),
                        )
                    }
                    return out
                }
                override fun finish() = emptyList<AsrEvent>()
                override val language: String? = "en"
                override fun close() {}
            }
        override fun close() {}
    }

    private class Factory(
        private val recognizer: () -> SpeechRecognizer,
        private val translator: () -> SentenceTranslator,
    ) : EngineFactory {
        override fun createRecognizer() = recognizer()
        override fun createTranslator() = translator()
    }

    private fun feed(engine: LiveCaptionsEngine, fromSec: Double, toSec: Double) {
        val chunk = FloatArray(1_600)
        var t = fromSec
        while (t < toSec - 1e-9) {
            engine.onPcm(
                chunk,
                chunk.size,
                (t * 1_000_000).toLong(),
            )
            t += 0.1
        }
    }

    private fun waitFor(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout")
            Thread.sleep(10)
        }
    }

    private val config = LiveCaptionsConfig(
        speculativeDebounceMs = 0,
        maxStartBacklogMs = Long.MAX_VALUE,
    )

    @Test
    fun persianIsShownWhileTheRecognizerHasCommittedNothingYet() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            Factory(
                { PartialOnlyRecognizer() },
                { SentenceTranslator { "fa:$it" } },
            ),
            subtitles,
            config,
        )
        engine.start()
        waitFor { engine.isReady }
        feed(
            engine,
            0.0,
            3.0,
        )
        // the settled partial words (all but the newest) are translated as a Persian draft
        waitFor {
            CaptionTimeline.persianAt(
                subtitles.current(),
                2_900,
            )?.translatedText
                ?.startsWith("fa:w0 w1 w2") == true
        }
        assertTrue(subtitles.current().finals.isEmpty())
        assertEquals(
            SegmentStatus.PARTIAL,
            subtitles.current().draft!!.status,
        )
        engine.close()
    }

    @Test
    fun aFinalShorterThanItsDraftKeepsTheDraftTranslationUntilItsOwnArrives() {
        val subtitles = SubtitleManager()
        val release = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<String>()
        val engine = LiveCaptionsEngine(
            Factory(
                {
                    PartialOnlyRecognizer(
                        commitAtSec = 2.5,
                        commitWords = 3,
                    )
                },
                {
                    SentenceTranslator {
                        calls += it
                        // the final sentence's own translation waits until released
                        if (it == "w0 w1 w2.") {
                            release.await(
                                5,
                                TimeUnit.SECONDS,
                            )
                        }
                        "fa:$it"
                    }
                },
            ),
            subtitles,
            config,
        )
        engine.start()
        waitFor { engine.isReady }
        feed(
            engine,
            0.0,
            2.4,
        )
        waitFor { subtitles.current().draft?.translatedText?.startsWith("fa:w0 w1 w2. w3") == true }
        // "w0 w1 w2." is committed and ends the sentence: shorter than the draft ("… w3 w4")
        feed(
            engine,
            2.4,
            3.0,
        )
        waitFor { subtitles.current().finals.isNotEmpty() }
        val final = subtitles.current().finals.single()
        assertEquals(
            "w0 w1 w2.",
            final.originalText,
        )
        assertNotNull(
            "the final shows the draft's Persian meanwhile",
            final.persianText,
        )
        release.countDown()
        waitFor { subtitles.current().finals.single().status == SegmentStatus.DONE }
        assertEquals(
            "fa:w0 w1 w2.",
            subtitles.current().finals.single().translatedText,
        )
        engine.close()
    }

    @Test
    fun aTranslatorThatCannotLoadIsReportedApartFromTheRecognizerStatus() {
        val subtitles = SubtitleManager()
        val statuses = CopyOnWriteArrayList<LiveCaptionsStatus>()
        val translatorStatuses = CopyOnWriteArrayList<TranslatorStatus>()
        val engine = LiveCaptionsEngine(
            Factory(
                { PartialOnlyRecognizer() },
                { throw IllegalStateException("no marian") },
            ),
            subtitles,
            config,
            onStatus = { statuses += it },
            onTranslatorStatus = { translatorStatuses += it },
        )
        engine.start()
        waitFor { translatorStatuses.any { it is TranslatorStatus.LoadFailed } }
        waitFor { statuses.contains(LiveCaptionsStatus.Listening) }
        assertEquals(
            "no marian",
            (translatorStatuses.last() as TranslatorStatus.LoadFailed).detail,
        )
        engine.close()
    }

    @Test
    fun failingTranslationsAreReportedAndRecoveryIsToo() {
        val subtitles = SubtitleManager()
        val translatorStatuses = CopyOnWriteArrayList<TranslatorStatus>()
        val fail = java.util.concurrent.atomic.AtomicBoolean(true)
        val engine = LiveCaptionsEngine(
            Factory(
                { PartialOnlyRecognizer() },
                { SentenceTranslator { if (fail.get()) error("ORT run failed") else "fa:$it" } },
            ),
            subtitles,
            config,
            onTranslatorStatus = { translatorStatuses += it },
        )
        engine.start()
        waitFor { engine.isReady }
        // one new word at a time, so each draft is tried (and fails) on its own
        var t = 0.0
        while (translatorStatuses.none { it is TranslatorStatus.Failing } && t < 6.0) {
            feed(
                engine,
                t,
                t + 0.4,
            )
            t += 0.4
            Thread.sleep(150)
        }
        assertTrue(translatorStatuses.any { it is TranslatorStatus.Failing })
        fail.set(false)
        feed(
            engine,
            t,
            t + 1.2,
        )
        waitFor { translatorStatuses.last() is TranslatorStatus.Ready }
        engine.close()
    }

    @Test
    fun nnapiFailingAtRunTimeContinuesOnTheCpu() {
        var primaryClosed = false
        val primary = object : SentenceTranslator, java.io.Closeable {
            override fun translate(sentence: String): String = error("ANEURALNETWORKS_OP_FAILED")
            override val label = "marian-onnx/nnapi"
            override fun close() {
                primaryClosed = true
            }
        }
        val translator = CpuFallbackTranslator(
            primary,
            {
                object : SentenceTranslator {
                    override fun translate(sentence: String) = "cpu:$sentence"
                    override val label = "marian-onnx/cpu"
                }
            },
        )
        assertEquals(
            "cpu:hello",
            translator.translate("hello"),
        )
        assertEquals(
            "cpu:again",
            translator.translate("again"),
        )
        assertTrue(primaryClosed)
        assertTrue(translator.label.startsWith("marian-onnx/cpu"))
    }

    @Test
    fun aStaleFinalIsCountedButKeepsTheDraftPersian() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            Factory(
                {
                    PartialOnlyRecognizer(
                        commitAtSec = 2.5,
                        commitWords = 3,
                        lastWord = 4,
                    )
                },
                { SentenceTranslator { "fa:$it" } },
            ),
            subtitles,
            // every final counts as stale: only its draft translation can be shown (and no
            // exception for the newest final of a burst)
            config.copy(
                translationStaleMs = -1,
                translateNewestOfBurst = false,
            ),
        )
        engine.start()
        waitFor { engine.isReady }
        feed(
            engine,
            0.0,
            2.4,
        )
        waitFor { subtitles.current().draft?.translatedText?.startsWith("fa:w0 w1 w2. w3") == true }
        feed(
            engine,
            2.4,
            3.0,
        )
        // The stale counter is incremented before the segment is marked: wait for the status
        // too (asserting right after the counter was flaky).
        waitFor {
            engine.metrics.finalsStale.get() == 1 &&
                subtitles.current().finals.singleOrNull()?.status == SegmentStatus.DONE
        }
        val final = subtitles.current().finals.single()
        // markTranslationUnavailable: a final with usable draft Persian stays DONE (shown)
        assertEquals(
            SegmentStatus.DONE,
            final.status,
        )
        assertNotNull(
            "a stale final keeps the Persian it showed",
            final.persianText,
        )
        assertNotNull(
            CaptionTimeline.persianAt(
                subtitles.current(),
                final.endTimeMs,
            ),
        )
        engine.close()
    }

    @Test
    fun missingNativeLibrariesAreReportedNotSilent() {
        // the Gradle JVM test run has no liblivecaptions_asr (the host-model CI job has one)
        org.junit.Assume.assumeTrue(System.getProperty("livecaptions.native.dir") == null)
        assertEquals(
            false,
            NativeLibraries.loadAsr(),
        )
        val statuses = CopyOnWriteArrayList<LiveCaptionsStatus>()
        val missing = java.io.File("does-not-exist")
        val engine = LiveCaptionsEngine(
            NativeEngineFactory(
                ModelFiles(
                    missing,
                    missing,
                    missing,
                ),
                LiveCaptionsConfig(),
            ),
            SubtitleManager(),
            onStatus = { statuses += it },
        )
        engine.start()
        waitFor { statuses.any { it is LiveCaptionsStatus.Error } }
        val error = statuses.filterIsInstance<LiveCaptionsStatus.Error>().first()
        assertEquals(
            LiveCaptionsStatus.Reason.MODEL_LOAD_FAILED,
            error.reason,
        )
        assertTrue(
            error.detail.orEmpty(),
            error.detail.orEmpty().contains("native library unavailable"),
        )
        engine.close()
    }
}
