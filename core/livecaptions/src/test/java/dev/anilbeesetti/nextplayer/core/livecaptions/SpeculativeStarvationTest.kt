package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.anilbeesetti.nextplayer.core.livecaptions.model.persianText

/**
 * Continuous speech: the settled ("open") words grow with every recognizer step, faster than the
 * speculative debounce. Persian drafts must still appear while the speaker goes on, not only at
 * the next pause (before the max wait, no draft was translated during continuous speech, so the
 * Persian-only screen stayed empty).
 */
class SpeculativeStarvationTest {

    /** A new settled word every 100 ms chunk; nothing is ever committed. */
    private class StreamingRecognizer : SpeechRecognizer {
        override val chunkMs = 100
        override fun newSession(languages: String?, startLanguage: String?) =
            object : RecognizerSession {
                var chunks = 0
                override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                    chunks++
                    val open = (0 until chunks).map {
                        AsrWord(
                            "w$it",
                            it * 0.1,
                            it * 0.1 + 0.08,
                        )
                    }
                    return listOf(
                        AsrEvent.Partial(
                            open,
                            emptyList(),
                        ),
                    )
                }

                override fun finish() = emptyList<AsrEvent>()
                override val language: String = "en"
                override fun close() {}
            }

        override fun close() {}
    }

    /** (translations started while speaking, polls that found a Persian draft) */
    private fun speak(config: LiveCaptionsConfig): Pair<Int, Int> {
        val translations = AtomicInteger()
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            object : EngineFactory {
                override fun createRecognizer(): SpeechRecognizer = StreamingRecognizer()
                override fun createTranslator() = SentenceTranslator {
                    translations.incrementAndGet()
                    "fa:$it"
                }
            },
            subtitles,
            config,
        )
        engine.start()
        while (!engine.isReady) Thread.sleep(10)
        val chunk = FloatArray(1_600)
        var persianWhileSpeaking = 0
        val started = System.nanoTime()
        for (i in 0 until 40) { // 4 s of speech, fed in real time
            engine.onPcm(
                chunk,
                chunk.size,
                i * 100_000L,
            )
            val due = started + (i + 1) * 100_000_000L
            val waitMs = (due - System.nanoTime()) / 1_000_000
            if (waitMs > 0) Thread.sleep(waitMs)
            // a provisional (draft) segment with Persian on the timeline
            if (subtitles.current().finals.any { !it.isFinal && it.persianText != null }) persianWhileSpeaking++
        }
        val duringSpeech = translations.get()
        engine.close()
        return duringSpeech to persianWhileSpeaking
    }

    // long sentences, so no sentence closes during the clip
    private val longSentences = LiveCaptionsConfig(
        sentenceMaxWords = 1_000,
        sentenceMaxMs = 60_000,
    )

    @Test
    fun draftsAreTranslatedDuringContinuousSpeech() {
        val (duringSpeech, persianWhileSpeaking) = speak(longSentences)
        assertTrue(
            "drafts translated during speech: $duringSpeech",
            duringSpeech >= 3,
        )
        assertTrue(
            "Persian on screen while speaking: $persianWhileSpeaking",
            persianWhileSpeaking >= 10,
        )
    }

    @Test
    fun segmentDraftsDoNotDependOnTheDebounce() {
        // v0.5.1: with the debounce alone (no max wait) nothing was translated while the words
        // kept changing. Draft segments are closed ones: they are translated however long the
        // debounce / max wait are (these settings no longer affect them).
        val (duringSpeech, persianWhileSpeaking) =
            speak(longSentences.copy(speculativeMaxWaitMs = Long.MAX_VALUE / 4))
        assertTrue(
            "drafts translated during speech: $duringSpeech",
            duringSpeech >= 3,
        )
        assertTrue(
            "Persian on screen while speaking: $persianWhileSpeaking",
            persianWhileSpeaking >= 10,
        )
    }
}
