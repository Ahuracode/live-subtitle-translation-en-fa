package dev.anilbeesetti.nextplayer.logs

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import dev.anilbeesetti.nextplayer.BuildConfig
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Collects everything a bug report needs: build and device facts, the in-process event trail,
 * the crash reports written by [AppLog], and the `logcat` of this process.
 *
 * Without `READ_LOGS`, `logcat` only exposes entries of the app's own UID, so this is the app's
 * log rather than the whole system log; a rooted device or a system bug report is still needed
 * for global system messages.
 */
object SystemLogsReader {

    private const val LOGCAT_TAIL = 3000
    private const val CRASH_TAIL_LINES = 400
    private const val MAX_CRASH_FILES = 5
    private const val BYTES_PER_MB = 1_048_576

    private val threadTimeLine = Regex(
        """^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+(\d+)\s+(\d+)\s+([VDIWEFA])\s+""",
    )

    data class CrashReport(val file: File, val text: String)

    data class Snapshot(
        val capturedAtMs: Long,
        val deviceInfo: String,
        val appEvents: List<AppLog.Entry>,
        val crashReports: List<CrashReport>,
        val logcat: List<String>,
        val logcatTruncated: Boolean,
    )

    suspend fun read(context: Context): Snapshot = withContext(Dispatchers.IO) {
        val logcat = readLogcat()
        Snapshot(
            capturedAtMs = System.currentTimeMillis(),
            deviceInfo = deviceInfo(context = context),
            appEvents = AppLog.snapshot(),
            crashReports = crashReports(context = context),
            logcat = logcat.lines,
            logcatTruncated = logcat.truncated,
        )
    }

    private fun deviceInfo(context: Context): String {
        val packageInfo = runCatching {
            context.packageManager.getPackageInfo(
                context.packageName,
                0,
            )
        }.getOrNull()
        val stats = StatFs(Environment.getDataDirectory().absolutePath)
        val runtime = Runtime.getRuntime()
        return buildString {
            appendLine("Package: ${context.packageName}")
            appendLine("App version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Build type: ${BuildConfig.BUILD_TYPE}")
            if (packageInfo != null) {
                appendLine("Installed: ${AppLog.formatStamp(packageInfo.lastUpdateTime)}")
            }
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Build id: ${Build.DISPLAY}")
            appendLine(
                "Device: ${Build.MANUFACTURER} ${Build.MODEL} " +
                    "(${Build.DEVICE}, ${Build.PRODUCT})",
            )
            appendLine("Hardware: ${Build.HARDWARE} / ${Build.BOARD}")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            appendLine("Locale: ${Locale.getDefault().toLanguageTag()}")
            appendLine(
                "Heap: max ${runtime.maxMemory() / BYTES_PER_MB} MB, " +
                    "free ${runtime.freeMemory() / BYTES_PER_MB} MB",
            )
            appendLine(
                "Storage: ${stats.availableBytes / BYTES_PER_MB} MB free " +
                    "of ${stats.totalBytes / BYTES_PER_MB} MB",
            )
            appendLine("Process: pid ${android.os.Process.myPid()}")
        }.trimEnd()
    }

    private fun crashReports(context: Context): List<CrashReport> {
        val files = AppLog.crashReports(context)
        return files
            .take(MAX_CRASH_FILES)
            .mapNotNull { file ->
                runCatching {
                    val lines = file.readLines()
                    val text = if (lines.size > CRASH_TAIL_LINES) {
                        lines.takeLast(CRASH_TAIL_LINES).joinToString("\n")
                    } else {
                        lines.joinToString("\n")
                    }
                    CrashReport(
                        file = file,
                        text = text,
                    )
                }.getOrNull()
            }
    }

    private class Logcat(val lines: List<String>, val truncated: Boolean)

    private fun readLogcat(): Logcat {
        val pid = android.os.Process.myPid()
        val ownProcess = listOf(
            "-d",
            "-v",
            "threadtime",
            "--pid",
            pid.toString(),
            "-t",
            LOGCAT_TAIL.toString(),
        )
        val fallback = listOf(
            "-d",
            "-v",
            "threadtime",
            "-t",
            LOGCAT_TAIL.toString(),
        )
        val raw = runCatching { runLogcat(ownProcess) }
            .getOrNull()
            ?: runCatching { runLogcat(fallback) }.getOrNull().orEmpty()

        val filtered = raw.filter { line ->
            val match = threadTimeLine.find(line)
            if (match == null) {
                !line.startsWith("-")
            } else {
                match.groupValues[1].toIntOrNull() == pid
            }
        }
        val crashBuffer = runCatching {
            runLogcat(
                listOf(
                    "-d",
                    "-b",
                    "crash",
                    "-v",
                    "threadtime",
                    "-t",
                    "200",
                ),
            )
        }.getOrNull().orEmpty()
            .filter { line -> line.isNotBlank() }

        val all = (crashBuffer + filtered).distinct()
        return Logcat(
            lines = all.takeLast(LOGCAT_TAIL),
            truncated = all.size > LOGCAT_TAIL,
        )
    }

    private fun runLogcat(arguments: List<String>): List<String> {
        val process = ProcessBuilder(listOf("logcat") + arguments)
            .redirectErrorStream(true)
            .start()
        val lines = BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            reader.readLines()
        }
        runCatching { process.waitFor() }
        return lines
    }
}
