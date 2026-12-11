package dev.anilbeesetti.nextplayer.core.common.logs

import android.content.Context
import android.os.Process
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-memory diagnostic trail for the whole app.
 *
 * Android hides other apps' logs from `logcat`, and Android 10+ shows an app only a fraction of
 * its own log, so a crash that happened before the process died leaves nothing behind. Every
 * [dev.anilbeesetti.nextplayer.core.common.Logger] call is duplicated here, and [install] adds an
 * uncaught exception handler that writes a report to `filesDir/logs/crash-*.txt` before the
 * process is torn down. The System logs screen reads both.
 */
object AppLog {

    /** Directory under `filesDir` that holds crash reports. */
    const val DIRECTORY = "logs"

    private const val MAX_ENTRIES = 3000
    private const val CRASH_PREFIX = "crash-"
    private const val CRASH_TAIL_ENTRIES = 200

    data class Entry(
        val timeMs: Long,
        val level: Char,
        val tag: String,
        val message: String,
        val stack: String? = null,
    )

    private val lock = Any()
    private val buffer = ArrayDeque<Entry>()

    @Volatile
    private var installed = false

    /**
     * Records fatal exceptions and writes them to a file. Safe to call more than once; only the
     * first call installs the handler.
     */
    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                record(
                    level = 'E',
                    tag = "CRASH",
                    message = "Fatal in ${thread.name}: ${error.javaClass.name}: ${error.message}",
                    stack = error.stackTraceToString(),
                )
                writeCrashReport(
                    context = appContext,
                    thread = thread,
                    error = error,
                )
            }
            if (previous != null) {
                previous.uncaughtException(
                    thread,
                    error,
                )
            } else {
                Process.killProcess(Process.myPid())
            }
        }
    }

    fun record(level: Char, tag: String, message: String, stack: String? = null) {
        val entry = Entry(
            timeMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message,
            stack = stack,
        )
        synchronized(lock) {
            buffer.addLast(entry)
            while (buffer.size > MAX_ENTRIES) buffer.removeFirst()
        }
    }

    fun snapshot(): List<Entry> = synchronized(lock) { buffer.toList() }

    fun clear() {
        synchronized(lock) { buffer.clear() }
    }

    fun crashDirectory(context: Context): File = File(
        context.filesDir,
        DIRECTORY,
    ).apply { mkdirs() }

    fun crashReports(context: Context): List<File> {
        val reports = crashDirectory(context)
            .listFiles { file -> file.isFile && file.name.startsWith(CRASH_PREFIX) }
        return reports
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    fun deleteCrashReports(context: Context) {
        crashReports(context).forEach { file -> file.delete() }
    }

    fun formatTime(timeMs: Long): String = dateFormat(
        pattern = "HH:mm:ss.SSS",
    ).format(Date(timeMs))

    fun formatStamp(timeMs: Long): String = dateFormat(
        pattern = "yyyy-MM-dd HH:mm:ss",
    ).format(Date(timeMs))

    fun formatFileStamp(timeMs: Long): String = dateFormat(
        pattern = "yyyyMMdd-HHmmss",
    ).format(Date(timeMs))

    private fun dateFormat(pattern: String): SimpleDateFormat = SimpleDateFormat(
        pattern,
        Locale.US,
    )

    fun formatEntry(entry: Entry): String = buildString {
        append(formatTime(entry.timeMs))
        append(' ')
        append(entry.level)
        append(' ')
        append(entry.tag)
        append(": ")
        append(entry.message)
        if (!entry.stack.isNullOrBlank()) {
            appendLine()
            append(entry.stack)
        }
    }

    private fun writeCrashReport(context: Context, thread: Thread, error: Throwable): File {
        val now = System.currentTimeMillis()
        val file = File(
            crashDirectory(context),
            "$CRASH_PREFIX${formatFileStamp(now)}.txt",
        )
        val text = buildString {
            appendLine("Captured at: ${formatStamp(now)}")
            appendLine("Thread: ${thread.name} (id ${thread.id})")
            appendLine("Exception: ${error.javaClass.name}: ${error.message}")
            appendLine()
            appendLine("--- recent app events (last $CRASH_TAIL_ENTRIES) ---")
            snapshot()
                .takeLast(CRASH_TAIL_ENTRIES)
                .forEach { entry -> appendLine(formatEntry(entry)) }
            appendLine()
            appendLine("--- stack trace ---")
            appendLine(error.stackTraceToString())
        }
        file.writeText(text)
        return file
    }
}
