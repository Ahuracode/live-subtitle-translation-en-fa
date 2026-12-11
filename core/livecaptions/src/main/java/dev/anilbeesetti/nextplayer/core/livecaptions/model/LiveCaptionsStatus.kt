package dev.anilbeesetti.nextplayer.core.livecaptions.model

/** What the live captions pipeline is doing, for the UI. */
sealed interface LiveCaptionsStatus {
    data object Off : LiveCaptionsStatus

    /** Some models are not on the device yet; the user must agree to download them first. */
    data class ModelsMissing(val missingBytes: Long) : LiveCaptionsStatus

    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : LiveCaptionsStatus

    data object Loading : LiveCaptionsStatus

    data object Listening : LiveCaptionsStatus

    /**
     * The speech is in a language the models do not support (neither English nor Persian):
     * recognition is paused and the language is checked again from time to time.
     */
    data object UnsupportedLanguage : LiveCaptionsStatus

    data class Error(val reason: Reason, val detail: String? = null) : LiveCaptionsStatus

    enum class Reason {
        NATIVE_LIBRARY_MISSING,
        MODEL_LOAD_FAILED,
        DOWNLOAD_FAILED,
        INTEGRITY_CHECK_FAILED,
        AUDIO_UNAVAILABLE,

        /** Recognition failed while running (not while loading the models). */
        RUNTIME_FAILED,

        /** Not enough free storage for the models. */
        NOT_ENOUGH_SPACE,

        /** Models picked from the device did not match the expected files. */
        IMPORT_FAILED,
    }
}
