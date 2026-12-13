package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrBackend
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEngineChoice
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.DeviceProfile
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.SherpaAsrEngine
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.TinyAsrEngine
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.TinyAsrNative
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.VoxNexusMnn
import dev.anilbeesetti.nextplayer.core.livecaptions.text.SentenceStabilizer
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.CTranslate2Translator
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MarianTranslator
import java.io.Closeable
import java.io.File

/** Streaming speech recognizer (sherpa-onnx Zipformer or tinyasr in the app; fakes in tests). */
interface SpeechRecognizer : Closeable {
    val chunkMs: Int

    /** For the log: which engine, with how many threads and why it was chosen. */
    val label: String get() = "tinyasr"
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

/**
 * The chosen translator cannot run because its model is not on the device (ML Kit's English →
 * Persian model not downloaded, Google unreachable): captions say so (TranslatorStatus.NotReady)
 * and no other translator is used in its place.
 */
open class TranslatorUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/** Which [SentenceTranslator] the app loads. */
enum class TranslatorBackend {
    /**
     * Google ML Kit on-device translation (default). Its model comes from Google; when it is
     * missing captions show that, there is no silent switch to another translator.
     */
    MLKIT,

    /** Developer option: Marian on ONNX Runtime's CPU (its models are not downloaded; import them). */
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

    /**
     * Called on the translation thread before [createTranslator]: may move it (and so the ONNX
     * Runtime threads it creates) to the little cores. Returns a note for the log, or null.
     */
    fun prepareTranslationThread(): String? = null
}

/** Production engines on top of the JNI / ONNX Runtime wrappers. */
class NativeEngineFactory(
    private val models: ModelFiles,
    private val config: LiveCaptionsConfig,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    /** Creates the ML Kit translator (Android only; null in host tests). */
    private val mlKit: (() -> SentenceTranslator)? = null,
) : EngineFactory {
    private val profile by lazy { DeviceProfile.read() }

    /** The recognizer actually loaded, once [createRecognizer] ran (for the translator's cores). */
    @Volatile
    var loadedBackend: AsrBackend? = null
        private set

    override fun createRecognizer(): SpeechRecognizer {
        val sherpaDir = models.sherpaDir
        val voxDir = models.voxNexusDir
        val wantsFast = config.asrBackend != AsrBackend.TINYASR
        val voxModels = voxDir != null && VoxNexusMnn.isComplete(voxDir)
        val zipModels = sherpaDir != null && SherpaAsrEngine.isComplete(sherpaDir)
        val available = AsrEngineChoice.Availability(
            voxNexus = wantsFast && voxModels && NativeLibraries.loadVoxMnn(),
            zipformer = wantsFast && zipModels && NativeLibraries.loadSherpa(),
        )
        if (wantsFast && !available.voxNexus) {
            log(
                "VoxNexus recognizer unavailable (${
                    if (!voxModels) "model not downloaded" else "native library: ${NativeLibraries.voxError?.message}"
                })",
                null,
            )
        }
        if (wantsFast && !available.zipformer) {
            log(
                "Zipformer-20M recognizer unavailable (${
                    if (!zipModels) "models missing" else "native library: ${NativeLibraries.sherpaError?.message}"
                })",
                null,
            )
        }
        var choice = AsrEngineChoice.choose(
            config.asrBackend,
            profile,
            available,
            config.asrThreads,
        )
        if (choice.backend == AsrBackend.VOXNEXUS_MNN && voxDir != null) {
            try {
                return createTransducer(choice) { n -> VoxNexusMnn.load(voxDir, n, tuning(), sherpaDir) }
            } catch (t: Throwable) {
                log("VoxNexus recognizer failed to load, trying the next one", t)
                choice = if (available.zipformer) {
                    AsrEngineChoice.Choice(
                        AsrBackend.SHERPA_ZIPFORMER,
                        AsrEngineChoice.sherpaThreads(profile),
                        "VoxNexus failed to load",
                    )
                } else {
                    choice.copy(backend = AsrBackend.TINYASR, reason = "VoxNexus failed to load")
                }
            }
        }
        if (choice.backend == AsrBackend.SHERPA_ZIPFORMER && sherpaDir != null) {
            try {
                return createTransducer(choice) { n -> SherpaAsrEngine.load(sherpaDir, n, tuning()) }
            } catch (t: Throwable) {
                log("Zipformer recognizer failed to load, using tinyasr instead", t)
                choice = choice.copy(reason = "Zipformer failed to load")
            }
        }
        return createTinyAsr(choice.reason)
    }

    private fun tuning() = SherpaAsrEngine.Tuning(
        endpointSilenceSec = config.sherpaEndpointSilenceMs / 1000f,
        softMaxUtteranceSec = config.sherpaSoftMaxUtteranceMs / 1000f,
        maxUtteranceSec = config.sherpaMaxUtteranceMs / 1000f,
    )

    private fun pinToBigCores(): Int = runCatching {
        if (NativeLibraries.loadAsr()) TinyAsrNative.nativePinToBigCores() else 0
    }.getOrDefault(0)

    private fun createTransducer(
        choice: AsrEngineChoice.Choice,
        load: (threads: Int) -> SherpaAsrEngine,
    ): SpeechRecognizer {
        // the runtimes' worker threads inherit this thread's affinity: pin before loading
        val big = pinToBigCores()
        val backend = choice.backend
        var threads = config.asrThreadsOverride.takeIf { it > 0 }
            ?: AsrEngineChoice.benchmarkedThreads[backend] ?: choice.threads
        var note = ""
        val candidates = AsrEngineChoice.benchmarkCandidates(backend, profile)
        if (config.asrThreadsOverride <= 0 && config.asrBackend == AsrBackend.AUTO &&
            AsrEngineChoice.benchmarkedThreads[backend] == null && candidates.isNotEmpty()
        ) {
            val rtf = candidates.associateWith { n -> load(n).use { benchmarkRtf(it) } }
            threads = rtf.minByOrNull { it.value }!!.key
            AsrEngineChoice.benchmarkedThreads[backend] = threads
            note = ", benchmark rtf " + rtf.entries.joinToString(" ") {
                "${it.key}t=" + String.format(java.util.Locale.ROOT, "%.3f", it.value)
            }
        }
        val engine = load(threads)
        loadedBackend = backend
        val name = if (backend == AsrBackend.VOXNEXUS_MNN) {
            "voxnexus-asr-en-24M mnn-w8"
        } else {
            "sherpa-zipformer-en-20M int8"
        }
        val label = "$name, $threads thread(s), pinned to $big big core(s), " +
            "punctuation ${if (engine.hasPunctuation) "model" else "simple"}, ${choice.reason}$note"
        return object : SpeechRecognizer {
            override val chunkMs: Int = 320
            override val label: String = label
            override fun newSession(languages: String?, startLanguage: String?): RecognizerSession {
                val s = engine.newSession()
                return object : RecognizerSession {
                    override fun push(pcm: FloatArray, offset: Int, count: Int) = s.push(pcm, offset, count)
                    override fun finish() = s.finish()
                    override val language: String? get() = "en"
                    override fun close() = s.close()
                }
            }
            override fun close() = engine.close()
        }
    }

    /** Decoding time / audio time on 2.56 s of quiet noise (the first-run thread benchmark). */
    private fun benchmarkRtf(engine: SherpaAsrEngine): Double {
        val rnd = java.util.Random(7)
        val pcm = FloatArray(40_960) { (rnd.nextGaussian() * 0.01).toFloat() }
        engine.newSession().use { s ->
            val started = System.nanoTime()
            var i = 0
            while (i < pcm.size) {
                s.push(pcm, i, 5_120)
                i += 5_120
            }
            return (System.nanoTime() - started) / 1e9 / 2.56
        }
    }

    private fun createTinyAsr(reason: String): SpeechRecognizer {
        val engine = TinyAsrEngine.load(
            models.asrModel,
            models.vadModel,
        )
        loadedBackend = AsrBackend.TINYASR
        return object : SpeechRecognizer {
            override val chunkMs: Int = engine.chunkMs.takeIf { it > 0 } ?: 320
            override val label: String = "tinyasr en-fa, up to ${config.asrThreads} thread(s), $reason"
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

    override fun prepareTranslationThread(): String? {
        val backend = loadedBackend ?: return null
        if (!config.translatorOnLittleCores ||
            !AsrEngineChoice.translatorOnLittleCores(backend, profile)
        ) {
            return null
        }
        val n = runCatching {
            if (NativeLibraries.loadAsr()) TinyAsrNative.nativePinToLittleCores() else 0
        }.getOrDefault(0)
        return if (n > 0) "translator pinned to $n little cores ($profile)" else null
    }

    override fun createTranslator(): SentenceTranslator {
        if (config.translatorBackend == TranslatorBackend.MLKIT) {
            // no fallback: a missing ML Kit model is reported as such (translator status)
            val create = mlKit
                ?: throw TranslatorUnavailableException("ML Kit translation is not available in this build")
            return create()
        }
        if (config.translatorBackend == TranslatorBackend.CTRANSLATE2) {
            // no silent fallback: the translator status shows why CTranslate2 is not running
            return try {
                CTranslate2Translator.load(
                    File(config.ct2ModelDir),
                    threads = config.translationThreads,
                    beam = config.translationBeam,
                )
            } catch (t: Throwable) {
                log("CTranslate2 unavailable", t)
                throw IllegalStateException("CTranslate2 unavailable: ${t.message}", t)
            }
        }
        fun marian(nnapi: Boolean) = MarianTranslator.load(
            models.marianDir,
            threads = config.translationThreads,
            beam = config.translationBeam,
            useNnapi = nnapi,
            allowSpinning = config.translationSpinning,
            log = log,
        )
        if (config.translatorBackend != TranslatorBackend.MARIAN_ONNX_NNAPI) return marian(false)
        val nnapi = marian(true)
        // nothing could use NNAPI: it is a CPU translator already
        if (!nnapi.executionProvider.contains("nnapi")) return nnapi
        return CpuFallbackTranslator(
            nnapi,
            { marian(false) },
            log,
        )
    }
}

/**
 * Runs [primary] (Marian with NNAPI) and, the first time a translation throws (vendor NNAPI
 * drivers often fail at run time on dynamic shapes or INT8 ops, not when the session is
 * created), closes it and continues on [loadFallback] (Marian on the CPU) for good, retrying the
 * sentence that failed. Without this every sentence would fail and the Persian-only overlay would
 * stay empty.
 */
class CpuFallbackTranslator(
    primary: SentenceTranslator,
    private val loadFallback: () -> SentenceTranslator,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : SentenceTranslator,
    Closeable {
    private var current: SentenceTranslator = primary
    private var fellBack = false

    override val label: String
        get() = if (fellBack) "${current.label} (nnapi failed)" else current.label

    override fun translate(sentence: String): String = try {
        current.translate(sentence)
    } catch (t: Throwable) {
        if (fellBack) throw t
        log(
            "translation failed with NNAPI, continuing on the CPU",
            t,
        )
        fellBack = true
        (current as? Closeable)?.let { runCatching { it.close() } }
        current = loadFallback()
        current.translate(sentence)
    }

    override fun close() {
        (current as? Closeable)?.close()
    }
}

/** Where the downloaded models live on disk. */
data class ModelFiles(
    val asrModel: File,
    val vadModel: File,
    val marianDir: File,
    /** sherpa-onnx Zipformer model directory (with punct/), or null: tinyasr only. */
    val sherpaDir: File? = null,
    /** VoxNexus-ASR-en-24M MNN model directory, or null. */
    val voxNexusDir: File? = null,
)

/** Tunables, defaulting to values chosen for mid-range phones (see docs/LIVE_CAPTIONS.md). */
data class LiveCaptionsConfig(
    /** Which recognizer; [AsrBackend.AUTO] chooses (see [AsrEngineChoice]). tinyasr is the fallback. */
    val asrBackend: AsrBackend = AsrBackend.AUTO,
    /** Zipformer: trailing silence that ends an utterance. */
    val sherpaEndpointSilenceMs: Long = 800,
    /** Zipformer: an utterance longer than this ends at the next short pause. */
    val sherpaSoftMaxUtteranceMs: Long = 5_000,
    /** Zipformer: hard cap on an utterance. */
    val sherpaMaxUtteranceMs: Long = 8_000,
    /** tinyasr threads (capped by the big cores). */
    val asrThreads: Int = 2,
    /** Threads of the Zipformer / VoxNexus recognizer; 0: chosen automatically. */
    val asrThreadsOverride: Int = 0,
    /** Beam width of tinyasr's full-context passes; 1 (greedy) is the cheapest. */
    val asrBeam: Int = 2,
    val lowCpu: Boolean = true,
    val translationThreads: Int = 2,
    val translationBeam: Int = 1,
    /**
     * ONNX Runtime's busy-waiting worker threads (its default is on). Off: the spinning workers
     * kept the phone's big cores at 100% between operators and slowed the speech recognizer
     * running beside them (measured in RealTimeFactorBenchmark).
     */
    val translationSpinning: Boolean = false,
    /** Which translator is loaded; see [TranslatorBackend]. */
    val translatorBackend: TranslatorBackend = TranslatorBackend.MLKIT,
    /** CTranslate2 model directory (with source.spm / target.spm), for [TranslatorBackend.CTRANSLATE2]. */
    val ct2ModelDir: String = "",
    /** Audio kept for session restarts. */
    val ringSeconds: Int = 30,
    /** Audio re-fed to a restarted recognizer session so no word is cut at the boundary. */
    val overlapMs: Long = 1_500,
    /** Provisional draft segments (see PartialSentenceSegmenter): words, window and pause. */
    val segmentMinWords: Int = 8,
    val segmentTargetWords: Int = 12,
    val segmentMaxWords: Int = 14,
    val segmentWindowMs: Long = 4_500,
    val segmentPauseMs: Long = 500,

    /** At most this many draft segments wait for translation (the oldest is dropped, counted). */
    val draftQueueCapacity: Int = 4,

    /** At most this many sentences wait for translation; older ones are skipped. */
    val translationQueueCapacity: Int = 3,
    /**
     * A sentence that ended this long before the newest audio is not worth translating anymore.
     * Was 12 s: tinyasr commits words 5-15 s after they were spoken (measured with the en-fa model),
     * so on a slower phone most finals were stale before they reached the translator. A stale
     * final still shows its draft translation.
     */
    val translationStaleMs: Long = 20_000,
    /**
     * Audio that piled up while the models were loading is skipped when it is longer than this:
     * recognition starts [overlapMs] before the newest audio instead of seconds behind.
     */
    val maxStartBacklogMs: Long = 3_000,
    /**
     * The recognizer may lag at most this far behind the newest audio. A phone that recognizes
     * slower than real time otherwise fell further behind with every sentence until the 30 s
     * ring overflowed, and then restarted at the oldest audio still kept: captions stayed ~30 s
     * late for good (shown long after the speech, finals dropped as stale). Beyond this lag the
     * recognizer finishes its sentence and continues [overlapMs] before the newest audio.
     */
    val maxRecognitionLagMs: Long = 6_000,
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
    /**
     * ... or once its first untranslated version waited this long, even if its words keep
     * changing (continuous speech), so the debounce can never starve the drafts.
     */
    val speculativeMaxWaitMs: Long = 700,
    /**
     * A recognizer that produced partial words but no committed (final) word for this long is
     * made to finish its session and start again just before the newest audio, so a final comes
     * at least this often. tinyasr on a Galaxy A31 went 35 s without a final, then committed 11
     * sentences at once, all too late to show.
     */
    val maxUncommittedMs: Long = 7_000,
    /**
     * No speculative (draft) translation while the recognizer is this far behind the newest
     * audio, or while finals wait for the translator: they would delay the finals further.
     */
    val speculativePauseLagMs: Long = 2_000,
    /**
     * When several finals arrive at once after the recognizer fell behind, translate the newest
     * one even when it is older than [translationStaleMs] (it is still shown for a moment and is
     * the closest to what is being said); the older ones of the burst are skipped.
     */
    val translateNewestOfBurst: Boolean = true,
    /** Move the translator to the little cores where that helps the recognizer (see [AsrEngineChoice]). */
    val translatorOnLittleCores: Boolean = true,
    /** How often the per-stage counters ([PipelineStats]) are logged while audio flows. */
    val statsIntervalMs: Long = 10_000,
)
