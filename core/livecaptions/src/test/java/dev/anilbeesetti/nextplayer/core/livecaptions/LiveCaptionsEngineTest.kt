package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.persianText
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
        override fun newSession(languages: String?, startLanguage: String?) =
            object : RecognizerSession {
                var samples = 0L
                var emitted = 0
                override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                    samples += count
                    val out = ArrayList<AsrEvent>()
                    while ((emitted + 1) * 16_000L <= samples) {
                        val t = emitted.toDouble()
                        val text = if (persian) "سلام$emitted." else "word$emitted."
                        out += AsrEvent.Commit(
                            listOf(
                                AsrWord(
                                    text,
                                    t + 0.2,
                                    t + 0.8,
                                ),
                            ),
                        )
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
        override fun createTranslator(): SentenceTranslator = SentenceTranslator { translate(it) }
    }

    private fun feed(engine: LiveCaptionsEngine, seconds: Int, startUs: Long) {
        val chunk = FloatArray(1_600)
        for (i in 0 until seconds * 10) {
            engine.onPcm(
                chunk,
                chunk.size,
                startUs + i * 100_000L,
            )
        }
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
        val engine = LiveCaptionsEngine(
            Factory(),
            subtitles,
        )
        engine.start()
        feed(
            engine,
            seconds = 3,
            startUs = 10_000_000L,
        )
        waitFor { subtitles.current().finals.count { it.status == SegmentStatus.DONE } == 3 }
        val finals = subtitles.current().finals
        assertEquals(
            listOf(
                10_200L,
                11_200L,
                12_200L,
            ),
            finals.map { it.startTimeMs },
        )
        assertEquals(
            "fa:word0.",
            finals[0].translatedText,
        )
        assertEquals(
            CaptionLanguage.ENGLISH,
            finals[0].language,
        )
        engine.close()
    }

    @Test
    fun speechIsAlwaysRecognizedAsEnglishAndTranslated() {
        val subtitles = SubtitleManager()
        val sessions = java.util.concurrent.CopyOnWriteArrayList<String>()
        val factory = object : EngineFactory {
            override fun createRecognizer(): SpeechRecognizer {
                val inner = FakeRecognizer(persian = true)
                return object : SpeechRecognizer by inner {
                    override fun newSession(languages: String?, startLanguage: String?) =
                        inner.newSession(
                            languages,
                            startLanguage,
                        ).also { sessions += "$languages/$startLanguage" }
                }
            }
            override fun createTranslator(): SentenceTranslator = SentenceTranslator { "fa:$it" }
        }
        val engine = LiveCaptionsEngine(
            factory,
            subtitles,
        )
        engine.start()
        feed(
            engine,
            seconds = 2,
            startUs = 0,
        )
        waitFor { subtitles.current().finals.count { it.status == SegmentStatus.DONE } == 2 }
        // no language detection: even Persian-looking text is treated as English and translated
        assertTrue(
            subtitles.current().finals.all {
                it.language == CaptionLanguage.ENGLISH &&
                    it.translatedText == "fa:${it.originalText}"
            },
        )
        assertTrue(sessions.isNotEmpty())
        assertTrue(sessions.all { it == "en/en" })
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
                    release.await(
                        5,
                        TimeUnit.SECONDS,
                    )
                    "late"
                } else {
                    "fresh"
                }
            }),
            subtitles,
        )
        engine.start()
        feed(
            engine,
            seconds = 1,
            startUs = 0,
        )
        assertTrue(
            translationStarted.await(
                5,
                TimeUnit.SECONDS,
            ),
        )
        engine.onStreamStart(120_000_000L) // seek to 2:00 while translating
        release.countDown()
        feed(
            engine,
            seconds = 1,
            startUs = 120_000_000L,
        )
        waitFor {
            subtitles.current().finals.any {
                it.startTimeMs >= 120_000 &&
                    it.status == SegmentStatus.DONE
            }
        }
        Thread.sleep(200)
        assertTrue(subtitles.current().finals.none { it.translatedText == "late" })
        assertTrue(subtitles.current().finals.any { it.translatedText == "fresh" })
        engine.close()
    }

    @Test
    fun captionsStartedMidStreamUseThePlayerPosition() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            Factory(),
            subtitles,
        )
        engine.start()
        // no onStreamStart: captions were turned on during playback at 0:42
        feed(
            engine,
            seconds = 1,
            startUs = 42_000_000L,
        )
        waitFor { subtitles.current().finals.isNotEmpty() }
        assertEquals(
            42_200L,
            subtitles.current().finals[0].startTimeMs,
        )
        engine.close()
    }

    @Test
    fun translationQueueIsBounded() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            Factory(translate = {
                Thread.sleep(300)
                "t"
            }),
            subtitles,
            LiveCaptionsConfig(
                translationQueueCapacity = 2,
                maxStartBacklogMs = Long.MAX_VALUE,
                // 8 s of audio arrive at once here: no catch-up skipping
                maxRecognitionLagMs = Long.MAX_VALUE,
            ),
        )
        engine.start()
        feed(
            engine,
            seconds = 8,
            startUs = 0,
        )
        waitFor(10_000) {
            subtitles.current().finals.size == 8 &&
                subtitles.current().finals.none { it.status == SegmentStatus.TRANSLATING }
        }
        val skipped = subtitles.current().finals.count {
            it.status ==
                SegmentStatus.TRANSLATION_SKIPPED
        }
        assertTrue(
            "some sentences should be skipped, got $skipped",
            skipped > 0,
        )
        // every skipped final is counted with its reason (queue full), none silently lost
        assertEquals(
            skipped,
            engine.metrics.finalsDropped.get() + engine.metrics.finalsStale.get(),
        )
        engine.close()
    }

    @Test
    fun aResultComputedDuringASeekIsDropped() {
        val subtitles = SubtitleManager()
        val pushBlocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val factory = object : EngineFactory {
            override fun createRecognizer(): SpeechRecognizer = object : SpeechRecognizer {
                override val chunkMs = 100
                var first = true
                override fun newSession(
                    languages: String?,
                    startLanguage: String?,
                ): RecognizerSession {
                    val inner = FakeRecognizer().newSession(
                        languages,
                        startLanguage,
                    )
                    val blockThis = first
                    first = false
                    return object : RecognizerSession by inner {
                        override fun push(
                            pcm: FloatArray,
                            offset: Int,
                            count: Int,
                        ): List<AsrEvent> {
                            val events = inner.push(
                                pcm,
                                offset,
                                count,
                            )
                            if (blockThis && events.isNotEmpty()) {
                                // a long decode: the user seeks meanwhile
                                pushBlocked.countDown()
                                release.await(
                                    5,
                                    TimeUnit.SECONDS,
                                )
                            }
                            return events
                        }
                    }
                }
                override fun close() {}
            }
            override fun createTranslator(): SentenceTranslator = SentenceTranslator { "fa:$it" }
        }
        val engine = LiveCaptionsEngine(
            factory,
            subtitles,
        )
        engine.start()
        feed(
            engine,
            seconds = 1,
            startUs = 0,
        )
        assertTrue(
            pushBlocked.await(
                5,
                TimeUnit.SECONDS,
            ),
        )
        engine.onStreamStart(60_000_000L)
        release.countDown()
        feed(
            engine,
            seconds = 1,
            startUs = 60_000_000L,
        )
        waitFor { subtitles.current().finals.isNotEmpty() }
        Thread.sleep(200)
        val finals = subtitles.current().finals
        assertTrue(
            "stale result leaked: $finals",
            finals.all { it.startTimeMs >= 60_000 },
        )
        engine.close()
    }

    @Test
    fun audioThatPiledUpWhileLoadingIsSkipped() {
        val subtitles = SubtitleManager()
        val loaded = CountDownLatch(1)
        val factory = object : EngineFactory {
            override fun createRecognizer(): SpeechRecognizer {
                loaded.await(
                    5,
                    TimeUnit.SECONDS,
                )
                return FakeRecognizer()
            }
            override fun createTranslator(): SentenceTranslator = SentenceTranslator { it }
        }
        val engine = LiveCaptionsEngine(
            factory,
            subtitles,
        )
        engine.start()
        feed(
            engine,
            seconds = 10,
            startUs = 0,
        )
        loaded.countDown()
        waitFor { subtitles.current().finals.isNotEmpty() }
        assertTrue(subtitles.current().finals.all { it.startTimeMs >= 8_500 })
        engine.close()
    }

    @Test
    fun aRuntimeFailureStopsCapturingAndIsReported() {
        val statuses = java.util.concurrent.CopyOnWriteArrayList<LiveCaptionsStatus>()
        val factory = object : EngineFactory {
            override fun createRecognizer(): SpeechRecognizer = object : SpeechRecognizer {
                override val chunkMs = 100
                override fun newSession(languages: String?, startLanguage: String?) =
                    object : RecognizerSession {
                        override fun push(
                            pcm: FloatArray,
                            offset: Int,
                            count: Int,
                        ): List<AsrEvent> = error("native failure")
                        override fun finish() = emptyList<AsrEvent>()
                        override val language: String? = null
                        override fun close() {}
                    }
                override fun close() {}
            }
            override fun createTranslator(): SentenceTranslator = SentenceTranslator { it }
        }
        val engine = LiveCaptionsEngine(
            factory,
            SubtitleManager(),
            onStatus = { statuses += it },
        )
        engine.start()
        feed(
            engine,
            seconds = 1,
            startUs = 0,
        )
        waitFor { !engine.isCapturing }
        assertTrue(
            statuses.any {
                it is LiveCaptionsStatus.Error &&
                    it.reason == LiveCaptionsStatus.Reason.RUNTIME_FAILED
            },
        )
        engine.close() // returns: both threads ended
    }

    /**
     * Words "w0 w1 …" without punctuation, one every 0.4 s of audio, "." on word [periodAfter];
     * silence after word [lastWord].
     */
    private class WordRecognizer(
        private val periodAfter: Int = Int.MAX_VALUE,
        private val lastWord: Int = Int.MAX_VALUE,
    ) : SpeechRecognizer {
        override val chunkMs = 100
        override fun newSession(languages: String?, startLanguage: String?) =
            object : RecognizerSession {
                var samples = 0L
                var emitted = 0
                override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                    samples += count
                    val out = ArrayList<AsrEvent>()
                    // a word is committed once 0.4 s of audio after its start was heard
                    while (emitted <= lastWord && (emitted + 1) * 6_400L <= samples) {
                        val t = emitted * 0.4
                        val text = if (emitted == periodAfter) "w$emitted." else "w$emitted"
                        out += AsrEvent.Commit(
                            listOf(
                                AsrWord(
                                    text,
                                    t,
                                    t + 0.3,
                                ),
                            ),
                        )
                        emitted++
                    }
                    return out
                }
                override fun finish() = emptyList<AsrEvent>()
                override val language: String? = "en"
                override fun close() {}
            }
        override fun close() {}
    }

    private class CountingTranslator : SentenceTranslator {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun translate(sentence: String): String {
            calls += sentence
            return "fa:$sentence"
        }
    }

    /** The Persian of the newest provisional (draft) segment, if any. */
    private fun draftPersian(subtitles: SubtitleManager): String? =
        subtitles.current().finals.lastOrNull { !it.isFinal }?.translatedText

    private fun wordsFactory(
        translator: SentenceTranslator,
        periodAfter: Int = Int.MAX_VALUE,
        lastWord: Int = Int.MAX_VALUE,
    ) = object : EngineFactory {
        override fun createRecognizer(): SpeechRecognizer = WordRecognizer(
            periodAfter,
            lastWord,
        )
        override fun createTranslator(): SentenceTranslator = translator
    }

    @Test
    fun theSentenceBeingSpokenGetsASpeculativePersianDraft() {
        val subtitles = SubtitleManager()
        val translator = CountingTranslator()
        val engine = LiveCaptionsEngine(
            wordsFactory(
                translator,
                periodAfter = 6,
            ),
            subtitles,
            LiveCaptionsConfig(
                speculativeDebounceMs = 0,
                maxStartBacklogMs = Long.MAX_VALUE,
                // short draft segments, so 5 words make one (the default is 8-14)
                segmentMinWords = 3,
                segmentTargetWords = 5,
                segmentMaxWords = 5,
            ),
        )
        engine.start()
        waitFor { engine.isReady }
        // w0..w4 committed (w5 started at 2.0 s is not), no pause long enough to close it
        feed(
            engine,
            seconds = 2,
            startUs = 0,
        )
        waitFor { draftPersian(subtitles) == "fa:w0 w1 w2 w3 w4" }
        // a provisional segment (not final) carries the Persian draft
        val draft = subtitles.current().finals.single()
        assertEquals(
            false,
            draft.isFinal,
        )
        // "w5 w6." ends the sentence: its final translation replaces the draft
        feed(
            engine,
            seconds = 1,
            startUs = 2_000_000L,
        )
        waitFor { subtitles.current().finals.any { it.isFinal && it.status == SegmentStatus.DONE } }
        val final = subtitles.current().finals.single { it.isFinal }
        assertEquals(
            "w0 w1 w2 w3 w4 w5 w6.",
            final.originalText,
        )
        assertEquals(
            "fa:w0 w1 w2 w3 w4 w5 w6.",
            final.translatedText,
        )
        engine.close()
    }

    @Test
    fun aPauseClosesTheSentenceAndReusesItsSpeculativeTranslation() {
        val subtitles = SubtitleManager()
        val translator = CountingTranslator()
        val engine = LiveCaptionsEngine(
            wordsFactory(
                translator,
                lastWord = 4,
            ),
            subtitles,
            LiveCaptionsConfig(
                speculativeDebounceMs = 0,
                maxStartBacklogMs = Long.MAX_VALUE,
                // short draft segments, so 5 words make one (the default is 8-14)
                segmentMinWords = 3,
                segmentTargetWords = 5,
                segmentMaxWords = 5,
            ),
        )
        engine.start()
        waitFor { engine.isReady }
        feed(
            engine,
            seconds = 2,
            startUs = 0,
        )
        waitFor { draftPersian(subtitles) == "fa:w0 w1 w2 w3 w4" }
        // one second without words: the 650 ms pause closes the sentence without punctuation,
        // without waiting for an end-of-turn, and its draft translation is reused
        feed(
            engine,
            seconds = 1,
            startUs = 2_000_000L,
        )
        waitFor { subtitles.current().finals.any { it.isFinal && it.status == SegmentStatus.DONE } }
        val final = subtitles.current().finals.single { it.isFinal }
        assertEquals(
            "w0 w1 w2 w3 w4",
            final.originalText,
        )
        assertEquals(
            "fa:w0 w1 w2 w3 w4",
            final.translatedText,
        )
        assertEquals(
            1,
            translator.calls.count { it == "w0 w1 w2 w3 w4" },
        )
        engine.close()
    }

    @Test
    fun failedFinalTranslationDoesNotEraseAnExistingSpeculativePersianResult() {
        val subtitles = SubtitleManager()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val speculativeFinished = CountDownLatch(1)
        val translator = object : SentenceTranslator {
            override fun translate(sentence: String): String {
                if (calls.getAndIncrement() == 0) {
                    speculativeFinished.countDown()
                    return "ترجمه موقت"
                }
                throw IllegalStateException("simulated final translation failure")
            }
        }
        val engine = LiveCaptionsEngine(
            wordsFactory(
                translator,
                periodAfter = 6,
            ),
            subtitles,
            LiveCaptionsConfig(
                speculativeDebounceMs = 0,
                maxStartBacklogMs = Long.MAX_VALUE,
                // short draft segments, so 5 words make one (the default is 8-14)
                segmentMinWords = 3,
                segmentTargetWords = 5,
                segmentMaxWords = 5,
            ),
        )
        engine.start()
        waitFor { engine.isReady }
        feed(
            engine,
            seconds = 2,
            startUs = 0,
        )
        assertTrue(
            speculativeFinished.await(
                5,
                TimeUnit.SECONDS,
            ),
        )
        waitFor { draftPersian(subtitles) == "ترجمه موقت" }

        feed(
            engine,
            seconds = 1,
            startUs = 2_000_000L,
        )
        waitFor {
            subtitles.current().finals.any { it.isFinal && it.status != SegmentStatus.TRANSLATING }
        }
        val final = subtitles.current().finals.single { it.isFinal }
        assertEquals(
            "ترجمه موقت",
            final.translatedText,
        )
        assertEquals(
            SegmentStatus.DONE,
            final.status,
        )
        assertEquals(
            "ترجمه موقت",
            final.persianText,
        )
        engine.close()
    }

    @Test
    fun speculativeTranslationCanBeTurnedOff() {
        val subtitles = SubtitleManager()
        val translator = CountingTranslator()
        val engine = LiveCaptionsEngine(
            wordsFactory(
                translator,
                lastWord = 4,
            ),
            subtitles,
            LiveCaptionsConfig(
                speculativeTranslation = false,
                maxStartBacklogMs = Long.MAX_VALUE,
            ),
        )
        engine.start()
        waitFor { engine.isReady }
        feed(
            engine,
            seconds = 3,
            startUs = 0,
        )
        waitFor { subtitles.current().finals.any { it.status == SegmentStatus.DONE } }
        assertEquals(
            listOf("w0 w1 w2 w3 w4"),
            translator.calls.toList(),
        )
        engine.close()
    }

    /** Counts what was created and closed; push() can simulate a slow, uninterruptible native call. */
    private class TrackingFactory(private val pushMs: Long = 0) : EngineFactory {
        val created = java.util.concurrent.atomic.AtomicInteger()
        val closed = java.util.concurrent.atomic.AtomicInteger()
        val inPush = CountDownLatch(1)

        override fun createRecognizer(): SpeechRecognizer {
            created.incrementAndGet()
            return object : SpeechRecognizer {
                override val chunkMs = 100
                override fun newSession(
                    languages: String?,
                    startLanguage: String?,
                ): RecognizerSession {
                    created.incrementAndGet()
                    return object : RecognizerSession {
                        override fun push(
                            pcm: FloatArray,
                            offset: Int,
                            count: Int,
                        ): List<AsrEvent> {
                            inPush.countDown()
                            // like a JNI call: ignores interrupts and runs to its end
                            val end = System.nanoTime() + pushMs * 1_000_000
                            while (System.nanoTime() < end) Thread.onSpinWait()
                            return emptyList()
                        }
                        override fun finish() = emptyList<AsrEvent>()
                        override val language: String? = "en"
                        override fun close() {
                            closed.incrementAndGet()
                        }
                    }
                }
                override fun close() {
                    closed.incrementAndGet()
                }
            }
        }

        override fun createTranslator(): SentenceTranslator {
            created.incrementAndGet()
            return object : SentenceTranslator, java.io.Closeable {
                override fun translate(sentence: String) = sentence
                override fun close() {
                    closed.incrementAndGet()
                }
            }
        }
    }

    @Test
    fun closeDuringANativeCallReturnsOnlyAfterEverythingIsReleased() {
        repeat(5) {
            val factory = TrackingFactory(pushMs = 150)
            val engine = LiveCaptionsEngine(
                factory,
                SubtitleManager(),
            )
            engine.start()
            feed(
                engine,
                seconds = 1,
                startUs = 0,
            )
            assertTrue(
                factory.inPush.await(
                    5,
                    TimeUnit.SECONDS,
                ),
            )
            engine.close()
            // no thread may still hold a model once close() returned
            assertEquals(
                factory.created.get(),
                factory.closed.get(),
            )
            assertTrue(factory.created.get() >= 2)
        }
    }

    @Test
    fun closeWhileIdleIsPromptAndIdempotent() {
        val factory = TrackingFactory()
        val engine = LiveCaptionsEngine(
            factory,
            SubtitleManager(),
        )
        engine.start()
        waitFor { factory.created.get() >= 2 } // recognizer and translator loaded, no audio yet
        val started = System.nanoTime()
        engine.close()
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        assertEquals(
            factory.created.get(),
            factory.closed.get(),
        )
        engine.close()
        assertEquals(
            factory.created.get(),
            factory.closed.get(),
        )
        assertTrue(!engine.isCapturing)
    }
}
