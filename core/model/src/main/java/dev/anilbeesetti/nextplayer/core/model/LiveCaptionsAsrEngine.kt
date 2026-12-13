package dev.anilbeesetti.nextplayer.core.model

/** Speech recognizer for live captions (Settings › Subtitles › Live captions). */
enum class LiveCaptionsAsrEngine {
    /** Chosen by the app from the phone's cores and memory (default). */
    AUTO,

    /** VoxNexus-ASR-en-24M (MNN, 8-bit): fast, English, punctuated; the automatic choice. */
    VOXNEXUS,

    /** sherpa-onnx streaming Zipformer: fast, English only (runtime only in comparison builds). */
    ZIPFORMER,

    /** tinyasr, the original recognizer (slower; the fallback). */
    TINYASR,
}
