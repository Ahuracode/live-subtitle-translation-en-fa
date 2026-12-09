package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord

/**
 * Groups committed (final) words into sentences, the unit that is translated. Only final words go
 * into a sentence; streaming partials are shown as a draft but never translated.
 *
 * A sentence closes at sentence-final punctuation, at an end-of-turn from the recognizer, at a long
 * pause between words, or when it grows too long (then preferably at the last comma), which bounds
 * caption length and translation input (Marian accepts at most 128 tokens).
 */
class SentenceStabilizer(
    private val maxGapMs: Long = 1_200,
    private val maxSentenceMs: Long = 8_000,
    private val maxWords: Int = 28,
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

                pending.size >= maxWords ||
                    pending.last().endMs - pending.first().startMs >= maxSentenceMs ->
                    splitLong(out)
            }
        }
        return out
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
