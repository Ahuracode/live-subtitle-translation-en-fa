package dev.anilbeesetti.nextplayer.core.model

/** Speech recognizer for live captions (Settings › Subtitles › Live captions). */
enum class LiveCaptionsAsrEngine {
    /** Chosen by the app from the phone's cores and memory (default). */
    AUTO,

    /** sherpa-onnx streaming Zipformer: fast, English only. */
    ZIPFORMER,

    /** tinyasr, the original recognizer (slower; the fallback). */
    TINYASR,
}
