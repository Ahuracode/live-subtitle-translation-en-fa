package dev.anilbeesetti.nextplayer.core.livecaptions.log

import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger.Event
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger.Level
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionsLoggerTest {
    private class Line(
        val level: Level,
        val tag: String,
        val message: String,
        val error: Throwable?,
    )

    private val lines = ArrayList<Line>()
    private val log = CaptionsLogger { level, tag, message, error ->
        lines += Line(
            level,
            tag,
            message,
            error,
        )
    }

    @Test
    fun debugLinesAreOnlyEmittedAndBuiltWhenVerbose() {
        var built = 0
        log.d(Stage.ASR) {
            built++
            "hidden"
        }
        log.i(
            Stage.ASR,
            "shown",
        )
        assertEquals(
            0,
            built,
        )
        log.verbose = true
        log.d(Stage.ASR) {
            built++
            "now shown"
        }
        assertEquals(
            1,
            built,
        )
        assertEquals(
            listOf(
                "shown",
                "now shown",
            ),
            lines.map { it.message },
        )
        assertEquals(
            listOf(
                Level.INFO,
                Level.DEBUG,
            ),
            lines.map { it.level },
        )
    }

    @Test
    fun linesCarryStageTagPositionEpochSessionAndError() {
        val error = IllegalStateException("boom")
        log.positionMs = 12_345
        log.epoch = 2
        log.session = 7
        log.e(
            Stage.TRANSLATOR,
            "translator load failed",
            error,
        )
        val line = lines.single()
        assertEquals(
            "LiveCaptions/TRANSLATOR",
            line.tag,
        )
        assertEquals(
            "[pos=12.3s ep=2 sess=7] translator load failed",
            line.message,
        )
        assertSame(
            error,
            line.error,
        )
    }

    @Test
    fun eventsStartWithTheirStableId() {
        log.event(
            Level.WARN,
            Event.TRANSLATION_DROPPED,
            "final #3 reason=queue-full",
        )
        val line = lines.single()
        assertEquals(
            "LiveCaptions/TRANSLATOR",
            line.tag,
        )
        assertTrue(line.message.startsWith("TRANSLATION_DROPPED final #3"))
    }

    @Test
    fun frequentEventsAreOnlyBuiltWhenVerbose() {
        var built = 0
        log.eventV(Event.ASR_PARTIAL) {
            built++
            "partial"
        }
        assertEquals(
            0,
            built,
        )
        assertTrue(lines.isEmpty())
    }

    @Test
    fun captionTextIsOnlyLoggedWhenVerbose() {
        assertEquals(
            "<5 chars>",
            log.text("hello"),
        )
        log.verbose = true
        assertEquals(
            "\"hello\"",
            log.text("hello"),
        )
    }

    @Test
    fun aThrowingSinkNeverBreaksTheCaller() {
        val broken = CaptionsLogger { _, _, _, _ -> error("sink down") }
        broken.i(
            Stage.APP,
            "still fine",
        )
    }
}
