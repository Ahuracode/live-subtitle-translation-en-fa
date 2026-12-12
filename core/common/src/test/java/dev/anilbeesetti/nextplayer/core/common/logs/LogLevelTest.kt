package dev.anilbeesetti.nextplayer.core.common.logs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogLevelTest {

    @Test
    fun withoutDetailedLoggingOnlyInfoAndAboveAreKept() {
        assertFalse(
            LogLevel.isLoggable(
                'V',
                detailed = false,
            ),
        )
        assertFalse(
            LogLevel.isLoggable(
                'D',
                detailed = false,
            ),
        )
        assertTrue(
            LogLevel.isLoggable(
                'I',
                detailed = false,
            ),
        )
        assertTrue(
            LogLevel.isLoggable(
                'W',
                detailed = false,
            ),
        )
        assertTrue(
            LogLevel.isLoggable(
                'E',
                detailed = false,
            ),
        )
        assertTrue(
            LogLevel.isLoggable(
                'F',
                detailed = false,
            ),
        )
    }

    @Test
    fun detailedLoggingKeepsEveryLevel() {
        "VDIWEFA".forEach { level ->
            assertTrue(
                LogLevel.isLoggable(
                    level,
                    detailed = true,
                ),
            )
        }
    }

    @Test
    fun levelsAreOrdered() {
        assertTrue(LogLevel.rank('V') < LogLevel.rank('D'))
        assertTrue(LogLevel.rank('D') < LogLevel.rank('I'))
        assertTrue(LogLevel.rank('I') < LogLevel.rank('W'))
        assertTrue(LogLevel.rank('W') < LogLevel.rank('E'))
    }
}
