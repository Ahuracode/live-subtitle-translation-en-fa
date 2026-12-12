package dev.anilbeesetti.nextplayer.feature.player.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackEventLoggerTest {

    @Test
    fun mediaIsDescribedWithoutItsPathUnlessDetailed() {
        val uri = "content://media/external/video/media/Holiday%20Trip.MKV?x=1"
        val short = PlaybackEventLogger.describeMedia(
            uri,
            "video/x-matroska",
            detailed = false,
        )
        assertEquals(
            "content .mkv (video/x-matroska)",
            short,
        )
        assertFalse(short.contains("Holiday"))

        val full = PlaybackEventLogger.describeMedia(
            uri,
            null,
            detailed = true,
        )
        assertTrue(full.contains("uri=$uri"))
    }

    @Test
    fun mediaWithoutExtensionSaysSo() {
        assertEquals(
            "content (no extension)",
            PlaybackEventLogger.describeMedia(
                "content://media/external/video/media/42",
                null,
                false,
            ),
        )
    }
}
