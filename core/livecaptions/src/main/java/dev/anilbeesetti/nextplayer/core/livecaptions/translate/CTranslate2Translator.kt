package dev.anilbeesetti.nextplayer.core.livecaptions.translate

import dev.anilbeesetti.nextplayer.core.livecaptions.NativeLibraries
import dev.anilbeesetti.nextplayer.core.livecaptions.SentenceTranslator
import java.io.Closeable
import java.io.File

/**
 * Optional English → Persian translator on CTranslate2 (C++, through ctranslate2_jni.cpp).
 *
 * Only present in builds made with `-Plivecaptions.ct2=true` (see docs/LIVE_CAPTIONS_LATENCY.md);
 * no model is shipped: [load] reads a CTranslate2 model directory supplied by the user, which must
 * also hold the SentencePiece models `source.spm` and `target.spm` (as in the Marian/OPUS-MT
 * repositories). Marian on ONNX Runtime stays the default and reference translator.
 *
 * Not thread-safe: run every call on the single translation thread.
 */
class CTranslate2Translator private constructor(private var handle: Long, private val beam: Int) :
    SentenceTranslator,
    Closeable {

    override val label: String get() = "ctranslate2/cpu"

    override fun translate(sentence: String): String {
        check(handle != 0L) { "translator closed" }
        if (sentence.isBlank()) return ""
        val bytes = CTranslate2Native.nativeTranslate(
            handle,
            sentence.toByteArray(Charsets.UTF_8),
            beam,
            MAX_DECODING_LENGTH,
        ) ?: return ""
        return String(
            bytes,
            Charsets.UTF_8,
        )
    }

    override fun close() {
        val h = handle
        handle = 0
        if (h != 0L) CTranslate2Native.nativeFree(h)
    }

    companion object {
        private const val MAX_DECODING_LENGTH = 256

        /** Whether this build carries the CTranslate2 bridge. */
        val isAvailable: Boolean get() = NativeLibraries.loadCt2()

        /**
         * Loads the CTranslate2 model in [modelDir] (INT8 on the CPU, [threads] intra-op
         * threads). Throws when the bridge is not in this build or the model cannot be loaded.
         */
        fun load(modelDir: File, threads: Int = 2, beam: Int = 1): CTranslate2Translator {
            check(isAvailable) {
                "CTranslate2 is not in this build (build with -Plivecaptions.ct2=true)"
            }
            require(modelDir.isDirectory) { "CTranslate2 model directory not found: $modelDir" }
            for (name in listOf(
                "model.bin",
                "source.spm",
                "target.spm",
            )) {
                require(
                    File(
                        modelDir,
                        name,
                    ).isFile,
                ) { "$name missing in $modelDir" }
            }
            val handle = CTranslate2Native.nativeLoad(
                modelDir.absolutePath,
                threads,
                "int8",
            )
            check(handle != 0L) { "CTranslate2 failed to load $modelDir" }
            return CTranslate2Translator(
                handle,
                beam.coerceAtLeast(1),
            )
        }
    }
}

/** Raw JNI entry points of ctranslate2_jni.cpp. Use [CTranslate2Translator] instead. */
internal object CTranslate2Native {
    @JvmStatic external fun nativeLoad(modelDir: String, threads: Int, computeType: String): Long

    @JvmStatic external fun nativeTranslate(
        handle: Long,
        utf8: ByteArray,
        beam: Int,
        maxDecodingLength: Int,
    ): ByteArray?

    @JvmStatic external fun nativeFree(handle: Long)
}
