package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord
import org.junit.Assert.assertEquals
import org.junit.Test

class WordDeduplicatorTest {
    private fun w(text: String, start: Long, end: Long) = CaptionWord(
        text,
        start,
        end,
    )

    @Test
    fun dropsWordsAlreadyCoveredInTime() {
        val prev = listOf(
            w(
                "we",
                0,
                200,
            ),
            w(
                "need",
                250,
                500,
            ),
            w(
                "data.",
                550,
                900,
            ),
        )
        val incoming = listOf(
            w(
                "data.",
                560,
                890,
            ),
            w(
                "Next",
                1_200,
                1_400,
            ),
        )
        assertEquals(
            listOf("Next"),
            WordDeduplicator.dedupe(
                prev,
                incoming,
            ).map { it.text },
        )
    }

    @Test
    fun dropsRepeatedTextEvenWhenTimingsDrift() {
        val prev = listOf(
            w(
                "the",
                0,
                100,
            ),
            w(
                "quick",
                120,
                300,
            ),
            w(
                "brown",
                320,
                500,
            ),
        )
        // second pass timed the overlap later than the first
        val incoming = listOf(
            w(
                "Quick",
                700,
                800,
            ),
            w(
                "brown,",
                820,
                950,
            ),
            w(
                "fox",
                960,
                1_100,
            ),
        )
        assertEquals(
            listOf("fox"),
            WordDeduplicator.dedupe(
                prev,
                incoming,
            ).map { it.text },
        )
    }

    @Test
    fun keepsGenuinelyNewWords() {
        val prev = listOf(
            w(
                "hello",
                0,
                300,
            ),
        )
        val incoming = listOf(
            w(
                "hello",
                5_000,
                5_300,
            ),
        )
        assertEquals(
            1,
            WordDeduplicator.dedupe(
                prev,
                incoming,
            ).size,
        )
    }
}
