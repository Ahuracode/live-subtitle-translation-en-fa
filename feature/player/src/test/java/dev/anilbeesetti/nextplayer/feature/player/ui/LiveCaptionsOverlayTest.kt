package dev.anilbeesetti.nextplayer.feature.player.ui

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment
import dev.anilbeesetti.nextplayer.core.model.LiveCaptionsDisplayMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCaptionsOverlayTest {
    private fun segment(
        text: String,
        language: CaptionLanguage,
        translation: String? = null,
        status: SegmentStatus = SegmentStatus.DONE,
    ) = SubtitleSegment(
        id = 1,
        originalText = text,
        translatedText = translation,
        startTimeMs = 0,
        endTimeMs = 1_000,
        language = language,
        confidence = 0.9f,
        status = status,
        words = emptyList(),
        isFinal = true,
    )

    @Test
    fun dualShowsEnglishLtrThenPersianRtl() {
        val lines = captionLines(
            segment(
                "Hello.",
                CaptionLanguage.ENGLISH,
                "سلام.",
            ),
            LiveCaptionsDisplayMode.DUAL,
        )
        assertEquals(
            listOf(
                false,
                true,
            ),
            lines.map { it.rtl },
        )
        assertEquals(
            "Hello.",
            lines[0].text,
        )
    }

    @Test
    fun persianModeWaitsForTranslationOfEnglish() {
        val pending = segment(
            "Hello.",
            CaptionLanguage.ENGLISH,
            status = SegmentStatus.TRANSLATING,
        )
        assertTrue(
            captionLines(
                pending,
                LiveCaptionsDisplayMode.PERSIAN,
            ).isEmpty(),
        )
        val skipped = pending.copy(status = SegmentStatus.TRANSLATION_SKIPPED)
        assertEquals(
            "Hello.",
            captionLines(
                skipped,
                LiveCaptionsDisplayMode.PERSIAN,
            ).single().text,
        )
    }

    @Test
    fun persianSpeechIsShownAsIsInPersianMode() {
        val lines = captionLines(
            segment(
                "ساعت 7:30 است.",
                CaptionLanguage.PERSIAN,
            ),
            LiveCaptionsDisplayMode.PERSIAN,
        )
        assertEquals(
            1,
            lines.size,
        )
        assertTrue(lines[0].rtl)
        assertEquals(
            "ساعت \u20667:30\u2069 است.",
            lines[0].text,
        )
    }

    @Test
    fun unknownLanguageIsShownUntranslated() {
        val lines = captionLines(
            segment(
                "Bonjour.",
                CaptionLanguage.UNKNOWN,
            ),
            LiveCaptionsDisplayMode.PERSIAN,
        )
        assertEquals(
            "Bonjour.",
            lines.single().text,
        )
    }
}
