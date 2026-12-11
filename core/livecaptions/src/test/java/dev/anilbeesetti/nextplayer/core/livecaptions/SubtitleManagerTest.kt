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

    private fun draft(start: Long, gen: Int) = seg(
        LiveCaptionsEngine.DRAFT_ID,
        start,
        start + 1_000,
        gen,
    ).copy(
        status = SegmentStatus.PARTIAL,
        isFinal = false,
    )

    @Test
    fun aLateSpeculativeTranslationNeverReplacesANewerOne() {
        val m = SubtitleManager()
        val gen = m.generation
        m.setDraft(
            draft(
                0,
                gen,
            ),
        )
        assertTrue(
            m.setDraftTranslation(
                SubtitleManager.DraftTranslation(
                    2,
                    gen,
                    0,
                    "newer",
                ),
            ),
        )
        assertFalse(
            m.setDraftTranslation(
                SubtitleManager.DraftTranslation(
                    1,
                    gen,
                    0,
                    "older",
                ),
            ),
        )
        assertEquals(
            "newer",
            m.current().draft?.translatedText,
        )
        // the draft grows (same sentence): it keeps the translation until a newer one arrives
        m.setDraft(
            draft(
                0,
                gen,
            ).copy(endTimeMs = 2_000),
        )
        assertEquals(
            "newer",
            m.current().draft?.translatedText,
        )
    }

    @Test
    fun aSpeculativeTranslationFromBeforeASeekOrForAnotherSentenceIsNotShown() {
        val m = SubtitleManager()
        val old = m.generation
        m.newGeneration()
        val gen = m.generation
        m.setDraft(
            draft(
                5_000,
                gen,
            ),
        )
        assertFalse(
            m.setDraftTranslation(
                SubtitleManager.DraftTranslation(
                    1,
                    old,
                    5_000,
                    "x",
                ),
            ),
        )
        assertTrue(
            m.setDraftTranslation(
                SubtitleManager.DraftTranslation(
                    2,
                    gen,
                    0,
                    "other",
                ),
            ),
        )
        assertNull(m.current().draft?.translatedText)
    }

    @Test
    fun persianAtNeverPicksASegmentWithoutPersianText() {
        val final = seg(
            1,
            0,
            1_000,
            0,
        ).copy(translatedText = "سلام.")
        val untranslated = seg(
            2,
            1_500,
            2_500,
            0,
        ).copy(status = SegmentStatus.TRANSLATING)
        val skipped = seg(
            3,
            4_000,
            5_000,
            0,
        ).copy(
            translatedText = "باید",
            status = SegmentStatus.TRANSLATION_SKIPPED,
        )
        val englishDraft = draft(
            6_000,
            0,
        )
        val snapshot = CaptionSnapshot(
            listOf(
                final,
                untranslated,
                skipped,
            ),
            englishDraft,
        )
        // the English sentence after it does not replace the previous Persian line
        assertEquals(
            1L,
            CaptionTimeline.persianAt(
                snapshot,
                1_600,
            )?.id,
        )
        // a final whose own translation was skipped still shows the draft Persian it kept
        // (failures must not erase Persian already on screen), also while the untranslated
        // English draft after it plays
        assertEquals(
            3L,
            CaptionTimeline.persianAt(
                snapshot,
                4_500,
            )?.id,
        )
        assertEquals(
            3L,
            CaptionTimeline.persianAt(
                snapshot,
                6_500,
            )?.id,
        )
        // after its hold time nothing Persian is left: the reason is logged
        assertNull(
            CaptionTimeline.persianAt(
                snapshot,
                7_500,
            ),
        )
        assertEquals(
            "draft not translated yet",
            CaptionTimeline.hiddenReason(
                snapshot,
                7_500,
            ),
        )
        // once the draft has a Persian translation it is shown
        assertEquals(
            LiveCaptionsEngine.DRAFT_ID,
            CaptionTimeline.persianAt(
                snapshot.copy(draft = englishDraft.copy(translatedText = "باید برویم")),
                6_500,
            )?.id,
        )
    }
}
