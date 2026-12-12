package dev.anilbeesetti.nextplayer.core.common.logs

import java.io.File
import java.io.Writer

/**
 * Assembles the full log export, one plain text document:
 *
 * 1. the debug context [header] (build, device, live captions state, settings);
 * 2. every persistent log file, oldest first, so the lines read in time order;
 * 3. the crash reports;
 * 4. the logcat snapshot of the current process.
 *
 * Files are streamed into [out] rather than read into memory (the log can be ~10 MB).
 */
object LogExport {

    private const val RULE_WIDTH = 72

    fun write(
        out: Writer,
        exportedAt: String,
        header: String,
        logFiles: List<File>,
        crashReports: List<File>,
        logcat: List<String>,
    ) {
        out.write("Next Player - full diagnostic log\n")
        out.write("Exported at: $exportedAt\n")
        section(
            out,
            "1/4 DEBUG CONTEXT",
        )
        out.write(header.trimEnd())
        out.write("\n")

        section(
            out,
            "2/4 APP LOG (${logFiles.size} files, oldest first)",
        )
        if (logFiles.isEmpty()) out.write("(empty)\n")
        logFiles.forEach { file ->
            copyFile(
                out,
                file,
            )
        }

        section(
            out,
            "3/4 CRASH REPORTS (${crashReports.size})",
        )
        if (crashReports.isEmpty()) out.write("(none)\n")
        crashReports.forEach { file ->
            copyFile(
                out,
                file,
            )
        }

        section(
            out,
            "4/4 LOGCAT (current process, ${logcat.size} lines)",
        )
        if (logcat.isEmpty()) out.write("(empty)\n")
        logcat.forEach { line ->
            out.write(line)
            out.write("\n")
        }
        section(
            out,
            "END",
        )
        out.flush()
    }

    private fun section(out: Writer, title: String) {
        out.write("\n")
        out.write("=".repeat(RULE_WIDTH))
        out.write("\n== $title\n")
        out.write("=".repeat(RULE_WIDTH))
        out.write("\n")
    }

    private fun copyFile(out: Writer, file: File) {
        out.write("----- ${file.name} (${file.length()} bytes) -----\n")
        val copied = runCatching {
            file.bufferedReader(Charsets.UTF_8).use { reader -> reader.copyTo(out) }
        }
        if (copied.isFailure) {
            out.write("(could not read: ${copied.exceptionOrNull()?.message})\n")
        }
        out.write("\n")
    }
}
