package dev.anilbeesetti.nextplayer.feature.player.ui

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveCaptionsOverlayTest {
    private fun segment(
        text: String,
        translation: String? = null,
        status: SegmentStatus = SegmentStatus.DONE,
    ) = SubtitleSegment(
        id = 1,
        originalText = text,
        translatedText = translation,
        startTimeMs = 0,
        endTimeMs = 1_000,
        language = CaptionLanguage.ENGLISH,
        confidence = 1f,
        status = status,
        words = emptyList(),
        isFinal = true,
    )

    @Test
    fun onlyThePersianTranslationIsShown() {
        val line = captionLine(
            segment(
                "It is 7:30.",
                "ساعت 7:30 است.",
            ),
        )
        assertEquals(
            CaptionLine(
                "ساعت \u20667:30\u2069 است.",
                pending = false,
            ),
            line,
        )
    }

    @Test
    fun englishIsNeverShownWhileTheTranslationIsPending() {
        // the English sentence is being recognized: nothing to show yet
        assertNull(
            captionLine(
                segment(
                    "We should",
                    status = SegmentStatus.PARTIAL,
                ).copy(isFinal = false),
            ),
        )
        // final, waiting for its translation
        assertNull(
            captionLine(
                segment(
                    "Hello.",
                    status = SegmentStatus.TRANSLATING,
                ),
            ),
        )
        assertNull(
            captionLine(
                segment(
                    "Hello.",
                    "  ",
                    status = SegmentStatus.TRANSLATING,
                ),
            ),
        )
    }

    @Test
    fun aFailedOrSkippedTranslationShowsNoEnglishButKeepsItsDraftPersian() {
        assertNull(
            captionLine(
                segment(
                    "Hello.",
                    status = SegmentStatus.TRANSLATION_SKIPPED,
                ),
            ),
        )
        // a skipped sentence keeps the draft translation it showed, still as pending
        assertEquals(
            true,
            captionLine(
                segment(
                    "We should go now.",
                    "باید برویم",
                    status = SegmentStatus.TRANSLATION_SKIPPED,
                ),
            )?.pending,
        )
    }

    @Test
    fun aSpeculativeDraftTranslationIsShownAsPending() {
        val draft = segment(
            "We should go",
            "باید برویم",
            status = SegmentStatus.PARTIAL,
        ).copy(isFinal = false)
        assertEquals(
            true,
            captionLine(draft)?.pending,
        )
        // a final sentence still showing its speculative translation
        assertEquals(
            true,
            captionLine(
                draft.copy(
                    status = SegmentStatus.TRANSLATING,
                    isFinal = true,
                ),
            )?.pending,
        )
        assertEquals(
            false,
            captionLine(
                draft.copy(
                    status = SegmentStatus.DONE,
                    isFinal = true,
                ),
            )?.pending,
        )
    }
}
