package dev.anilbeesetti.nextplayer.core.common.logs

import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class LogLineFormatTest {

    private val format = LogLineFormat(TimeZone.getTimeZone("Asia/Tehran"))

    @Test
    fun lineHasIsoTimeWithMillisAndZoneLevelThreadIdsTagAndMessage() {
        val line = format.format(
            AppLog.Entry(
                // 2026-12-12T00:05:01.042Z
                timeMs = 1_797_033_901_042L,
                level = 'W',
                tag = "Player",
                message = "decoder fell back",
                thread = "main",
                pid = 1234,
                tid = 5678,
            ),
        )
        assertEquals(
            "2026-12-12T03:35:01.042+03:30 W [main] 1234/5678 Player: decoder fell back",
            line,
        )
    }

    @Test
    fun stackTraceFollowsOnIndentedLines() {
        val line = format.format(
            AppLog.Entry(
                timeMs = 0,
                level = 'E',
                tag = "T",
                message = "boom",
                stack = "java.lang.IllegalStateException: x\n\tat a.b(C.kt:1)\n",
                thread = "worker",
            ),
        )
        val lines = line.lines()
        assertEquals(
            3,
            lines.size,
        )
        assertEquals(
            "\tjava.lang.IllegalStateException: x",
            lines[1],
        )
        assertEquals(
            "\tat a.b(C.kt:1)",
            lines[2],
        )
    }
}
