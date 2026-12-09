package dev.anilbeesetti.nextplayer.core.model

/** Which text the live captions overlay shows. */
enum class LiveCaptionsDisplayMode {
    /** The recognized text in the spoken language. */
    ORIGINAL,

    /** The Persian text: the translation of English speech, or the recognized Persian speech. */
    PERSIAN,

    /** The recognized text and, under it, its Persian translation. */
    DUAL,
}
