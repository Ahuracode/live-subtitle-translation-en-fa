package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.TinyAsrEngine
import dev.anilbeesetti.nextplayer.core.livecaptions.lid.TinyLidEngine
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MarianTranslator
import java.io.Closeable

/** Streaming speech recognizer (tinyasr in the app; fakes in tests). */
interface SpeechRecognizer : Closeable {
    val chunkMs: Int
    fun prepareCurrentThread() {}
    fun newSession(languages: String?, startLanguage: String?): RecognizerSession
}

interface RecognizerSession : Closeable {
    fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent>
    fun finish(): List<AsrEvent>
    val language: String?
}

/** Spoken language identification (tinylid in the app). */
fun interface LanguageIdentifier {
    fun predict(audio: FloatArray, offset: Int, count: Int): Map<String, Float>
}

/** Sentence translation English → Persian (Marian in the app). */
fun interface SentenceTranslator {
    fun translate(sentence: String): String
}

/** Creates the engines from the downloaded models. Called on the threads that use them. */
interface EngineFactory {
    fun createRecognizer(): SpeechRecognizer
    fun createLanguageIdentifier(): LanguageIdentifier?
    fun createTranslator(): SentenceTranslator
}

/** Production engines on top of the JNI / ONNX Runtime wrappers. */
class NativeEngineFactory(private val models: ModelFiles, private val config: LiveCaptionsConfig) :
    EngineFactory {
    override fun createRecognizer(): SpeechRecognizer {
        val engine = TinyAsrEngine.load(
            models.asrModel,
            models.vadModel,
        )
        return object : SpeechRecognizer {
            override val chunkMs: Int = engine.chunkMs.takeIf { it > 0 } ?: 320
            override fun prepareCurrentThread() =
                engine.configureThreadsForCurrentThread(config.asrThreads)
            override fun newSession(languages: String?, startLanguage: String?): RecognizerSession {
                val s = engine.newSession(
                    languages,
                    startLanguage,
                    config.asrBeam,
                    config.lowCpu,
                )
                return object : RecognizerSession {
                    override fun push(pcm: FloatArray, offset: Int, count: Int) = s.push(
                        pcm,
                        offset,
                        count,
                    )
                    override fun finish() = s.finish()
                    override val language: String? get() = s.language
                    override fun close() = s.close()
                }
            }
            override fun close() = engine.close()
        }
    }

    override fun createLanguageIdentifier(): LanguageIdentifier? {
        val lid = TinyLidEngine.load(models.lidModel)
        return object : LanguageIdentifier, Closeable {
            override fun predict(audio: FloatArray, offset: Int, count: Int) = lid.predict(
                audio,
                offset,
                count,
            )
            override fun close() = lid.close()
        }
    }

    override fun createTranslator(): SentenceTranslator {
        val t = MarianTranslator.load(
            models.marianDir,
            config.translationThreads,
        )
        return object : SentenceTranslator, Closeable {
            override fun translate(sentence: String) = t.translate(
                sentence,
                beam = config.translationBeam,
            )
            override fun close() = t.close()
        }
    }
}

/** Where the downloaded models live on disk. */
data class ModelFiles(
    val asrModel: java.io.File,
    val vadModel: java.io.File,
    val lidModel: java.io.File,
    val marianDir: java.io.File,
)

/** Tunables, defaulting to values chosen for mid-range phones (see docs/LIVE_CAPTIONS.md). */
data class LiveCaptionsConfig(
    val asrThreads: Int = 2,
    /** Beam width of tinyasr's full-context passes; 1 (greedy) is the cheapest. */
    val asrBeam: Int = 2,
    val lowCpu: Boolean = true,
    val translationThreads: Int = 2,
    val translationBeam: Int = 1,
    /** Audio kept for language identification and session restarts. */
    val ringSeconds: Int = 30,
    /** Audio re-fed to a restarted recognizer session so no word is cut at the boundary. */
    val overlapMs: Long = 1_500,
    /** Language identification runs on at most this much speech. */
    val lidWindowMs: Long = 8_000,
    /** At most this many sentences wait for translation; older ones are skipped. */
    val translationQueueCapacity: Int = 3,
    /** A sentence that ended this long before the newest audio is not worth translating anymore. */
    val translationStaleMs: Long = 12_000,
    /**
     * Audio that piled up while the models were loading is skipped when it is longer than this:
     * recognition starts [overlapMs] before the newest audio instead of seconds behind.
     */
    val maxStartBacklogMs: Long = 3_000,
    /** Speech judged to be in an unsupported language for this long pauses recognition. */
    val unsupportedPauseMs: Long = 15_000,
    /** While paused for an unsupported language, the language is checked again this often. */
    val unsupportedRecheckMs: Long = 5_000,
)
