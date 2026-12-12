package dev.anilbeesetti.nextplayer.core.livecaptions.translate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import dev.anilbeesetti.nextplayer.core.livecaptions.SentenceTranslator
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * English → Persian translation with omid1989ahmadi/marian-en-fa (onnx-int8, MIT) on ONNX Runtime.
 *
 * The export has three graphs: the encoder, a decoder for the first step (which also returns the
 * cross-attention keys/values) and a decoder that takes the self-attention KV cache. Decoding is
 * greedy (beam = 1, the cheapest) or a small beam search; both reuse the KV cache, so every step
 * after the first feeds one token.
 *
 * The graphs run on ONNX Runtime's CPU execution provider by default (recommended for these INT8
 * graphs), or with the NNAPI execution provider when asked for; a graph NNAPI cannot load falls
 * back to the CPU (see [executionProvider]).
 *
 * Not thread-safe: run every call on the single translation thread. Loaded once, kept while live
 * captions are on, closed when they are turned off.
 */
class MarianTranslator private constructor(
    private val env: OrtEnvironment,
    private val encoder: OrtSession,
    private val decoder: OrtSession,
    private val decoderWithPast: OrtSession,
    val tokenizer: MarianTokenizer,
    private val defaultBeam: Int,
    /** "cpu", "nnapi", or "nnapi+cpu" when only some graphs could use NNAPI. */
    val executionProvider: String,
) : SentenceTranslator,
    Closeable {

    override val label: String get() = "marian-onnx/$executionProvider"

    /** Translates one sentence with the beam width given at load time. */
    override fun translate(sentence: String): String = translate(
        sentence,
        beam = defaultBeam,
    )

    private val layers: Int = decoderWithPast.inputNames.count { it.endsWith(".decoder.key") }
    private val decoderPresentNames = decoder.outputNames.filter { it.startsWith("present.") }

    /** Translates one sentence. [beam] 1: greedy. */
    fun translate(text: String, beam: Int, maxNewTokens: Int? = null): String {
        val src = tokenizer.encode(text)
        val limit = maxNewTokens ?: minOf(
            MarianTokenizer.MAX_LENGTH,
            src.size * 2 + 10,
        )
        val ids = if (beam <= 1) {
            greedy(
                src,
                limit,
            )
        } else {
            beamSearch(
                src,
                beam,
                limit,
            )
        }
        return tokenizer.decode(ids)
    }

    private fun greedy(src: IntArray, limit: Int): IntArray {
        val out = ArrayList<Int>()
        val mask = longTensor(
            LongArray(src.size) { 1 },
            1,
            src.size,
        )
        // every native tensor and result is closed on every path, including errors
        val owned = ArrayList<AutoCloseable>().apply { add(mask) }
        try {
            val inputIds = longTensor(
                LongArray(src.size) { src[it].toLong() },
                1,
                src.size,
            )
            owned += inputIds
            val enc = encoder.run(
                mapOf(
                    "input_ids" to inputIds,
                    "attention_mask" to mask,
                ),
            )
            owned += enc
            val hidden = enc.get(0) as OnnxTensor
            val first = longTensor(
                longArrayOf(START_ID),
                1,
                1,
            ).use { start ->
                decoder.run(
                    mapOf(
                        "encoder_attention_mask" to mask,
                        "input_ids" to start,
                        "encoder_hidden_states" to hidden,
                    ),
                )
            }
            // the first result owns the cross-attention cache: kept until the end
            owned += first
            val encoderPast = HashMap<String, OnnxTensor>()
            var decoderPast = HashMap<String, OnnxTensor>()
            for (name in decoderPresentNames) {
                val t = first.get(name).get() as OnnxTensor
                val pastName = name.replace(
                    "present.",
                    "past_key_values.",
                )
                if (name.contains(".encoder.")) {
                    encoderPast[pastName] = t
                } else {
                    decoderPast[pastName] =
                        t
                }
            }
            var logits = lastLogits(first.get(0) as OnnxTensor)
            var previousStep: OrtSession.Result? = null
            try {
                repeat(limit) {
                    val next = argmaxAllowed(logits)
                    if (next == MarianTokenizer.EOS_ID ||
                        isDegenerate(
                            out,
                            next,
                        )
                    ) {
                        return out.toIntArray()
                    }
                    out += next
                    val inputs = HashMap<String, OnnxTensor>()
                    inputs["encoder_attention_mask"] = mask
                    inputs.putAll(encoderPast)
                    inputs.putAll(decoderPast)
                    val r = longTensor(
                        longArrayOf(next.toLong()),
                        1,
                        1,
                    ).use { ids ->
                        inputs["input_ids"] = ids
                        decoderWithPast.run(inputs)
                    }
                    // the self-attention cache of the previous step is not needed anymore
                    previousStep?.close()
                    previousStep = r
                    val newPast = HashMap<String, OnnxTensor>()
                    for (name in decoderWithPast.outputNames) {
                        if (!name.startsWith("present.")) continue
                        newPast[
                            name.replace(
                                "present.",
                                "past_key_values.",
                            ),
                        ] =
                            r.get(name).get() as OnnxTensor
                    }
                    decoderPast = newPast
                    logits = lastLogits(r.get(0) as OnnxTensor)
                }
            } finally {
                previousStep?.close()
            }
        } finally {
            owned.asReversed().forEach { runCatching { it.close() } }
        }
        return out.toIntArray()
    }

    /** Beam search over the KV cache, with length-normalized scores. */
    private fun beamSearch(src: IntArray, width: Int, limit: Int): IntArray {
        val mask1 = longTensor(
            LongArray(src.size) { 1 },
            1,
            src.size,
        )
        val ids1 = longTensor(
            LongArray(src.size) { src[it].toLong() },
            1,
            src.size,
        )
        val finished = ArrayList<Pair<IntArray, Float>>()
        try {
            encoder.run(
                mapOf(
                    "input_ids" to ids1,
                    "attention_mask" to mask1,
                ),
            ).use { enc ->
                val hidden = enc.get(0) as OnnxTensor
                longTensor(
                    longArrayOf(START_ID),
                    1,
                    1,
                ).use { start ->
                    decoder.run(
                        mapOf(
                            "encoder_attention_mask" to mask1,
                            "input_ids" to start,
                            "encoder_hidden_states" to hidden,
                        ),
                    )
                }.use { first ->
                    val encKv = HashMap<String, Pair<FloatArray, LongArray>>()
                    var decKv = HashMap<String, Pair<FloatArray, LongArray>>()
                    for (name in decoderPresentNames) {
                        val t = first.get(name).get() as OnnxTensor
                        val pastName = name.replace(
                            "present.",
                            "past_key_values.",
                        )
                        val arr = t.floatBuffer.let { b ->
                            FloatArray(b.remaining()).also { b.get(it) }
                        }
                        val shape = t.info.shape
                        if (name.contains(".encoder.")) {
                            encKv[pastName] = arr to shape
                        } else {
                            decKv[pastName] =
                                arr to shape
                        }
                    }
                    var beams = listOf(
                        Beam(
                            intArrayOf(),
                            0f,
                            0,
                        ),
                    )
                    var logits = arrayOf(logSoftmax(lastLogits(first.get(0) as OnnxTensor)))
                    for (step in 0 until limit) {
                        // expand
                        val candidates = ArrayList<Beam>()
                        for ((b, beam) in beams.withIndex()) {
                            val lp = logits[b]
                            for (tok in topK(
                                lp,
                                width,
                            )) {
                                candidates += Beam(
                                    beam.tokens + tok,
                                    beam.score + lp[tok],
                                    b,
                                )
                            }
                        }
                        candidates.sortByDescending { it.score }
                        val next = ArrayList<Beam>()
                        for (c in candidates) {
                            val last = c.tokens.last()
                            if (last == MarianTokenizer.EOS_ID ||
                                isDegenerate(
                                    c.tokens.dropLast(1),
                                    last,
                                )
                            ) {
                                finished +=
                                    c.tokens.dropLast(1).toIntArray() to c.score / c.tokens.size
                            } else {
                                next += c
                            }
                            if (next.size == width) break
                        }
                        if (next.isEmpty() || finished.size >= width) break
                        // reorder the self-attention cache by parent beam and run one step
                        val n = next.size
                        decKv = HashMap(
                            decKv.mapValues { (_, v) ->
                                gather(
                                    v,
                                    next.map { it.parent },
                                )
                            },
                        )
                        val inputs = HashMap<String, OnnxTensor>()
                        // inputs are closed on every path, also when creating one of them fails
                        val result = try {
                            inputs["encoder_attention_mask"] = longTensor(
                                LongArray(n * src.size) { 1 },
                                n.toLong(),
                                src.size,
                            )
                            inputs["input_ids"] = longTensor(
                                LongArray(n) {
                                    next[it].tokens.last().toLong()
                                },
                                n.toLong(),
                                1,
                            )
                            encKv.forEach { (k, v) ->
                                inputs[k] = floatTensor(
                                    tile(
                                        v,
                                        n,
                                    ),
                                )
                            }
                            decKv.forEach { (k, v) -> inputs[k] = floatTensor(v) }
                            decoderWithPast.run(inputs)
                        } finally {
                            inputs.values.forEach { runCatching { it.close() } }
                            inputs.clear()
                        }
                        result.use { r ->
                            val all = (r.get(0) as OnnxTensor)
                            val vocab = all.info.shape.last().toInt()
                            val flat = all.floatBuffer
                            logits = Array(n) { b ->
                                FloatArray(vocab).also { row ->
                                    flat.position(b * vocab)
                                    flat.get(row)
                                }.let(::logSoftmax)
                            }
                            val updated = HashMap<String, Pair<FloatArray, LongArray>>()
                            for (name in decoderWithPast.outputNames) {
                                if (!name.startsWith("present.")) continue
                                val t = r.get(name).get() as OnnxTensor
                                updated[
                                    name.replace(
                                        "present.",
                                        "past_key_values.",
                                    ),
                                ] =
                                    t.floatBuffer.let { b ->
                                        FloatArray(b.remaining()).also { b.get(it) }
                                    } to
                                    t.info.shape
                            }
                            decKv = updated
                        }
                        beams = next.mapIndexed { i, b -> b.copy(parent = i) }
                        if (step ==
                            limit - 1
                        ) {
                            beams.forEach {
                                finished +=
                                    it.tokens to it.score / it.tokens.size
                            }
                        }
                    }
                }
            }
        } finally {
            mask1.close()
            ids1.close()
        }
        return finished.maxByOrNull { it.second }?.first ?: IntArray(0)
    }

    private data class Beam(val tokens: IntArray, val score: Float, val parent: Int)

    private fun gather(
        v: Pair<FloatArray, LongArray>,
        parents: List<Int>,
    ): Pair<FloatArray, LongArray> {
        val (data, shape) = v
        val per = data.size / shape[0].toInt()
        val out = FloatArray(per * parents.size)
        parents.forEachIndexed { i, p ->
            System.arraycopy(
                data,
                p * per,
                out,
                i * per,
                per,
            )
        }
        return out to shape.copyOf().also { it[0] = parents.size.toLong() }
    }

    private fun tile(v: Pair<FloatArray, LongArray>, n: Int): Pair<FloatArray, LongArray> = gather(
        v,
        List(n) { 0 },
    )

    private fun floatTensor(v: Pair<FloatArray, LongArray>): OnnxTensor = OnnxTensor.createTensor(
        env,
        FloatBuffer.wrap(v.first),
        v.second,
    )

    private fun longTensor(values: LongArray, d0: Long, d1: Int): OnnxTensor =
        OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(values),
            longArrayOf(
                d0,
                d1.toLong(),
            ),
        )

    private fun lastLogits(t: OnnxTensor): FloatArray {
        val shape = t.info.shape // [1, seq, vocab]
        val vocab = shape.last().toInt()
        val buf = t.floatBuffer
        val row = FloatArray(vocab)
        buf.position(buf.limit() - vocab)
        buf.get(row)
        return row
    }

    private fun argmaxAllowed(logits: FloatArray): Int {
        var best = -1
        var bestV = Float.NEGATIVE_INFINITY
        for (i in logits.indices) {
            if (i == MarianTokenizer.PAD_ID) continue // never generate <pad>
            if (logits[i] > bestV) {
                bestV = logits[i]
                best = i
            }
        }
        return best
    }

    private fun topK(lp: FloatArray, k: Int): List<Int> {
        val idx = ArrayList<Int>(k + 1)
        for (i in lp.indices) {
            if (i == MarianTokenizer.PAD_ID) continue
            if (idx.size < k || lp[i] > lp[idx.last()]) {
                val pos = idx.indexOfFirst { lp[i] > lp[it] }.let { if (it < 0) idx.size else it }
                idx.add(
                    pos,
                    i,
                )
                if (idx.size > k) idx.removeAt(idx.size - 1)
            }
        }
        return idx
    }

    private fun logSoftmax(x: FloatArray): FloatArray {
        var max = Float.NEGATIVE_INFINITY
        for (v in x) if (v > max) max = v
        var sum = 0.0
        for (v in x) sum += kotlin.math.exp((v - max).toDouble())
        val lse = max + kotlin.math.ln(sum).toFloat()
        return FloatArray(x.size) { x[it] - lse }
    }

    /** Stops runaway output: the same token 4 times in a row, or a repeated 3-gram loop. */
    private fun isDegenerate(out: List<Int>, next: Int): Boolean {
        if (out.size >= 3 && out.takeLast(3).all { it == next }) return true
        if (out.size >= 5) {
            val tri = listOf(
                out[out.size - 2],
                out[out.size - 1],
                next,
            )
            val text = out.windowed(3).dropLast(1)
            if (text.count { it == tri } >= 2) return true
        }
        return false
    }

    override fun close() {
        encoder.close()
        decoder.close()
        decoderWithPast.close()
    }

    companion object {
        private const val START_ID = 0L // decoder_start_token_id = <pad>

        /**
         * Loads the three graphs and the tokenizer from [dir] (the onnx-int8 folder).
         * [threads]: intra-op threads per graph; 2 keeps a phone responsive while playing video.
         * [useNnapi]: add the NNAPI execution provider (ONNX Runtime runs the nodes NNAPI does
         * not support on the CPU); a graph that cannot be created with it is loaded on the CPU.
         * [allowSpinning]: let ONNX Runtime's intra-op threads busy-wait between operators (its
         * default). Off here: on a phone the translator shares the few big cores with the speech
         * recognizer and the video decoder, and spinning workers burn those cores at 100% for
         * the whole sentence, slowing recognition (see docs/LIVE_CAPTIONS.md, measurements).
         */
        fun load(
            dir: File,
            threads: Int = 2,
            beam: Int = 1,
            useNnapi: Boolean = false,
            allowSpinning: Boolean = false,
            log: (String, Throwable?) -> Unit = { _, _ -> },
        ): MarianTranslator {
            val env = OrtEnvironment.getEnvironment()
            val providers = HashSet<String>()

            // the options are closed even when adding the NNAPI provider throws
            fun create(path: String, nnapi: Boolean): OrtSession =
                OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(threads)
                    options.setInterOpNumThreads(1)
                    val spin = if (allowSpinning) "1" else "0"
                    options.addConfigEntry(
                        "session.intra_op.allow_spinning",
                        spin,
                    )
                    options.addConfigEntry(
                        "session.inter_op.allow_spinning",
                        spin,
                    )
                    options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    if (nnapi) options.addNnapi()
                    env.createSession(
                        path,
                        options,
                    )
                }
            fun session(name: String): OrtSession {
                val path = File(
                    dir,
                    name,
                ).absolutePath
                if (useNnapi) {
                    try {
                        return create(
                            path,
                            nnapi = true,
                        )
                            .also { providers += "nnapi" }
                    } catch (t: Throwable) {
                        log(
                            "NNAPI unavailable for $name, using the CPU",
                            t,
                        )
                    }
                }
                return create(
                    path,
                    nnapi = false,
                )
                    .also { providers += "cpu" }
            }
            // a failed load must not leak the graphs already loaded (tens of MB of native memory)
            val opened = ArrayList<OrtSession>(3)
            try {
                val encoder = session(ENCODER).also { opened += it }
                val decoder = session(DECODER).also { opened += it }
                val decoderWithPast = session(DECODER_WITH_PAST).also { opened += it }
                return MarianTranslator(
                    env,
                    encoder,
                    decoder,
                    decoderWithPast,
                    MarianTokenizer.load(
                        File(
                            dir,
                            TOKENIZER,
                        ),
                    ),
                    defaultBeam = beam,
                    executionProvider = providers.sorted().reversed().joinToString("+"),
                )
            } catch (t: Throwable) {
                opened.forEach { runCatching { it.close() } }
                throw t
            }
        }

        const val ENCODER = "encoder_model_quantized.onnx"
        const val DECODER = "decoder_model_quantized.onnx"
        const val DECODER_WITH_PAST = "decoder_with_past_model_quantized.onnx"
        const val TOKENIZER = "tokenizer_source.json"
    }
}
