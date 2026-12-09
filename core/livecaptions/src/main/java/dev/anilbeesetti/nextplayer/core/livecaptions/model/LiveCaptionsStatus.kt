package dev.anilbeesetti.nextplayer.core.livecaptions.model

/** What the live captions pipeline is doing, for the UI. */
sealed interface LiveCaptionsStatus {
    data object Off : LiveCaptionsStatus

    /** Some models are not on the device yet; the user must agree to download them first. */
    data class ModelsMissing(val missingBytes: Long) : LiveCaptionsStatus

    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : LiveCaptionsStatus

    data object Loading : LiveCaptionsStatus

    data object Listening : LiveCaptionsStatus

    data class Error(val reason: Reason, val detail: String? = null) : LiveCaptionsStatus

    enum class Reason {
        NATIVE_LIBRARY_MISSING,
        MODEL_LOAD_FAILED,
        DOWNLOAD_FAILED,
        INTEGRITY_CHECK_FAILED,
        AUDIO_UNAVAILABLE,
    }
}
