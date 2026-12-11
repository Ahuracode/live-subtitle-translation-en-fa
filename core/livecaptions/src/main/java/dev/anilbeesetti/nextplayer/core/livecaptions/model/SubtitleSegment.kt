package dev.anilbeesetti.nextplayer.core.livecaptions.model

/** A recognized word with its media-time span in milliseconds. */
data class CaptionWord(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    /** True when the word attaches to the previous one without a space (tinyasr "join"). */
    val join: Boolean = false,
)

/** The language a segment was spoken in, as decided by the language gate. */
enum class CaptionLanguage(val code: String) {
    ENGLISH("en"),
    PERSIAN("fa"),
    UNKNOWN("und"),
    ;

    companion object {
        fun fromCode(code: String?): CaptionLanguage =
            when (code?.lowercase()?.substringBefore('_')) {
                "en" -> ENGLISH
                "fa" -> PERSIAN
                else -> UNKNOWN
            }
    }
}

enum class SegmentStatus {
    /** Words are still changing (streaming partial). Never translated. */
    PARTIAL,

    /** Final recognized sentence, translation pending. */
    TRANSLATING,

    /** Final, with a translation (English) or no translation needed (Persian / unknown). */
    DONE,

    /** Final, but translation failed or was dropped because the queue fell behind. */
    TRANSLATION_SKIPPED,
}

/**
 * One caption line on the media timeline. Times are media positions (the player's own clock), not
 * wall-clock time, so captions stay in sync at any playback speed.
 *
 * For a translation the whole sentence's [startMs]..[endMs] range is used: Persian word timings
 * are never estimated from the English ones because word order changes in translation.
 */
data class SubtitleSegment(
    val id: Long,
    val originalText: String,
    val translatedText: String?,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val language: CaptionLanguage,
    /** Language-detection confidence 0..1 of the language decision this segment was made under. */
    val confidence: Float,
    val status: SegmentStatus,
    val words: List<CaptionWord>,
    val isFinal: Boolean,
    /**
     * Media position at which this version of the segment became available. Used to keep late
     * captions on screen for a minimum time, measured on the media clock.
     */
    val availableAtMs: Long = endTimeMs,
    /** Generation of the playback stream this segment belongs to; bumps on seek / item change. */
    val generation: Int = 0,
)

/**
 * The Persian text to show for this segment, or null while there is none. Captions are only ever
 * shown in Persian: the recognized English text is never displayed (outside the debug option),
 * not even while the translation is pending or after it failed.
 *
 * A final whose own translation was skipped or failed keeps the draft translation it already
 * showed: that is still shown (as pending) instead of erasing the line.
 */
val SubtitleSegment.persianText: String?
    get() = translatedText?.takeIf { it.isNotBlank() }
