package dev.anilbeesetti.nextplayer.core.livecaptions.asr

import dev.anilbeesetti.nextplayer.core.livecaptions.NativeLibraries
import java.io.Closeable
import java.io.File

/**
 * tinyasr models, loaded once (about 46 MB in memory for en-fa) and shared by the sessions
 * created from them. Not thread-safe: create, use and close sessions on one thread, the
 * recognition thread of [dev.anilbeesetti.nextplayer.core.livecaptions.LiveCaptionsEngine].
 */
class TinyAsrEngine private constructor(private var handle: Long) : Closeable {

    val languages: List<String> = TinyAsrNative.nativeLanguages(handle).toList()

    /** The model's streaming chunk; pushing whole chunks avoids extra buffering in the library. */
    val chunkMs: Int = TinyAsrNative.nativeChunkMs(handle)

    /**
     * Pins the calling thread to the big CPU cores and uses that many threads for the model's
     * larger steps. Call on the recognition thread before its first session.
     */
    fun configureThreadsForCurrentThread(maxThreads: Int = 2) {
        val big = TinyAsrNative.nativePinToBigCores()
        TinyAsrNative.nativeSetThreads(
            handle,
            big.coerceIn(
                1,
                maxThreads,
            ),
        )
    }

    /**
     * @param languages codes to recognize ("en", "fa", or "en,fa": each full pass then runs in
     *   every language and the surest wins, at that many times the cost).
     * @param beam beam width of full-context passes; 1 is greedy and cheapest.
     * @param lowCpu tinyasr's low-CPU mode (greedy mid-sentence refreshes, fewer re-decodes).
     */
    fun newSession(
        languages: String?,
        startLanguage: String?,
        beam: Int,
        lowCpu: Boolean,
    ): AsrSession {
        check(handle != 0L) { "models released" }
        val s = TinyAsrNative.nativeSessionNew(
            handle,
            languages,
            startLanguage,
            beam,
            lowCpu,
        )
        check(s != 0L) { "tinyasr_session_new failed" }
        return AsrSession(s)
    }

    override fun close() {
        if (handle != 0L) {
            TinyAsrNative.nativeFree(handle)
            handle = 0L
        }
    }

    class AsrSession internal constructor(private var handle: Long) : Closeable {
        fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> = if (handle ==
            0L
        ) {
            emptyList()
        } else {
            AsrEventParser.parse(
                TinyAsrNative.nativeSessionPush(
                    handle,
                    pcm,
                    offset,
                    count,
                ),
            )
        }

        fun finish(): List<AsrEvent> = if (handle ==
            0L
        ) {
            emptyList()
        } else {
            AsrEventParser.parse(TinyAsrNative.nativeSessionFinish(handle))
        }

        val language: String? get() = if (handle ==
            0L
        ) {
            null
        } else {
            TinyAsrNative.nativeSessionLang(handle)
        }

        override fun close() {
            if (handle != 0L) {
                TinyAsrNative.nativeSessionFree(handle)
                handle = 0L
            }
        }
    }

    companion object {
        /**
         * The cores the recognition thread is pinned to for these cpu_capacity values (indices);
         * see [configureThreadsForCurrentThread]. Needs the native library.
         */
        fun selectRecognitionCores(capacities: IntArray): List<Int> {
            check(NativeLibraries.loadAsr()) { "livecaptions_asr native library unavailable" }
            return TinyAsrNative.nativeSelectCores(capacities).toList()
                .mapIndexedNotNull { i, selected -> i.takeIf { selected } }
        }

        /** Loads the models, or throws with the reason (missing native library, bad file...). */
        fun load(asrModel: File, vadModel: File): TinyAsrEngine {
            check(NativeLibraries.loadAsr()) { "livecaptions_asr native library unavailable" }
            return TinyAsrEngine(
                TinyAsrNative.nativeLoad(
                    asrModel.absolutePath,
                    vadModel.absolutePath,
                ),
            )
        }
    }
}
