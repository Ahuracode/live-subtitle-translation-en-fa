package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.TinyAsrEngine
import dev.anilbeesetti.nextplayer.core.livecaptions.text.SentenceStabilizer
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.CTranslate2Translator
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MarianTranslator
import java.io.Closeable
import java.io.File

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

/**
 * Sentence translation English → Persian. Implementations: [MarianTranslator] (ONNX Runtime, the
 * default and reference) and [CTranslate2Translator] (optional native build). Not called
 * concurrently: the engine runs every translation on its single translation thread.
 */
fun interface SentenceTranslator {
    fun translate(sentence: String): String

    /** Short name for latency logs, such as "marian-onnx/cpu". */
    val label: String get() = javaClass.simpleName
}

/** Which [SentenceTranslator] the app loads. */
enum class TranslatorBackend {
    /** Marian on ONNX Runtime's CPU execution provider (default; recommended for INT8 models). */
    MARIAN_ONNX_CPU,

    /** Marian on ONNX Runtime with the NNAPI execution provider; nodes it cannot run use the CPU. */
    MARIAN_ONNX_NNAPI,

    /**
     * CTranslate2 (C++ via JNI) on a model directory supplied by the user. Only in builds made
     * with -Plivecaptions.ct2=true; otherwise, or when the model cannot be loaded, Marian on the
     * CPU is used instead.
     */
    CTRANSLATE2,
}

/** Creates the engines from the downloaded models. Called on the threads that use them. */
interface EngineFactory {
    fun createRecognizer(): SpeechRecognizer
    fun createTranslator(): SentenceTranslator
}

/** Production engines on top of the JNI / ONNX Runtime wrappers. */
class NativeEngineFactory(
    private val models: ModelFiles,
    private val config: LiveCaptionsConfig,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : EngineFactory {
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

    override fun createTranslator(): SentenceTranslator {
        if (config.translatorBackend == TranslatorBackend.CTRANSLATE2) {
            try {
                return CTranslate2Translator.load(
                    File(config.ct2ModelDir),
                    threads = config.translationThreads,
                    beam = config.translationBeam,
                )
            } catch (t: Throwable) {
                log(
                    "CTranslate2 unavailable, using Marian on the CPU instead",
                    t,
                )
            }
        }
        return MarianTranslator.load(
            models.marianDir,
            threads = config.translationThreads,
            beam = config.translationBeam,
            useNnapi = config.translatorBackend == TranslatorBackend.MARIAN_ONNX_NNAPI,
            log = log,
        )
    }
}

/** Where the downloaded models live on disk. */
data class ModelFiles(val asrModel: File, val vadModel: File, val marianDir: File)

/** Tunables, defaulting to values chosen for mid-range phones (see docs/LIVE_CAPTIONS.md). */
data class LiveCaptionsConfig(
    val asrThreads: Int = 2,
    /** Beam width of tinyasr's full-context passes; 1 (greedy) is the cheapest. */
    val asrBeam: Int = 2,
    val lowCpu: Boolean = true,
    val translationThreads: Int = 2,
    val translationBeam: Int = 1,
    /** Which translator is loaded; see [TranslatorBackend]. */
    val translatorBackend: TranslatorBackend = TranslatorBackend.MARIAN_ONNX_CPU,
    /** CTranslate2 model directory (with source.spm / target.spm), for [TranslatorBackend.CTRANSLATE2]. */
    val ct2ModelDir: String = "",
    /** Audio kept for session restarts. */
    val ringSeconds: Int = 30,
    /** Audio re-fed to a restarted recognizer session so no word is cut at the boundary. */
    val overlapMs: Long = 1_500,
    /** At most this many sentences wait for translation; older ones are skipped. */
    val translationQueueCapacity: Int = 3,
    /** A sentence that ended this long before the newest audio is not worth translating anymore. */
    val translationStaleMs: Long = 12_000,
    /**
     * Audio that piled up while the models were loading is skipped when it is longer than this:
     * recognition starts [overlapMs] before the newest audio instead of seconds behind.
     */
    val maxStartBacklogMs: Long = 3_000,
    /** A pause longer than this closes a sentence (see [SentenceStabilizer]). */
    val sentenceMaxGapMs: Long = SentenceStabilizer.DEFAULT_MAX_GAP_MS,
    /** A sentence longer than this is split. */
    val sentenceMaxMs: Long = SentenceStabilizer.DEFAULT_MAX_SENTENCE_MS,
    /** A sentence with this many words is split. */
    val sentenceMaxWords: Int = SentenceStabilizer.DEFAULT_MAX_WORDS,
    /** A sentence with at least this many words closes at the next comma / semicolon / colon. */
    val sentenceClauseCommitWords: Int = SentenceStabilizer.DEFAULT_CLAUSE_COMMIT_WORDS,
    /**
     * Translate the committed words of the sentence still being spoken and show the result as a
     * Persian draft, replaced by the final translation (which reuses the draft when the sentence
     * did not change).
     */
    val speculativeTranslation: Boolean = true,
    /** A draft is translated only once it has this many committed words. */
    val speculativeMinWords: Int = 3,
    /** A draft is translated only after its words stayed unchanged this long (debounce). */
    val speculativeDebounceMs: Long = 250,
)
