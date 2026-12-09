package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord

/**
 * Removes words that were recognized twice where two recognition passes overlap (a new session
 * is primed with [overlap] audio from before the cut so no word is lost at the boundary).
 *
 * Two independent checks, after the approach of chunked transcription with overlap:
 * 1. time: a new word whose center lies before the end of the last kept word (minus a small
 *    tolerance) was already covered by the previous pass;
 * 2. text: if the first words of the new pass repeat the last kept words (same normalized text,
 *    starting close to the boundary), they are dropped even when their timings drifted.
 */
object WordDeduplicator {
    private const val TIME_TOLERANCE_MS = 120L
    private const val MAX_TEXT_OVERLAP_WORDS = 6
    private const val TEXT_OVERLAP_WINDOW_MS = 2_500L

    fun dedupe(previous: List<CaptionWord>, incoming: List<CaptionWord>): List<CaptionWord> {
        if (previous.isEmpty() || incoming.isEmpty()) return incoming
        val boundary = previous.last().endMs
        val afterTime = incoming.dropWhile { w ->
            (w.startMs + w.endMs) / 2 <
                boundary - TIME_TOLERANCE_MS
        }
        if (afterTime.isEmpty()) return afterTime
        if (afterTime.first().startMs > boundary + TEXT_OVERLAP_WINDOW_MS) return afterTime

        val prevNorm = previous.takeLast(MAX_TEXT_OVERLAP_WORDS).map { normalizeWord(it.text) }
        val newNorm = afterTime.take(MAX_TEXT_OVERLAP_WORDS).map { normalizeWord(it.text) }
        for (k in minOf(
            prevNorm.size,
            newNorm.size,
        ) downTo 1) {
            if (prevNorm.takeLast(k) == newNorm.take(k) &&
                newNorm.take(k).any { it.isNotEmpty() }
            ) {
                return afterTime.drop(k)
            }
        }
        return afterTime
    }
}
