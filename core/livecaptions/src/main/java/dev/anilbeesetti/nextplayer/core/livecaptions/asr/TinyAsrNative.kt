package dev.anilbeesetti.nextplayer.core.livecaptions.asr

/** Raw JNI entry points of tinyasr_jni.cpp. Use [TinyAsrEngine] instead. */
internal object TinyAsrNative {
    @JvmStatic external fun nativeVersion(): Int

    @JvmStatic external fun nativeLoad(asrPath: String, vadPath: String): Long

    @JvmStatic external fun nativeFree(models: Long)

    @JvmStatic external fun nativeSetThreads(models: Long, threads: Int)

    @JvmStatic external fun nativeChunkMs(models: Long): Int

    @JvmStatic external fun nativeLanguages(models: Long): Array<String>

    @JvmStatic external fun nativePinToBigCores(): Int

    /** Pins the calling thread to the little cores; 0 when there are none (nothing changed). */
    @JvmStatic external fun nativePinToLittleCores(): Int

    /** The cores [nativePinToBigCores] would pick for these cpu_capacity values (for tests). */
    @JvmStatic external fun nativeSelectCores(capacities: IntArray): BooleanArray

    @JvmStatic external fun nativeSessionNew(
        models: Long,
        langs: String?,
        startLang: String?,
        beam: Int,
        lowCpu: Boolean,
    ): Long

    @JvmStatic external fun nativeSessionPush(
        session: Long,
        pcm: FloatArray,
        offset: Int,
        count: Int,
    ): ByteArray?

    @JvmStatic external fun nativeSessionFinish(session: Long): ByteArray?

    @JvmStatic external fun nativeSessionLang(session: Long): String?

    @JvmStatic external fun nativeSessionFree(session: Long)
}
