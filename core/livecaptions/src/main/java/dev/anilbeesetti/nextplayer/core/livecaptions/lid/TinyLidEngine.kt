package dev.anilbeesetti.nextplayer.core.livecaptions.lid

import dev.anilbeesetti.nextplayer.core.livecaptions.NativeLibraries
import java.io.Closeable
import java.io.File

/** tinylid spoken-language identification. The loaded model is immutable and thread-safe. */
class TinyLidEngine private constructor(private var handle: Long) : Closeable {
    val languages: List<String> = TinyLidNative.nativeLanguages(handle).toList()

    /** Probability per language code for the audio (16 kHz mono; only the first 30 s count). */
    fun predict(
        audio: FloatArray,
        offset: Int,
        count: Int,
        sampleRate: Int = 16_000,
    ): Map<String, Float> {
        check(handle != 0L) { "model released" }
        val probs = TinyLidNative.nativePredict(
            handle,
            audio,
            offset,
            count,
            sampleRate,
            false,
        )
            ?: return emptyMap()
        return languages.indices.associate { languages[it] to probs[it] }
    }

    override fun close() {
        if (handle != 0L) {
            TinyLidNative.nativeFree(handle)
            handle = 0L
        }
    }

    companion object {
        fun load(model: File): TinyLidEngine {
            check(NativeLibraries.loadLid()) { "livecaptions_lid native library unavailable" }
            return TinyLidEngine(TinyLidNative.nativeLoad(model.absolutePath))
        }
    }
}
