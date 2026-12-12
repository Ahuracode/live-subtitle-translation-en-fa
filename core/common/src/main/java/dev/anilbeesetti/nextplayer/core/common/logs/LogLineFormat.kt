package dev.anilbeesetti.nextplayer.core.common.logs

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The line format of the persistent log file:
 *
 * `2026-12-12T03:35:01.123+03:30 I [main] 1234/1234 Tag: message`
 *
 * followed by the stack trace (if any) on the next lines, each indented by a tab. Not thread
 * safe: the log writer owns one instance on its own thread.
 */
class LogLineFormat(timeZone: TimeZone = TimeZone.getDefault()) {

    private val timestamp = SimpleDateFormat(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        Locale.US,
    ).apply { this.timeZone = timeZone }

    fun format(entry: AppLog.Entry): String = buildString {
        append(timestamp.format(Date(entry.timeMs)))
        append(' ')
        append(entry.level)
        append(" [")
        append(entry.thread)
        append("] ")
        append(entry.pid)
        append('/')
        append(entry.tid)
        append(' ')
        append(entry.tag)
        append(": ")
        append(entry.message)
        val stack = entry.stack
        if (!stack.isNullOrBlank()) {
            stack.trimEnd().lineSequence().forEach { line ->
                append('\n')
                append('\t')
                append(line.trimStart('\t'))
            }
        }
    }
}
