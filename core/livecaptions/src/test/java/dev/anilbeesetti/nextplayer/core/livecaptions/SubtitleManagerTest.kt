package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleManagerTest {
    private fun seg(id: Long, start: Long, end: Long, gen: Int, availableAt: Long = end) =
        SubtitleSegment(
            id = id,
            originalText = "s$id",
            translatedText = null,
            startTimeMs = start,
            endTimeMs = end,
            language = CaptionLanguage.ENGLISH,
            confidence = 1f,
            status = SegmentStatus.DONE,
            words = emptyList(),
            isFinal = true,
            availableAtMs = availableAt,
            generation = gen,
        )

    @Test
    fun rejectsResultsFromBeforeASeek() {
        val m = SubtitleManager()
        val old = m.generation
        m.newGeneration()
        assertFalse(
            m.upsert(
                seg(
                    1,
                    0,
                    1_000,
                    old,
                ),
            ),
        )
        assertEquals(
            0,
            m.current().finals.size,
        )
    }

    @Test
    fun showsCaptionByMediaPosition() {
        val m = SubtitleManager()
        val g = m.generation
        m.upsert(
            seg(
                1,
                1_000,
                2_000,
                g,
            ),
        )
        m.upsert(
            seg(
                2,
                5_000,
                6_000,
                g,
            ),
        )
        val snap = m.current()
        assertNull(
            CaptionTimeline.visibleAt(
                snap,
                500,
            ),
        )
        assertEquals(
            1L,
            CaptionTimeline.visibleAt(
                snap,
                1_500,
            )?.id,
        )
        assertEquals(
            1L,
            CaptionTimeline.visibleAt(
                snap,
                2_000 + CaptionTimeline.HOLD_MS,
            )?.id,
        )
        assertNull(
            CaptionTimeline.visibleAt(
                snap,
                4_500,
            ),
        )
        assertEquals(
            2L,
            CaptionTimeline.visibleAt(
                snap,
                5_200,
            )?.id,
        )
    }

    @Test
    fun lateCaptionStaysForHoldTimeAfterArrival() {
        val m = SubtitleManager()
        m.upsert(
            seg(
                1,
                1_000,
                2_000,
                m.generation,
                availableAt = 4_000,
            ),
        )
        assertEquals(
            1L,
            CaptionTimeline.visibleAt(
                m.current(),
                5_000,
            )?.id,
        )
        assertNull(
            CaptionTimeline.visibleAt(
                m.current(),
                4_000 + CaptionTimeline.HOLD_MS + 1,
            ),
        )
    }

    @Test
    fun finalsSurviveSeekButClearOnNewItem() {
        val m = SubtitleManager()
        m.upsert(
            seg(
                1,
                1_000,
                2_000,
                m.generation,
            ),
        )
        m.newGeneration()
        assertEquals(
            1,
            m.current().finals.size,
        )
        m.clear()
        assertEquals(
            0,
            m.current().finals.size,
        )
    }

    @Test
    fun replaceIfPresentNeverBringsBackARemovedSegment() {
        val m = SubtitleManager()
        val g = m.generation
        m.upsert(
            seg(
                1,
                0,
                1_000,
                g,
            ).copy(status = SegmentStatus.TRANSLATING),
        )
        // a re-recognition of the same audio replaced it
        m.upsert(
            seg(
                2,
                0,
                1_000,
                g,
            ),
        )
        assertFalse(
            m.replaceIfPresent(
                seg(
                    1,
                    0,
                    1_000,
                    g,
                ).copy(translatedText = "late"),
            ),
        )
        assertEquals(
            listOf(2L),
            m.current().finals.map { it.id },
        )
        // a translation of a segment that is still there is applied
        assertTrue(
            m.replaceIfPresent(
                seg(
                    2,
                    0,
                    1_000,
                    g,
                ).copy(translatedText = "ok"),
            ),
        )
        assertEquals(
            "ok",
            m.current().finals.single().translatedText,
        )
        m.clear()
        assertFalse(
            m.replaceIfPresent(
                seg(
                    2,
                    0,
                    1_000,
                    m.generation,
                ),
            ),
        )
        assertTrue(m.current().finals.isEmpty())
    }
}
