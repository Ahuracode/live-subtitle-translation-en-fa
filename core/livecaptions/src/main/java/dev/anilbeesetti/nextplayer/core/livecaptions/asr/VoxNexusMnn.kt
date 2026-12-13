package dev.anilbeesetti.nextplayer.core.livecaptions.asr

import dev.anilbeesetti.nextplayer.core.livecaptions.NativeLibraries
import java.io.File

/** Raw JNI entry points of voxnexus_mnn_jni.cpp. Use [VoxNexusMnn] instead. */
internal object VoxMnnNative {
    @JvmStatic external fun nativeCreate(
        encoder: String,
        decoder: String,
        joiner: String,
        tokens: String,
        threads: Int,
        decodingMethod: String,
        maxActivePaths: Int,
        rule2Silence: Float,
        rule3MaxUtterance: Float,
        blankPenalty: Float,
    ): Long

    @JvmStatic external fun nativeDestroy(recognizer: Long)

    @JvmStatic external fun nativeCreateStream(recognizer: Long): Long

    @JvmStatic external fun nativeDestroyStream(stream: Long)

    @JvmStatic external fun nativeAccept(stream: Long, samples: FloatArray)

    @JvmStatic external fun nativeDecodeReady(recognizer: Long, stream: Long)

    @JvmStatic external fun nativeIsEndpoint(recognizer: Long, stream: Long): Boolean

    @JvmStatic external fun nativeReset(recognizer: Long, stream: Long)

    @JvmStatic external fun nativeInputFinished(stream: Long)

    @JvmStatic external fun nativeResult(recognizer: Long, stream: Long): ByteArray?
}

/**
 * VoxNexus-ASR-en-24M-v1 (streaming Zipformer2 transducer, 8-bit MNN weights) on
 * VoxNexus-sherpa-mnn, as a [SherpaAsrEngine.Transducer]. The weights are downloaded at run time
 * (VoxNexus ASR Community License 1.0, gated on Hugging Face), never bundled.
 */
internal class MnnTransducer(
    private var handle: Long,
    beamSearch: Boolean,
) : SherpaAsrEngine.Transducer {
    // Not measured on this model yet (its weights could not be downloaded for the benchmark):
    // no warm-up, and the 1.5 s tail flush of the VoxNexus model card (0.96 s chunks with
    // lookahead hold back the last 1-2 words otherwise).
    override val warmupSec = 0.0
    override val tailPaddingSec = 1.5

    // the model card: "cased and punctuated" transcripts, decoded with modified_beam_search
    override val casedOutput = true
    override val unstableTailWords = if (beamSearch) 2 else 1

    override fun createStream(): Long = VoxMnnNative.nativeCreateStream(handle).also {
        check(it != 0L) { "SherpaMnnCreateOnlineStream failed" }
    }
    override fun accept(stream: Long, samples: FloatArray) = VoxMnnNative.nativeAccept(stream, samples)
    override fun decodeReady(stream: Long) = VoxMnnNative.nativeDecodeReady(handle, stream)
    override fun isEndpoint(stream: Long) = VoxMnnNative.nativeIsEndpoint(handle, stream)
    override fun reset(stream: Long) = VoxMnnNative.nativeReset(handle, stream)
    override fun inputFinished(stream: Long) = VoxMnnNative.nativeInputFinished(stream)
    override fun result(stream: Long): Pair<Array<String>, FloatArray> =
        VoxNexusMnn.parseResult(VoxMnnNative.nativeResult(handle, stream)?.toString(Charsets.UTF_8).orEmpty())
    override fun releaseStream(stream: Long) = VoxMnnNative.nativeDestroyStream(stream)
    override fun release() {
        if (handle != 0L) {
            VoxMnnNative.nativeDestroy(handle)
            handle = 0L
        }
    }
}

object VoxNexusMnn {
    /** "tok1\ntok2\t0.12 0.40" -> tokens and times (see voxnexus_mnn_jni.cpp nativeResult). */
    fun parseResult(text: String): Pair<Array<String>, FloatArray> {
        val tab = text.indexOf('\t')
        val tokenPart = if (tab < 0) text else text.substring(0, tab)
        val timePart = if (tab < 0) "" else text.substring(tab + 1)
        val tokens = if (tokenPart.isEmpty()) emptyArray() else tokenPart.split('\n').toTypedArray()
        val times = timePart.split(' ').mapNotNull { it.toFloatOrNull() }.toFloatArray()
        return tokens to times
    }

    const val ENCODER = "encoder.mnn"
    const val DECODER = "decoder.mnn"
    const val JOINER = "joiner.mnn"
    const val TOKENS = "tokens.txt"

    fun isComplete(dir: File): Boolean = listOf(ENCODER, DECODER, JOINER, TOKENS).all { File(dir, it).isFile }

    /**
     * Loads the model from [dir] ([punctuationDir] is unused: the model punctuates itself; kept
     * for callers). Pin the calling thread first: MNN's worker threads keep its affinity.
     */
    fun load(
        dir: File,
        threads: Int,
        tuning: SherpaAsrEngine.Tuning = SherpaAsrEngine.Tuning(),
        punctuationDir: File? = null,
        /** The model card recommends modified_beam_search with 4 active paths. */
        decodingMethod: String = "modified_beam_search",
    ): SherpaAsrEngine {
        check(NativeLibraries.loadVoxMnn()) {
            "VoxNexus-sherpa-mnn native library unavailable: ${NativeLibraries.voxError?.message}"
        }
        check(isComplete(dir)) { "VoxNexus model files missing in $dir" }
        val handle = VoxMnnNative.nativeCreate(
            File(dir, ENCODER).absolutePath,
            File(dir, DECODER).absolutePath,
            File(dir, JOINER).absolutePath,
            File(dir, TOKENS).absolutePath,
            threads.coerceAtLeast(1),
            decodingMethod,
            4,
            tuning.endpointSilenceSec,
            tuning.maxUtteranceSec,
            0f,
        )
        check(handle != 0L) { "VoxNexus recognizer could not be created" }
        // the model writes case and punctuation itself: no punctuation model
        return SherpaAsrEngine(
            MnnTransducer(handle, decodingMethod == "modified_beam_search"),
            null,
            threads,
            tuning,
        )
    }
}
