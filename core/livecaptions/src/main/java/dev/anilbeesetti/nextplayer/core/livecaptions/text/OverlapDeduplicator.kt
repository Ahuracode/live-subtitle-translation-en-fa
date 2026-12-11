package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord

/**
 * Applies [WordDeduplicator] only where it belongs: to the words of a session that was primed
 * with audio the previous session already recognized (a restart with overlap). Everywhere else
 * a repeated word is real speech ("no, no", "very very good") and is kept.
 *
 * [arm] when a session starts on overlapping audio, with the media time where the new audio
 * begins; commits are de-duplicated until one reaches past that point.
 */
class OverlapDeduplicator {
    private var armedUntilMs: Long? = null

    val isArmed: Boolean get() = armedUntilMs != null

    fun arm(overlapEndMs: Long) {
        armedUntilMs = overlapEndMs
    }

    fun reset() {
        armedUntilMs = null
    }

    /** Final words of the new session; [committed] are the words kept so far. */
    fun onCommit(committed: List<CaptionWord>, words: List<CaptionWord>): List<CaptionWord> {
        val until = armedUntilMs ?: return words
        val kept = WordDeduplicator.dedupe(
            committed,
            words,
        )
        if (words.isNotEmpty() && words.last().endMs >= until) armedUntilMs = null
        return kept
    }

    /** Not-yet-final words: only filtered while the overlap is still being re-recognized. */
    fun onPartial(committed: List<CaptionWord>, words: List<CaptionWord>): List<CaptionWord> =
        if (armedUntilMs != null) {
            WordDeduplicator.dedupe(
                committed,
                words,
            )
        } else {
            words
        }
}
