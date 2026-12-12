package dev.anilbeesetti.nextplayer.logs

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.anilbeesetti.nextplayer.core.common.Logger
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog
import dev.anilbeesetti.nextplayer.core.common.logs.LogExport
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The whole log as one .txt file: debug context, every persistent log file (oldest first),
 * crash reports and the logcat of this process. See [LogExport] for the layout.
 */
object FullLogExport {

    private const val TAG = "FullLogExport"
    private const val SHARE_DIRECTORY = "log-export"

    /** "nextplayer-log-20261212-033500.txt" */
    fun fileName(timeMs: Long = System.currentTimeMillis()): String =
        "nextplayer-log-${AppLog.formatFileStamp(timeMs)}.txt"

    /** Writes the export to a document the user picked (Storage Access Framework). */
    suspend fun saveTo(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            // "wt" truncates; some providers only know "w"
            val stream = runCatching {
                resolver.openOutputStream(
                    uri,
                    "wt",
                )
            }.getOrNull()
                ?: resolver.openOutputStream(uri)
                ?: error("no output stream for the picked document")
            stream.use {
                write(
                    context,
                    it,
                )
            }
            true
        }.getOrElse { error ->
            Logger.logError(
                TAG,
                "saving the full log failed",
                error,
            )
            false
        }
    }

    /** Writes the export to the cache and returns a FileProvider uri to share it, or null. */
    suspend fun shareableUri(context: Context): Uri? = withContext(Dispatchers.IO) {
        runCatching {
            val directory = File(
                context.cacheDir,
                SHARE_DIRECTORY,
            ).apply {
                deleteRecursively()
                mkdirs()
            }
            val file = File(
                directory,
                fileName(),
            )
            file.outputStream().use {
                write(
                    context,
                    it,
                )
            }
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file,
            )
        }.getOrElse { error ->
            Logger.logError(
                TAG,
                "preparing the full log to share failed",
                error,
            )
            null
        }
    }

    /** Size of the stored logs (files and crash reports). */
    suspend fun storedBytes(context: Context): Long = withContext(Dispatchers.IO) {
        AppLog.flushToDisk()
        AppLog.storedBytes(context)
    }

    suspend fun clear(context: Context) = withContext(Dispatchers.IO) {
        AppLog.clearAll(context)
        File(
            context.cacheDir,
            SHARE_DIRECTORY,
        ).deleteRecursively()
    }

    private fun write(context: Context, stream: OutputStream) {
        Logger.logInfo(
            TAG,
            "exporting the full log",
        )
        AppLog.flushToDisk()
        val header = DebugContext.build(context)
        val logcat = runCatching { SystemLogsReader.readLogcatLines() }.getOrDefault(emptyList())
        val writer = stream.bufferedWriter(Charsets.UTF_8)
        LogExport.write(
            out = writer,
            exportedAt = AppLog.formatStamp(System.currentTimeMillis()),
            header = header,
            logFiles = AppLog.logFiles(),
            crashReports = AppLog.crashReports(context).sortedBy(File::lastModified),
            logcat = logcat,
        )
        writer.flush()
    }
}
