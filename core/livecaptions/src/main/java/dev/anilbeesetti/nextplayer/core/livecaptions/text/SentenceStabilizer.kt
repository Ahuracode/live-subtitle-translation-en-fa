package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord

/**
 * Groups committed (final) words into sentences, the unit that is translated. Only final words go
 * into a sentence; streaming partials are shown as a draft (and may be translated speculatively by
 * the engine), but a sentence is built from committed words only.
 *
 * A sentence closes at sentence-final punctuation, at an end-of-turn from the recognizer, at a
 * pause between words (also when no next word arrives: see [onSilence]), at a clause boundary
 * once it is long enough, or when it grows too long (then preferably at the last comma), which
 * bounds caption latency and translation input (Marian accepts at most 128 tokens).
 */
class SentenceStabilizer(
    /** A pause longer than this between words (or after the last word) closes the sentence. */
    private val maxGapMs: Long = DEFAULT_MAX_GAP_MS,
    /** A sentence longer than this is split, at its last clause boundary when there is one. */
    private val maxSentenceMs: Long = DEFAULT_MAX_SENTENCE_MS,
    /** A sentence with this many words is split, at its last clause boundary when there is one. */
    private val maxWords: Int = DEFAULT_MAX_WORDS,
    /** A sentence with at least this many words closes at the next clause boundary (, ; :). */
    private val clauseCommitWords: Int = DEFAULT_CLAUSE_COMMIT_WORDS,
) {
    private val pending = ArrayList<CaptionWord>()

    val pendingWords: List<CaptionWord> get() = pending

    fun reset() = pending.clear()

    /** Adds final words; returns the sentences they completed (in order). */
    fun onCommitted(words: List<CaptionWord>): List<List<CaptionWord>> {
        val out = ArrayList<List<CaptionWord>>()
        for (w in words) {
            if (w.text.isBlank()) continue
            val last = pending.lastOrNull()
            if (last != null && w.startMs - last.endMs > maxGapMs) flushTo(out)
            pending += w
            when {
                endsSentence(w.text) -> flushTo(out)

                pending.size >= clauseCommitWords && endsClause(w.text) -> flushTo(out)

                pending.size >= maxWords ||
                    pending.last().endMs - pending.first().startMs >= maxSentenceMs ->
                    splitLong(out)
            }
        }
        return out
    }

    /**
     * The recognizer has processed audio up to [processedMs] (media time) and is not in the
     * middle of a word: when the last committed word ended more than [maxGapMs] before,
     * the speaker paused and the sentence is closed without waiting for the next word or the
     * recognizer's end-of-turn.
     */
    fun onSilence(processedMs: Long): List<CaptionWord>? {
        val last = pending.lastOrNull() ?: return null
        return if (processedMs - last.endMs > maxGapMs) flush() else null
    }

    /** End of turn (tinyasr "eou" with p > 0.5), stream end or seek: close what is pending. */
    fun flush(): List<CaptionWord>? = if (pending.isEmpty()) {
        null
    } else {
        pending.toList().also {
            pending.clear()
        }
    }

    private fun flushTo(out: MutableList<List<CaptionWord>>) {
        flush()?.let { out += it }
    }

    private fun splitLong(out: MutableList<List<CaptionWord>>) {
        // close at the last clause boundary (not too close to the start) when there is one
        val cut = (pending.size - 2 downTo pending.size / 3).firstOrNull { i ->
            endsClause(pending[i].text)
        }
        if (cut == null) {
            flushTo(out)
        } else {
            out += pending.subList(
                0,
                cut + 1,
            ).toList()
            val rest = pending.subList(
                cut + 1,
                pending.size,
            ).toList()
            pending.clear()
            pending.addAll(rest)
        }
    }

    companion object {
        /** Was 1 200 ms: a speaker's pause of ~0.65 s already ends a thought in most speech. */
        const val DEFAULT_MAX_GAP_MS = 650L

        /** Was 8 000 ms. */
        const val DEFAULT_MAX_SENTENCE_MS = 5_000L

        /** Was 28. */
        const val DEFAULT_MAX_WORDS = 18

        const val DEFAULT_CLAUSE_COMMIT_WORDS = 10

        private val ABBREVIATIONS = setOf(
            "mr.",
            "mrs.",
            "ms.",
            "dr.",
            "prof.",
            "st.",
            "jr.",
            "sr.",
            "vs.",
            "etc.",
            "e.g.",
            "i.e.",
            "u.s.",
            "a.m.",
            "p.m.",
            "inc.",
            "ltd.",
            "co.",
            "corp.",
            "mt.",
            "approx.",
            "no.",
        )

        fun endsSentence(word: String): Boolean {
            val t = word.trimEnd(
                '"',
                '\'',
                ')',
                '»',
                '”',
                '’',
            )
            if (t.isEmpty()) return false
            if (t.lowercase() in ABBREVIATIONS) return false
            return when (t.last()) {
                '.', '?', '!', '؟', '…' -> true
                else -> false
            }
        }

        fun endsClause(word: String): Boolean {
            val t = word.trimEnd(
                '"',
                '\'',
                ')',
            )
            return t.endsWith(',') || t.endsWith('،') || t.endsWith(';') || t.endsWith('؛') ||
                t.endsWith(':')
        }
    }
}
