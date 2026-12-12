package dev.anilbeesetti.nextplayer.core.common.logs

import java.io.StringWriter
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogExportTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun exportHasHeaderThenLogFilesInOrderThenCrashesThenLogcat() {
        val older = temp.newFile("app-log.1.txt").apply { writeText("OLDER LINE\n") }
        val newer = temp.newFile("app-log.txt").apply { writeText("NEWER LINE\n") }
        val crash = temp.newFile("crash-1.txt").apply { writeText("CRASH BODY\n") }
        val out = StringWriter()

        LogExport.write(
            out = out,
            exportedAt = "2026-12-12 03:35:00",
            header = "App version: 1.0 (1)\nDevice: Test",
            logFiles = listOf(
                older,
                newer,
            ),
            crashReports = listOf(crash),
            logcat = listOf("12-12 03:35:00.000 1 1 I tag: LOGCAT LINE"),
        )
        val text = out.toString()

        val order = listOf(
            "Next Player - full diagnostic log",
            "Exported at: 2026-12-12 03:35:00",
            "1/4 DEBUG CONTEXT",
            "App version: 1.0 (1)",
            "2/4 APP LOG (2 files, oldest first)",
            "----- app-log.1.txt",
            "OLDER LINE",
            "----- app-log.txt",
            "NEWER LINE",
            "3/4 CRASH REPORTS (1)",
            "CRASH BODY",
            "4/4 LOGCAT (current process, 1 lines)",
            "LOGCAT LINE",
            "== END",
        )
        var from = 0
        order.forEach { part ->
            val at = text.indexOf(
                part,
                from,
            )
            assertTrue(
                "\"$part\" missing or out of order",
                at >= 0,
            )
            from = at + part.length
        }
    }

    @Test
    fun emptySectionsSaySo() {
        val out = StringWriter()
        LogExport.write(
            out,
            "now",
            "header",
            emptyList(),
            emptyList(),
            emptyList(),
        )
        val text = out.toString()
        assertTrue(text.contains("(empty)"))
        assertTrue(text.contains("(none)"))
    }
}
