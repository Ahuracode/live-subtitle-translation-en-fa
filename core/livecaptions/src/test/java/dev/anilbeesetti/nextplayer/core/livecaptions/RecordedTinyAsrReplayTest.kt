package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEventParser
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MarianTranslator
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays events recorded from the real tinyasr en-fa model (tinyasr_session_push, 320 ms chunks,
 * langs "en", beam 2, low-CPU) on real English speech, in real time (scaled by [SPEED]), through
 * the engine, and checks what the Persian-only overlay shows at the playback position.
 *
 * Recordings (src/test/resources/tinyasr-events): jfk.wav (whisper.cpp sample, 11 s; tinyasr
 * commits nothing before the end of the audio) and 45 s of LibriVox "The Count of Monte Cristo"
 * ch. 1 (public domain; commits arrive 5-15 s after the words were spoken).
 *
 * The translator is a fake that takes [FAKE_MT_MS] per sentence (about a mid-range phone's Marian
 * time), or the real Marian model when -Dlivecaptions.marian.dir / LC_MARIAN points at it.
 */
class RecordedTinyAsrReplayTest {
    private class Replay(name: String) : SpeechRecognizer {
        private val pushes: List<List<AsrEvent>>
        private val finish: List<AsrEvent>

        init {
            val lines = javaClass.classLoader!!.getResourceAsStream("tinyasr-events/$name")!!
                .bufferedReader().readLines()
            pushes = lines.filterNot { it.startsWith("FINISH") }
                .map { AsrEventParser.parse(it.substringAfter('\t')) }
            finish =
                AsrEventParser.parse(lines.first { it.startsWith("FINISH") }.substringAfter('\t'))
        }

        val seconds: Double get() = pushes.size * 0.32

        override val chunkMs = 320
        override fun newSession(languages: String?, startLanguage: String?) =
            object : RecognizerSession {
                var i = 0
                override fun push(pcm: FloatArray, offset: Int, count: Int) =
                    pushes.getOrElse(i++) { emptyList() }
                override fun finish() = finish
                override val language: String? = "en"
                override fun close() {}
            }
        override fun close() {}
    }

    private val marianDir = (
        System.getProperty("livecaptions.marian.dir")
            ?: System.getenv("LC_MARIAN")
        )
        ?.let(::File)?.takeIf { it.isDirectory }

    /** Fraction of the playback time a Persian line was on screen, and when the first one appeared. */
    private data class Result(val coverage: Double, val firstPersianMs: Long?)

    private fun replay(name: String, base: LiveCaptionsConfig = LiveCaptionsConfig()): Result {
        // a recording cannot be restarted: no forced finals (Round7PipelineTest covers them)
        val config = base.copy(maxUncommittedMs = Long.MAX_VALUE / 1_000)
        val recognizer = Replay(name)
        val subtitles = SubtitleManager()
        val marian = marianDir?.let {
            MarianTranslator.load(
                it,
                threads = 2,
            )
        }
        val engine = LiveCaptionsEngine(
            object : EngineFactory {
                override fun createRecognizer(): SpeechRecognizer = recognizer
                override fun createTranslator(): SentenceTranslator = marian ?: SentenceTranslator {
                    Thread.sleep(FAKE_MT_MS)
                    "فا $it"
                }
            },
            subtitles,
            config,
        )
        engine.start()
        while (!engine.isReady) Thread.sleep(10)
        val chunk = FloatArray(1_600)
        val steps = (recognizer.seconds * 10).toInt()
        var shown = 0
        var first: Long? = null
        val started = System.nanoTime()
        for (i in 0 until steps) {
            engine.onPcm(
                chunk,
                chunk.size,
                i * 100_000L,
            )
            // the player plays a little behind the newest decoded audio
            val position = i * 100L - PLAYBACK_BEHIND_MS
            if (CaptionTimeline.persianAt(
                    subtitles.current(),
                    position,
                ) != null
            ) {
                shown++
                if (first == null) first = position
            }
            val due = started + ((i + 1) * 100_000_000L / SPEED).toLong()
            val waitMs = (due - System.nanoTime()) / 1_000_000
            if (waitMs > 0) Thread.sleep(waitMs)
        }
        engine.close()
        val result = Result(
            shown.toDouble() / steps,
            first,
        )
        println(
            "replay $name (${if (marian != null) "marian" else "fake ${FAKE_MT_MS}ms"}): $result; ${engine.metrics.summary()}",
        )
        return result
    }

    @Test
    fun persianAppearsBeforeTinyasrCommitsAnything() {
        // jfk.wav: the first commit only comes at the end of the audio (finish), so before the
        // fix the Persian-only overlay stayed empty for the whole clip
        val result = replay("jfk.events.tsv")
        assertTrue(
            "no Persian line during jfk.wav: $result",
            result.firstPersianMs != null,
        )
        assertTrue(
            "Persian shown too late: $result",
            result.firstPersianMs!! < 6_000,
        )
        assertTrue(
            "Persian too rarely on screen: $result",
            result.coverage > 0.3,
        )
    }

    @Test
    fun persianIsOnScreenMostOfTheTimeDuringSpeech() {
        val result = replay("librivox-monte-cristo-45s.events.tsv")
        assertTrue(
            "Persian too rarely on screen: $result",
            result.coverage > 0.5,
        )
    }

    @Test
    fun persianIsShownWithSpeculativeTranslationOff() {
        // finals only: Persian comes late (tinyasr's commit lag) but it must come
        val result = replay(
            "librivox-monte-cristo-45s.events.tsv",
            LiveCaptionsConfig(speculativeTranslation = false),
        )
        assertTrue(
            "no Persian with speculative translation off: $result",
            result.coverage > 0.05,
        )
    }

    private companion object {
        const val SPEED = 1.5
        const val FAKE_MT_MS = 300L
        const val PLAYBACK_BEHIND_MS = 200L
    }
}
