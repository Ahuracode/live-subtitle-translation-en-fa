package dev.anilbeesetti.nextplayer.core.model

/** Which engine translates live captions from English to Persian. */
enum class LiveCaptionsTranslator {
    /** Marian on ONNX Runtime, CPU execution provider (default, recommended for the INT8 model). */
    MARIAN_CPU,

    /** Marian on ONNX Runtime with the NNAPI execution provider and CPU fallback. */
    MARIAN_NNAPI,

    /** CTranslate2 on a user-supplied model folder; only in builds made with it. */
    CTRANSLATE2,
}
