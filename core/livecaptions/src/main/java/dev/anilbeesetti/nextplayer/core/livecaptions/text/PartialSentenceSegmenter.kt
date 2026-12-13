package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord

/**
 * Cuts the stable words of the sentence still being spoken (committed words not yet in a final
 * sentence + the recognizer's settled partial words) into short provisional segments that are
 * translated on their own, before the recognizer finalizes anything.
 *
 * Replaces the v0.5.1 "draft" that translated pendingWords + partialStable as one growing text
 * (observed on a Galaxy A31: 70 words / 411 tokens / 12.9 s for a single Marian call).
 *
 * - A segment closes at sentence punctuation (from [minPunctuationWords] words), at a clause mark
 *   once it has [minWords] words, at a pause between words or after the last word
 *   ([pauseMs]), when it reaches [maxWords] words (cut at the best boundary from [minWords] on:
 *   clause mark, else the longest gap, else [targetWords]), or when it spans [windowMs].
 * - Incremental: closed segments keep their id; only a closed segment whose words the
 *   recognizer revised is emitted again (with a higher [Segment.version]); the open words are
 *   never translated as a whole.
 * - Words are identified by their start time: input in a different order is sorted, repeated
 *   words (same text and start) are dropped, so no word is duplicated, lost or reordered.
 * - [reconcile] hands over the provisional segments a final sentence covers: the final replaces
 *   them on screen (no duplicate line) and their Persian is shown until the final translation.
 *
 * Not thread-safe: used on the recognition thread.
 */
class PartialSentenceSegmenter(
    val minWords: Int = 8,
    val targetWords: Int = 12,
    val maxWords: Int = 14,
    val windowMs: Long = 4_500,
    val pauseMs: Long = 500,
    val minPunctuationWords: Int = 3,
    private val firstId: Long = 1,
) {
    init {
        require(minWords in 1..maxWords) { "minWords $minWords must be in 1..maxWords $maxWords" }
        require(targetWords in minWords..maxWords) { "targetWords must be in minWords..maxWords" }
    }

    enum class State {
        /** Closed from stable partial words, waiting for a translation. */
        STABLE_PARTIAL,

        /** Its Persian draft is shown. */
        DRAFT_DISPLAYED,

        /** A final sentence covered it (handed over by [reconcile]). */
        FINAL_COMMITTED,
    }

    data class Segment(
        val id: Long,
        val words: List<CaptionWord>,
        /** Bumped when the recognizer revised its words; a translation of an older version is stale. */
        val version: Int = 1,
        val state: State = State.STABLE_PARTIAL,
    ) {
        val text: String get() = words.joinToText()
        val startMs: Long get() = words.first().startMs
        val endMs: Long get() = words.last().endMs
    }

    /** What a final sentence did to the provisional segments. */
    data class Reconciliation(
        /** The provisional segments the final covers (removed), in time order. */
        val covered: List<Segment>,
        /** The final text equals the one covered segment's text: its translation can be reused. */
        val exact: Boolean,
    )

    private val closed = ArrayList<Segment>()
    private var lastHeard = Long.MIN_VALUE
    private var nextId = firstId

    /** Counters for the log and tests. */
    var revisions = 0
        private set
    var duplicatesDropped = 0
        private set

    /** Provisional segments not yet covered by a final, in time order. */
    val segments: List<Segment> get() = closed

    fun reset() {
        closed.clear()
    }

    fun markDisplayed(id: Long) {
        val i = closed.indexOfFirst { it.id == id }
        if (i >= 0) closed[i] = closed[i].copy(state = State.DRAFT_DISPLAYED)
    }

    /**
     * The current stable words (all not yet in a final sentence) and how far the recognizer has
     * processed the audio (media ms). Returns the segments that are new or were revised, to be
     * translated; empty when nothing changed.
     */
    fun update(
        stableWords: List<CaptionWord>,
        processedMs: Long = Long.MIN_VALUE,
        /** End of the newest word heard, stable or not: no pause while a word is being spoken. */
        lastHeardEndMs: Long = Long.MIN_VALUE,
    ): List<Segment> {
        lastHeard = lastHeardEndMs
        val words = clean(stableWords)
        val changed = ArrayList<Segment>()
        // 1. words inside the closed segments: revisions
        var i = 0
        for (k in closed.indices) {
            val seg = closed[k]
            val nextStart = closed.getOrNull(k + 1)?.startMs
            val mine = ArrayList<CaptionWord>()
            // a word belongs to a closed segment when it starts before the segment's end (a later
            // word starts after the previous one ended; start times only jitter by tens of ms)
            while (i < words.size && (nextStart == null || words[i].startMs < nextStart - TOLERANCE_MS) &&
                words[i].startMs < seg.endMs
            ) {
                // a word the recognizer inserted before or between segments joins the next one:
                // never dropped
                mine += words[i]
                i++
            }
            if (mine.isNotEmpty() && mine.joinToText() != seg.text) {
                revisions++
                val revised = seg.copy(
                    words = mine,
                    version = seg.version + 1,
                    state = State.STABLE_PARTIAL,
                )
                closed[k] = revised
                changed += revised
            }
        }
        // 2. the open words after the last closed segment
        val lastEnd = closed.lastOrNull()?.endMs
        var open = words.drop(i).filter { lastEnd == null || it.startMs >= lastEnd }
        while (open.isNotEmpty()) {
            val cut = cutIndex(open, processedMs) ?: break
            val seg = Segment(nextId++, open.subList(0, cut + 1).toList())
            closed += seg
            changed += seg
            open = open.drop(cut + 1)
        }
        return changed
    }

    /** The words of [open] up to the returned index form a segment; null: keep waiting. */
    private fun cutIndex(open: List<CaptionWord>, processedMs: Long): Int? {
        val n = open.size
        // punctuation and pauses, in order
        for (k in 0 until n) {
            val words = k + 1
            if (SentenceStabilizer.endsSentence(open[k].text) && words >= minPunctuationWords) return k
            if (SentenceStabilizer.endsClause(open[k].text) && words >= minWords) return k
            val next = open.getOrNull(k + 1)
            if (next != null && next.startMs - open[k].endMs >= pauseMs && words >= minPunctuationWords) return k
            if (words >= maxWords) return bestCut(open, maxWords)
        }
        val span = open.last().endMs - open.first().startMs
        if (span >= windowMs && n >= minPunctuationWords) return bestCut(open, n)
        // the speaker paused after the last word
        if (processedMs != Long.MIN_VALUE && processedMs - maxOf(open.last().endMs, lastHeard) >= pauseMs) return n - 1
        return null
    }

    /** Best end index among the first [limit] words: a clause mark, else the longest gap, else the target. */
    private fun bestCut(open: List<CaptionWord>, limit: Int): Int {
        val last = minOf(limit, open.size) - 1
        val from = minOf(minWords, last + 1) - 1
        for (k in last downTo from) {
            if (SentenceStabilizer.endsClause(open[k].text) || SentenceStabilizer.endsSentence(open[k].text)) return k
        }
        var best = -1
        var bestGap = GAP_WORTH_CUTTING_MS
        for (k in from until last) {
            val gap = open[k + 1].startMs - open[k].endMs
            if (gap > bestGap) {
                bestGap = gap
                best = k
            }
        }
        if (best >= 0) return best
        return minOf(targetWords, last + 1) - 1
    }

    /**
     * A final sentence ([finalWords]) was committed: the provisional segments it covers are
     * handed over and forgotten (the final replaces them on screen).
     */
    fun reconcile(finalWords: List<CaptionWord>): Reconciliation {
        if (finalWords.isEmpty()) return Reconciliation(emptyList(), false)
        val start = finalWords.first().startMs - TOLERANCE_MS
        val end = finalWords.last().endMs + TOLERANCE_MS
        val covered = closed.filter { seg ->
            val inside = seg.words.count { it.startMs in start..end }
            inside * 2 >= seg.words.size || seg.endMs <= end
        }
        closed.removeAll(covered.toSet())
        val exact = covered.size == 1 && covered[0].text == finalWords.joinToText()
        return Reconciliation(
            covered.map { it.copy(state = State.FINAL_COMMITTED) },
            exact,
        )
    }

    private fun clean(words: List<CaptionWord>): List<CaptionWord> {
        val sorted = words.filter { it.text.isNotBlank() }.sortedBy { it.startMs }
        val out = ArrayList<CaptionWord>(sorted.size)
        for (w in sorted) {
            val prev = out.lastOrNull()
            if (prev != null && prev.text == w.text && kotlin.math.abs(prev.startMs - w.startMs) <= SAME_WORD_MS) {
                duplicatesDropped++
                continue
            }
            out += w
        }
        return out
    }

    companion object {
        /** Start times jitter between partial results (tinyasr re-times words by ~40 ms). */
        const val TOLERANCE_MS = 120L
        private const val SAME_WORD_MS = 60L
        private const val GAP_WORTH_CUTTING_MS = 150L

        fun List<CaptionWord>.joinToText(): String {
            val sb = StringBuilder()
            for (w in this) {
                if (sb.isNotEmpty() && !w.join) sb.append(' ')
                sb.append(w.text)
            }
            return sb.toString()
        }
    }
}
