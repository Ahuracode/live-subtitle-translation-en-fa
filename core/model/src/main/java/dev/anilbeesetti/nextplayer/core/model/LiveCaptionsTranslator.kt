package dev.anilbeesetti.nextplayer.core.model

/** Which engine translates live captions from English to Persian. */
enum class LiveCaptionsTranslator {
    /** Google ML Kit on-device translation (default); its model is downloaded from Google. */
    MLKIT,

    /** Developer option: Marian on ONNX Runtime, CPU (its models are imported, not downloaded). */
    MARIAN_CPU,

    /** Marian on ONNX Runtime with the NNAPI execution provider and CPU fallback. */
    MARIAN_NNAPI,

    /** CTranslate2 on a user-supplied model folder; only in builds made with it. */
    CTRANSLATE2,
}
