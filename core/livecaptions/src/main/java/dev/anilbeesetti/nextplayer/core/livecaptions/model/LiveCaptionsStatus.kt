package dev.anilbeesetti.nextplayer.core.livecaptions.model

/** What the live captions pipeline is doing, for the UI. */
sealed interface LiveCaptionsStatus {
    data object Off : LiveCaptionsStatus

    /** Some models are not on the device yet; the user must agree to download them first. */
    data class ModelsMissing(val missingBytes: Long) : LiveCaptionsStatus

    /** [item]: what is being downloaded now (a model name), null when unknown. */
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val item: String? = null,
    ) : LiveCaptionsStatus

    data object Loading : LiveCaptionsStatus

    data object Listening : LiveCaptionsStatus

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

        /**
         * ML Kit could not download its English → Persian model from Google (no connection to
         * Google's servers, or no Google Play services); detail says why.
         */
        TRANSLATOR_DOWNLOAD_FAILED,
    }
}

/**
 * State of the English → Persian translator, kept apart from [LiveCaptionsStatus] (which follows
 * the recognizer): the recognizer reporting "listening" must never hide a broken translator, since
 * only Persian is shown and a translator that does not work means an empty screen.
 */
sealed interface TranslatorStatus {
    /** Captions are off, or the translator has not been asked for yet. */
    data object Idle : TranslatorStatus

    data object Loading : TranslatorStatus

    /** Loaded; [label] names the engine and execution provider, such as "marian-onnx/cpu". */
    data class Ready(val label: String) : TranslatorStatus

    /**
     * The translator's model is not on the device (ML Kit's English → Persian model not
     * downloaded): no Persian captions until it is; there is no fallback translator.
     */
    data class NotReady(val detail: String?) : TranslatorStatus

    /** The translation model could not be loaded: no Persian captions at all. */
    data class LoadFailed(val detail: String?) : TranslatorStatus

    /** Loaded, but the last sentences all failed to translate. */
    data class Failing(val detail: String?) : TranslatorStatus
}
