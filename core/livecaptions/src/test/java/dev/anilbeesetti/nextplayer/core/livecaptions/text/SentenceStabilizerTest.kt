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
