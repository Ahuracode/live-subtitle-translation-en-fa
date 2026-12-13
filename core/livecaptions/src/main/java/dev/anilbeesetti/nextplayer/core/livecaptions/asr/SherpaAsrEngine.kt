package dev.anilbeesetti.nextplayer.core.livecaptions.asr

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlinePunctuation
import com.k2fsa.sherpa.onnx.OnlinePunctuationConfig
import com.k2fsa.sherpa.onnx.OnlinePunctuationModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import dev.anilbeesetti.nextplayer.core.livecaptions.NativeLibraries
import java.io.Closeable
import java.io.File

/**
 * English streaming recognizer on sherpa-onnx: the k2-fsa streaming Zipformer transducer
 * (sherpa-onnx-streaming-zipformer-en-20M-2023-02-17, int8) with greedy search, plus the k2-fsa
 * online punctuation model (CNN-BiLSTM, int8) that restores case and punctuation of every
 * utterance, so the sentence splitter and the translator get "Ask not what your country can do
 * for you." instead of "ASK NOT WHAT YOUR COUNTRY CAN DO FOR YOU".
 *
 * Several times cheaper than tinyasr (see docs/LIVE_CAPTIONS_ASR.md): a streaming transducer
 * decodes each 320 ms chunk once and never re-decodes, and greedy transducer output only grows,
 * so every word but the last of a partial is final already.
 *
 * Not thread-safe: create, use and close sessions on the recognition thread.
 */
class SherpaAsrEngine internal constructor(
    private val recognizer: Transducer,
    private val punctuation: OnlinePunctuation?,
    val threads: Int,
    private val tuning: Tuning,
) : Closeable {

    /**
     * The streaming transducer runtime under the engine: sherpa-onnx (ONNX Runtime) for the
     * k2-fsa Zipformer, or VoxNexus-sherpa-mnn (MNN) for VoxNexus-ASR-en-24M ([MnnTransducer]).
     * Both are sherpa's OnlineRecognizer; this is the part of it the engine uses.
     */
    interface Transducer {
        /** Silence fed at a stream's start before it hears speech (model specific). */
        val warmupSec: Double

        /** Zeros fed before finishing, so the encoder's right context sees the last word. */
        val tailPaddingSec: Double

        /** The model writes case and punctuation itself (no punctuation model, no lower-casing). */
        val casedOutput: Boolean get() = false

        /**
         * Trailing words of a partial that may still change: 1 with greedy search (its output only
         * grows), more with beam search, which may revise the last words.
         */
        val unstableTailWords: Int get() = 1

        fun createStream(): Long
        fun accept(stream: Long, samples: FloatArray)
        fun decodeReady(stream: Long)
        fun isEndpoint(stream: Long): Boolean
        fun reset(stream: Long)
        fun inputFinished(stream: Long)

        /** Tokens (with sherpa's word-start marks) and their times in s since the last reset. */
        fun result(stream: Long): Pair<Array<String>, FloatArray>
        fun releaseStream(stream: Long)
        fun release()
    }

    /** sherpa-onnx's Kotlin API as a [Transducer]. */
    private class OnnxTransducer(private val r: OnlineRecognizer) : Transducer {
        private val streams = HashMap<Long, OnlineStream>()
        private var next = 1L
        override val warmupSec = 1.28 // measured: the first ~1 s of a stream is not heard
        override val tailPaddingSec = 0.64
        override fun createStream(): Long = next++.also { streams[it] = r.createStream() }
        override fun accept(stream: Long, samples: FloatArray) =
            streams.getValue(stream).acceptWaveform(samples, SAMPLE_RATE)
        override fun decodeReady(stream: Long) {
            val s = streams.getValue(stream)
            while (r.isReady(s)) r.decode(s)
        }
        override fun isEndpoint(stream: Long) = r.isEndpoint(streams.getValue(stream))
        override fun reset(stream: Long) = r.reset(streams.getValue(stream))
        override fun inputFinished(stream: Long) = streams.getValue(stream).inputFinished()
        override fun result(stream: Long): Pair<Array<String>, FloatArray> {
            val res = r.getResult(streams.getValue(stream))
            return res.tokens to res.timestamps
        }
        override fun releaseStream(stream: Long) {
            streams.remove(stream)?.release()
        }
        override fun release() {
            streams.values.forEach { it.release() }
            streams.clear()
            r.release()
        }
    }

    /** Utterance limits; see [LiveCaptionsConfig] for the values the app uses. */
    data class Tuning(
        /** Trailing silence after the last word that ends an utterance (sherpa rule 2). */
        val endpointSilenceSec: Float = 0.8f,
        /**
         * An utterance longer than this ends at the next short pause ([softPauseSec]) instead of
         * waiting for [endpointSilenceSec]: continuous speech still gets finals every few seconds.
         */
        val softMaxUtteranceSec: Float = 5f,
        val softPauseSec: Float = 0.32f,
        /** Hard cap (sherpa rule 3): an utterance never runs longer than this. */
        val maxUtteranceSec: Float = 8f,
    )

    /** Whether case and punctuation come from the punctuation model (else simple rules). */
    val hasPunctuation: Boolean get() = punctuation != null

    fun newSession(): Session {
        check(!closed) { "recognizer released" }
        return Session()
    }

    @Volatile private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        recognizer.release()
        punctuation?.release()
    }

    /** Case and punctuation for [words] (lowercase words in, same count out), or null. */
    internal fun punctuate(words: List<String>): List<String>? {
        val p = punctuation ?: return null
        if (words.isEmpty()) return words
        val out = runCatching { p.addPunctuation(words.joinToString(" ")) }.getOrNull()
            ?: return null
        val split = out.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        // the model only adds marks and changes case; anything else and the timings would not
        // match the words anymore
        if (split.size != words.size) return null
        for (i in words.indices) {
            if (split[i].trimEnd(*PUNCTUATION).lowercase() != words[i].lowercase()) return null
        }
        return split
    }

    inner class Session internal constructor() : Closeable {
        private var stream: Long? = recognizer.createStream()
        private val warmupSec = recognizer.warmupSec
        private val warmupSamples = (warmupSec * SAMPLE_RATE).toInt()

        /** Samples given to the stream, including the warm-up. */
        private var fed = 0L

        /** Stream time (s) where the current utterance's timestamps start. */
        private var segmentStartSec = 0.0
        private var lastText = ""
        private var lastPunctuatedKey = ""
        private var lastPunctuated: List<String>? = null

        init {
            // The model hears nothing in roughly the first second of a stream (measured: the
            // first words of every clip were lost without this): warm it up on silence.
            if (warmupSamples > 0) {
                recognizer.accept(stream!!, FloatArray(warmupSamples))
                fed += warmupSamples
                decodeReady()
                recognizer.reset(stream!!)
                segmentStartSec = segmentStartAfterReset()
            }
        }

        fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
            val s = stream ?: return emptyList()
            if (count <= 0) return emptyList()
            recognizer.accept(
                s,
                if (offset == 0 && count == pcm.size) pcm else pcm.copyOfRange(offset, offset + count),
            )
            fed += count
            decodeReady()
            return collect(final = false)
        }

        /** Flushes the stream (pads the model's right context) and commits the last words. */
        fun finish(): List<AsrEvent> {
            val s = stream ?: return emptyList()
            val tail = (recognizer.tailPaddingSec * SAMPLE_RATE).toInt()
            recognizer.accept(s, FloatArray(tail))
            fed += tail
            recognizer.inputFinished(s)
            decodeReady()
            return collect(final = true)
        }

        private fun decodeReady() {
            val s = stream ?: return
            recognizer.decodeReady(s)
        }

        private fun fedSec() = fed.toDouble() / SAMPLE_RATE

        /**
         * sherpa restarts the timestamps of an utterance at the frames the encoder processed
         * when it was reset, which trail the samples given by about one model chunk.
         */
        private fun segmentStartAfterReset() = (fedSec() - MODEL_CHUNK_SEC).coerceAtLeast(0.0)

        private fun collect(final: Boolean): List<AsrEvent> {
            val s = stream ?: return emptyList()
            val (tokens, times) = recognizer.result(s)
            val words = words(tokens, times)
            val segmentSec = fedSec() - segmentStartSec
            val trailing = if (words.isEmpty()) segmentSec else fedSec() - words.last().end - warmupSec
            val endpoint = recognizer.isEndpoint(s)
            val soft = words.size >= MIN_SOFT_WORDS && segmentSec > tuning.softMaxUtteranceSec &&
                trailing >= tuning.softPauseSec
            if (final || endpoint || soft) {
                val events = if (words.isEmpty()) {
                    emptyList()
                } else {
                    listOf<AsrEvent>(AsrEvent.Commit(cased(words)))
                }
                if (!final) {
                    recognizer.reset(s)
                    segmentStartSec = segmentStartAfterReset()
                }
                lastText = ""
                return events + AsrEvent.Partial(emptyList(), emptyList())
            }
            val text = tokens.joinToString("")
            if (text == lastText) return emptyList()
            lastText = text
            // greedy transducer output only grows: all but the last word are final already; the
            // last one may still be extended ("FELL" -> "FELLOW"). Beam search may revise more.
            val unstable = recognizer.unstableTailWords.coerceAtLeast(1)
            val open = words.dropLast(unstable)
            val tail = words.takeLast(unstable)
            val all = cased(open + tail)
            return listOf(
                AsrEvent.Partial(
                    all.take(open.size),
                    all.drop(open.size),
                ),
            )
        }

        /** Words of an utterance, timed in seconds since the start of the session's audio. */
        private fun words(tokens: Array<String>, times: FloatArray): List<AsrWord> {
            if (tokens.isEmpty()) return emptyList()
            val out = ArrayList<AsrWord>()
            var text = StringBuilder()
            var start = 0.0
            var last = 0.0
            fun flush(nextStart: Double?) {
                if (text.isEmpty()) return
                val end = minOf(
                    last + TOKEN_SEC,
                    nextStart ?: Double.MAX_VALUE,
                )
                out += AsrWord(
                    if (recognizer.casedOutput) text.toString() else text.toString().lowercase(),
                    start,
                    maxOf(end, start),
                )
                text = StringBuilder()
            }
            for (i in tokens.indices) {
                val token = tokens[i]
                val t = segmentStartSec - warmupSec +
                    (times.getOrNull(i)?.toDouble() ?: (fedSec() - segmentStartSec))
                val begins = token.startsWith(" ") || token.startsWith(WORD_START)
                val piece = token.trimStart(' ', WORD_START)
                if (begins) {
                    flush(t)
                    start = t
                } else if (text.isEmpty()) {
                    start = t
                }
                text.append(piece)
                last = t
            }
            flush(null)
            return out.filter { it.text.isNotBlank() }
                .map { it.copy(start = it.start.coerceAtLeast(0.0), end = it.end.coerceAtLeast(0.0)) }
        }

        /** Restores case and punctuation; plain lowercase with a capital "I" without the model. */
        private fun cased(words: List<AsrWord>): List<AsrWord> {
            if (words.isEmpty() || recognizer.casedOutput) return words
            val plain = words.map { it.text }
            val key = plain.joinToString(" ")
            val punctuated = if (key == lastPunctuatedKey) {
                lastPunctuated
            } else {
                punctuate(plain).also {
                    lastPunctuatedKey = key
                    lastPunctuated = it
                }
            }
            return words.mapIndexed { i, w ->
                w.copy(text = punctuated?.getOrNull(i) ?: simpleCase(w.text))
            }
        }

        override fun close() {
            stream?.let { recognizer.releaseStream(it) }
            stream = null
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val MODEL_CHUNK_SEC = 0.32
        private const val TOKEN_SEC = 0.24
        private const val MIN_SOFT_WORDS = 3
        private const val WORD_START = '\u2581'
        private val WHITESPACE = Regex("\\s+")
        private val PUNCTUATION = charArrayOf('.', ',', '?', '!', ';', ':')

        /** Files of the model directory, relative to it (see ModelCatalog.SHERPA_FILES). */
        const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
        const val DECODER = "decoder-epoch-99-avg-1.int8.onnx"
        const val JOINER = "joiner-epoch-99-avg-1.int8.onnx"
        const val TOKENS = "tokens.txt"
        const val PUNCT_MODEL = "punct/model.int8.onnx"
        const val PUNCT_VOCAB = "punct/bpe.vocab"

        fun simpleCase(word: String): String = when (word) {
            "i" -> "I"
            "i'm" -> "I'm"
            "i'll" -> "I'll"
            "i've" -> "I've"
            "i'd" -> "I'd"
            else -> word
        }

        /** Whether [dir] has every file of the recognizer (punctuation is optional). */
        fun isComplete(dir: File): Boolean =
            listOf(ENCODER, DECODER, JOINER, TOKENS).all { File(dir, it).isFile }

        /**
         * Loads the models, or throws with the reason (missing native library, bad file...).
         * ONNX Runtime creates its worker threads here, and they keep the CPU affinity of the
         * calling thread: pin the recognition thread before calling this.
         */
        fun load(dir: File, threads: Int, tuning: Tuning = Tuning()): SherpaAsrEngine {
            check(NativeLibraries.loadSherpa()) { "sherpa-onnx native library unavailable" }
            check(isComplete(dir)) { "sherpa-onnx model files missing in $dir" }
            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = SAMPLE_RATE,
                    featureDim = 80,
                ),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = File(dir, ENCODER).absolutePath,
                        decoder = File(dir, DECODER).absolutePath,
                        joiner = File(dir, JOINER).absolutePath,
                    ),
                    tokens = File(dir, TOKENS).absolutePath,
                    numThreads = threads.coerceAtLeast(1),
                    provider = "cpu",
                    modelType = "zipformer",
                ),
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 2.4f, 0f),
                    rule2 = EndpointRule(true, tuning.endpointSilenceSec, 0f),
                    rule3 = EndpointRule(false, 0f, tuning.maxUtteranceSec),
                ),
                enableEndpoint = true,
                decodingMethod = "greedy_search",
            )
            val recognizer = OnnxTransducer(OnlineRecognizer(config))
            return SherpaAsrEngine(
                recognizer,
                loadPunctuation(dir),
                threads,
                tuning,
            )
        }

        /**
         * The k2-fsa online punctuation model (ONNX, needs sherpa-onnx's library) from
         * [dir]/punct/, or null: then words get plain lower case with a capital "I".
         */
        fun loadPunctuation(dir: File): OnlinePunctuation? {
            if (!NativeLibraries.loadSherpa()) return null
            return if (File(dir, PUNCT_MODEL).isFile && File(dir, PUNCT_VOCAB).isFile) {
                runCatching {
                    OnlinePunctuation(
                        OnlinePunctuationConfig(
                            OnlinePunctuationModelConfig(
                                cnnBilstm = File(dir, PUNCT_MODEL).absolutePath,
                                bpeVocab = File(dir, PUNCT_VOCAB).absolutePath,
                                numThreads = 1,
                            ),
                        ),
                    )
                }.getOrNull()
            } else {
                null
            }
        }
    }
}
