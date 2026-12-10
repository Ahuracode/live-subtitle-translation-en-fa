package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceStabilizerTest {
    private fun words(text: String, start: Long = 0, step: Long = 300) =
        text.split(' ').mapIndexed { i, t ->
            CaptionWord(
                t,
                start + i * step,
                start + i * step + 250,
            )
        }

    @Test
    fun closesAtSentencePunctuation() {
        val s = SentenceStabilizer()
        val out = s.onCommitted(words("The experiment was successful, but we need more data. And"))
        assertEquals(
            1,
            out.size,
        )
        assertEquals(
            "The experiment was successful, but we need more data.",
            out[0].joinToCaptionText(),
        )
        assertEquals(
            listOf("And"),
            s.pendingWords.map { it.text },
        )
    }

    @Test
    fun doesNotCloseAfterAbbreviation() {
        assertFalse(SentenceStabilizer.endsSentence("Mr."))
        assertTrue(SentenceStabilizer.endsSentence("چطوری؟"))
        assertTrue(SentenceStabilizer.endsSentence("done.\""))
    }

    @Test
    fun closesAtLongPause() {
        val s = SentenceStabilizer(maxGapMs = 1_000)
        val out = s.onCommitted(
            words(
                "so we went",
                0,
            ) + words(
                "later that day",
                5_000,
            ),
        )
        assertEquals(
            listOf("so we went"),
            out.map { it.joinToCaptionText() },
        )
    }

    @Test
    fun splitsLongSentenceAtComma() {
        val s = SentenceStabilizer(maxWords = 8)
        val out = s.onCommitted(words("one two three four, five six seven eight nine"))
        assertEquals(
            "one two three four,",
            out[0].joinToCaptionText(),
        )
        assertEquals(
            listOf(
                "five",
                "six",
                "seven",
                "eight",
                "nine",
            ),
            s.pendingWords.map {
                it.text
            },
        )
    }

    @Test
    fun closesAtClauseBoundaryOnceLongEnough() {
        val s = SentenceStabilizer(clauseCommitWords = 4)
        val out = s.onCommitted(words("so, when we got there, the door was locked and"))
        // "so," is too short to stand alone; "there," closes the first clause
        assertEquals(
            listOf("so, when we got there,"),
            out.map { it.joinToCaptionText() },
        )
        assertEquals(
            "the door was locked and",
            s.pendingWords.joinToCaptionText(),
        )
    }

    @Test
    fun silenceAfterTheLastWordClosesTheSentence() {
        val s = SentenceStabilizer(maxGapMs = 600)
        s.onCommitted(words("we should go now"))
        val lastEnd = s.pendingWords.last().endMs
        assertEquals(
            null,
            s.onSilence(lastEnd + 600),
        )
        assertEquals(
            "we should go now",
            s.onSilence(lastEnd + 601)?.joinToCaptionText(),
        )
        assertTrue(s.pendingWords.isEmpty())
        assertEquals(
            null,
            s.onSilence(lastEnd + 5_000),
        )
    }

    @Test
    fun defaultsCloseSentencesSoonerThanBefore() {
        val s = SentenceStabilizer()
        // 0.7 s pause between words: closed by the default gap (was 1.2 s)
        val out = s.onCommitted(
            words(
                "first part",
                0,
            ) + words(
                "second part",
                1_250,
            ),
        )
        assertEquals(
            listOf("first part"),
            out.map { it.joinToCaptionText() },
        )
        // a run without punctuation is cut at 18 words at the latest (was 28)
        val long = SentenceStabilizer()
        val cut = long.onCommitted(
            words(
                (1..20).joinToString(" ") { "w$it" },
                step = 200,
            ),
        )
        assertEquals(
            18,
            cut.single().size,
        )
    }

    @Test
    fun wordsAreNeitherLostNorDuplicatedAcrossSplits() {
        val s = SentenceStabilizer(
            maxWords = 6,
            clauseCommitWords = 3,
        )
        val input = words("a b, c d e f g, h i j k l m n. o p")
        val out = s.onCommitted(input) + listOfNotNull(s.flush())
        assertEquals(
            input.map { it.text },
            out.flatten().map { it.text },
        )
    }

    @Test
    fun joinFlagAttachesWords() {
        val ws = listOf(
            CaptionWord(
                "می",
                0,
                1,
            ),
            CaptionWord(
                "\u200Cخواهم",
                1,
                2,
                join = true,
            ),
        )
        assertEquals(
            "می\u200Cخواهم",
            ws.joinToCaptionText(),
        )
    }
}
