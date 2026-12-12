package dev.anilbeesetti.nextplayer.core.common.logs

import android.content.Context
import android.os.Process
import androidx.core.content.edit
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app-wide log.
 *
 * Android hides other apps' logs from `logcat`, and Android 10+ shows an app only a fraction of
 * its own log, so a crash that happened before the process died would leave nothing behind.
 * Every [dev.anilbeesetti.nextplayer.core.common.Logger] call (and every live captions line) is
 * recorded here:
 * - in memory (the last [MAX_ENTRIES] entries, for the System logs screen), and
 * - after [install], on disk: [PersistentLogWriter] appends each entry from a background thread
 *   to rotating `filesDir/logs/app-log*.txt` files that survive restarts and crashes.
 *
 * Without detailed logging (a user setting, off by default) only INFO and above are kept.
 * [install] also adds an uncaught exception handler that flushes the file log and writes a
 * report to `filesDir/logs/crash-*.txt` before the process is torn down.
 */
object AppLog {

    /** Directory under `filesDir` that holds the log files and crash reports. */
    const val DIRECTORY = "logs"

    private const val MAX_ENTRIES = 3000
    private const val CRASH_PREFIX = "crash-"
    private const val CRASH_TAIL_ENTRIES = 200
    private const val PREFERENCES = "app_log"
    private const val KEY_DETAILED = "detailed_logging"
    private const val TAG = "AppLog"

    data class Entry(
        val timeMs: Long,
        val level: Char,
        val tag: String,
        val message: String,
        val stack: String? = null,
        val thread: String = "",
        val pid: Int = 0,
        val tid: Int = 0,
    )

    private val lock = Any()
    private val buffer = ArrayDeque<Entry>()

    @Volatile
    private var installed = false

    @Volatile
    private var writer: PersistentLogWriter? = null

    private val pid: Int by lazy { runCatching { Process.myPid() }.getOrDefault(0) }

    private val detailed = MutableStateFlow(false)

    /** Detailed logging: DEBUG/VERBOSE lines (and caption text) are kept too. Off by default. */
    val detailedLogging: StateFlow<Boolean> = detailed.asStateFlow()

    fun isLoggable(level: Char): Boolean = LogLevel.isLoggable(
        level,
        detailed.value,
    )

    /** Turns detailed logging on or off and remembers the choice. */
    fun setDetailedLogging(context: Context, enabled: Boolean) {
        if (detailed.value == enabled) return
        context.applicationContext
            .getSharedPreferences(
                PREFERENCES,
                Context.MODE_PRIVATE,
            )
            .edit {
                putBoolean(
                    KEY_DETAILED,
                    enabled,
                )
            }
        detailed.value = enabled
        record(
            level = LogLevel.INFO,
            tag = TAG,
            message = "detailed logging ${if (enabled) "on" else "off"}",
        )
    }

    /**
     * Records fatal exceptions and writes them to a file. Safe to call more than once; only the
     * first call installs the handler.
     */
    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        // one small XML read; it decides what is kept from the first line on
        detailed.value = appContext
            .getSharedPreferences(
                PREFERENCES,
                Context.MODE_PRIVATE,
            )
            .getBoolean(
                KEY_DETAILED,
                false,
            )
        writer = PersistentLogWriter(
            directory = File(
                appContext.filesDir,
                DIRECTORY,
            ),
        )
        record(
            level = LogLevel.INFO,
            tag = TAG,
            message = "===== SESSION START pid=$pid detailed=${detailed.value} =====",
        )
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                record(
                    level = LogLevel.ERROR,
                    tag = "CRASH",
                    message = "Fatal in ${thread.name}: ${error.javaClass.name}: ${error.message}",
                    stack = error.stackTraceToString(),
                )
                record(
                    level = LogLevel.ERROR,
                    tag = TAG,
                    message = "===== SESSION END (crash) pid=$pid =====",
                )
                writer?.flush()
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

    /**
     * Records one line. Lines below INFO are dropped unless detailed logging is on; [force]
     * keeps them anyway, for callers that already applied their own level switch.
     */
    fun record(
        level: Char,
        tag: String,
        message: String,
        stack: String? = null,
        force: Boolean = false,
    ) {
        if (!force && !isLoggable(level)) return
        val current = Thread.currentThread()
        val entry = Entry(
            timeMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message,
            stack = stack,
            thread = current.name,
            pid = pid,
            tid = runCatching { Process.myTid() }.getOrDefault(current.id.toInt()),
        )
        synchronized(lock) {
            buffer.addLast(entry)
            while (buffer.size > MAX_ENTRIES) buffer.removeFirst()
        }
        writer?.write(entry)
    }

    fun snapshot(): List<Entry> = synchronized(lock) { buffer.toList() }

    /** Clears the in-memory trail only. */
    fun clear() {
        synchronized(lock) { buffer.clear() }
    }

    /** Waits (briefly) until every recorded line is in the log files. Call off the main thread. */
    fun flushToDisk(): Boolean = writer?.flush() ?: true

    /** The persistent log files, oldest first. */
    fun logFiles(): List<File> = writer?.files().orEmpty()

    /** Size of the log files and crash reports, in bytes. Call off the main thread. */
    fun storedBytes(context: Context): Long =
        logFiles().sumOf(File::length) + crashReports(context).sumOf(File::length)

    /**
     * Deletes everything: the in-memory trail, the log files and the crash reports. Call off
     * the main thread.
     */
    fun clearAll(context: Context) {
        clear()
        writer?.clear()
        deleteCrashReports(context)
        record(
            level = LogLevel.INFO,
            tag = TAG,
            message = "logs cleared by the user",
        )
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
