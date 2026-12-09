package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlapDeduplicatorTest {
    private fun w(text: String, start: Long, end: Long) = CaptionWord(
        text,
        start,
        end,
    )

    @Test
    fun realRepeatsAreKeptOutsideAnOverlap() {
        val d = OverlapDeduplicator()
        val committed = listOf(
            w(
                "no",
                0,
                300,
            ),
        )
        val next = listOf(
            w(
                "no",
                400,
                700,
            ),
            w(
                "no.",
                800,
                1_100,
            ),
        )
        assertEquals(
            next,
            d.onCommit(
                committed,
                next,
            ),
        )
        val very = listOf(
            w(
                "very",
                1_200,
                1_400,
            ),
            w(
                "very",
                1_450,
                1_650,
            ),
            w(
                "good.",
                1_700,
                2_000,
            ),
        )
        assertEquals(
            very,
            d.onCommit(
                committed + next,
                very,
            ),
        )
        assertEquals(
            very,
            d.onPartial(
                committed + next,
                very,
            ),
        )
    }

    @Test
    fun overlapWordsAreRemovedOnceThenRepeatsAreKeptAgain() {
        val d = OverlapDeduplicator()
        val committed = listOf(
            w(
                "we",
                0,
                200,
            ),
            w(
                "said",
                250,
                500,
            ),
        )
        d.arm(overlapEndMs = 600)
        assertTrue(d.isArmed)
        // the restarted session re-recognizes "said" from the overlap, then new words
        val first = listOf(
            w(
                "said",
                260,
                510,
            ),
            w(
                "yes",
                700,
                900,
            ),
        )
        assertEquals(
            listOf(
                w(
                    "yes",
                    700,
                    900,
                ),
            ),
            d.onCommit(
                committed,
                first,
            ),
        )
        assertFalse(d.isArmed)
        val repeat = listOf(
            w(
                "yes",
                950,
                1_150,
            ),
        )
        assertEquals(
            repeat,
            d.onCommit(
                committed + first.drop(1),
                repeat,
            ),
        )
    }

    @Test
    fun staysArmedUntilACommitReachesPastTheOverlap() {
        val d = OverlapDeduplicator()
        d.arm(overlapEndMs = 2_000)
        d.onCommit(
            listOf(
                w(
                    "a",
                    0,
                    300,
                ),
            ),
            listOf(
                w(
                    "a",
                    10,
                    290,
                ),
            ),
        )
        assertTrue(d.isArmed)
        d.onCommit(
            listOf(
                w(
                    "a",
                    0,
                    300,
                ),
            ),
            listOf(
                w(
                    "b",
                    1_900,
                    2_100,
                ),
            ),
        )
        assertFalse(d.isArmed)
    }
}
