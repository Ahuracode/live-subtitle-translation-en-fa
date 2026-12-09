package dev.anilbeesetti.nextplayer.core.livecaptions.lid

/** Raw JNI entry points of tinylid_jni.cpp. Use [TinyLidEngine] instead. */
internal object TinyLidNative {
    @JvmStatic external fun nativeLoad(modelPath: String): Long

    @JvmStatic external fun nativeFree(model: Long)

    @JvmStatic external fun nativeLanguages(model: Long): Array<String>

    @JvmStatic external fun nativePredict(
        model: Long,
        audio: FloatArray,
        offset: Int,
        count: Int,
        sampleRate: Int,
        exact: Boolean,
    ): FloatArray?
}
