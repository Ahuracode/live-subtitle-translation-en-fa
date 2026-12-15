package dev.anilbeesetti.nextplayer.core.livecaptions.translate

import android.app.DownloadManager
import android.content.Context
import android.content.pm.PackageManager
import com.google.mlkit.common.MlKitException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutionException

/**
 * Why ML Kit's English → Persian model did not download, in a form the owner can read and send.
 *
 * ML Kit does not fetch the model itself: it hands `https://dl.google.com/translate/offline/v5/
 * high/r29/en_fa.zip` (fallback: redirector.gvt1.com/edgedl/...) to Android's system
 * DownloadManager (com.android.providers.downloads) and waits for its DOWNLOAD_COMPLETE broadcast.
 * Google answers 403 to addresses it places in Iran (sanctions), also to many VPN exits it
 * geolocates there; a DownloadManager that is disabled, or a download it keeps "waiting for
 * network", never completes. ML Kit reports none of this beyond "Model downloading failed", so
 * after a failure this probes the same URL from the app and reads the DownloadManager rows.
 */
object MlKitDownloadDiagnostics {

    const val MODEL_URL = "https://dl.google.com/translate/offline/v5/high/r29/en_fa.zip"
    const val FALLBACK_URL = "https://redirector.gvt1.com/edgedl/translate/offline/v5/high/r29/en_fa.zip"
    private const val DOWNLOADS_PACKAGE = "com.android.providers.downloads"

    enum class Kind {
        /** Google answered HTTP 403: it refuses this IP (Iran / an exit it places in Iran). */
        GOOGLE_REFUSED,

        /** Google's download servers could not be reached at all (DNS, timeout, reset). */
        GOOGLE_UNREACHABLE,

        /** The system "Download Manager" app is disabled: ML Kit cannot download anything. */
        DOWNLOAD_MANAGER_DISABLED,

        /** Google answered normally; the cause is in [Failure.detail]. */
        OTHER,
    }

    data class Failure(val kind: Kind, val detail: String)

    /**
     * Class and message of [error] and of every cause below it, with ML Kit's error code, e.g.
     * "ExecutionException → MlKitException(code=13): Model downloading failed". Never empty.
     */
    fun describe(error: Throwable): String {
        val parts = mutableListOf<String>()
        var e: Throwable? = error
        val seen = HashSet<Throwable>()
        while (e != null && seen.add(e) && parts.size < 6) {
            val code = (e as? MlKitException)?.let { "(code=${it.errorCode})" }.orEmpty()
            // an ExecutionException's message only repeats its cause's: name it, skip the text
            val message = e.message?.takeIf { e !is ExecutionException && it.isNotBlank() }
            parts += e.javaClass.simpleName.ifEmpty { e.javaClass.name } + code +
                (message?.let { ": $it" } ?: "")
            e = e.cause
        }
        return parts.joinToString(" → ")
    }

    /** What an HTTP answer from Google's model server means. */
    fun classify(httpStatus: Int?, downloadManagerEnabled: Boolean): Kind = when {
        !downloadManagerEnabled -> Kind.DOWNLOAD_MANAGER_DISABLED
        httpStatus == HttpURLConnection.HTTP_FORBIDDEN -> Kind.GOOGLE_REFUSED
        httpStatus == null -> Kind.GOOGLE_UNREACHABLE
        else -> Kind.OTHER
    }

    /** One small ranged GET of the model; the HTTP status, or null with [errors] filled. */
    fun probe(url: String, errors: MutableList<String>): Int? = try {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Range", "bytes=0-0")
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    } catch (e: Exception) {
        errors += "$url: ${describe(e)}"
        null
    }

    fun downloadManagerEnabled(context: Context): Boolean = runCatching {
        when (context.packageManager.getApplicationEnabledSetting(DOWNLOADS_PACKAGE)) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED,
            -> false

            else -> true
        }
    }.getOrDefault(true)

    /** This app's DownloadManager rows (only ML Kit uses it here): status, reason, bytes, host. */
    fun downloadManagerRows(context: Context): List<String> = runCatching {
        val manager = context.getSystemService(DownloadManager::class.java) ?: return listOf("no DownloadManager service")
        manager.query(DownloadManager.Query()).use { c ->
            val rows = mutableListOf<String>()
            while (c.moveToNext() && rows.size < 10) {
                fun col(name: String) = c.getColumnIndex(name)
                val status = c.getInt(col(DownloadManager.COLUMN_STATUS))
                val reason = c.getInt(col(DownloadManager.COLUMN_REASON))
                val uri = c.getString(col(DownloadManager.COLUMN_URI)).orEmpty()
                rows += "id=${c.getLong(col(DownloadManager.COLUMN_ID))} " +
                    "${statusName(status)} reason=${reasonName(status, reason)} " +
                    "${c.getLong(col(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))}/" +
                    "${c.getLong(col(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))} B " +
                    uri.substringBefore('?').takeLast(90)
            }
            rows.ifEmpty { listOf("no downloads queued") }
        }
    }.getOrElse { listOf("DownloadManager query failed: ${describe(it)}") }

    fun statusName(status: Int): String = when (status) {
        DownloadManager.STATUS_PENDING -> "PENDING"
        DownloadManager.STATUS_RUNNING -> "RUNNING"
        DownloadManager.STATUS_PAUSED -> "PAUSED"
        DownloadManager.STATUS_SUCCESSFUL -> "SUCCESSFUL"
        DownloadManager.STATUS_FAILED -> "FAILED"
        else -> "status$status"
    }

    /** For FAILED rows the reason is an HTTP status (403, 404) or an ERROR_* code. */
    fun reasonName(status: Int, reason: Int): String = when {
        status == DownloadManager.STATUS_PAUSED -> when (reason) {
            DownloadManager.PAUSED_WAITING_TO_RETRY -> "WAITING_TO_RETRY"
            DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "WAITING_FOR_NETWORK"
            DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "QUEUED_FOR_WIFI"
            else -> "PAUSED_$reason"
        }

        status != DownloadManager.STATUS_FAILED -> reason.toString()
        reason in 100..599 -> "HTTP_$reason"
        else -> when (reason) {
            DownloadManager.ERROR_CANNOT_RESUME -> "CANNOT_RESUME"
            DownloadManager.ERROR_DEVICE_NOT_FOUND -> "DEVICE_NOT_FOUND"
            DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "FILE_ALREADY_EXISTS"
            DownloadManager.ERROR_FILE_ERROR -> "FILE_ERROR"
            DownloadManager.ERROR_HTTP_DATA_ERROR -> "HTTP_DATA_ERROR"
            DownloadManager.ERROR_INSUFFICIENT_SPACE -> "INSUFFICIENT_SPACE"
            DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "TOO_MANY_REDIRECTS"
            DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "UNHANDLED_HTTP_CODE"
            else -> "ERROR_$reason"
        }
    }

    /** IDs of this app's downloads that are stuck (paused) or failed, to clear before a retry. */
    fun staleDownloadIds(context: Context): LongArray = runCatching {
        val manager = context.getSystemService(DownloadManager::class.java) ?: return LongArray(0)
        val query = DownloadManager.Query().setFilterByStatus(
            DownloadManager.STATUS_PAUSED or DownloadManager.STATUS_FAILED,
        )
        manager.query(query).use { c ->
            val ids = mutableListOf<Long>()
            while (c.moveToNext()) {
                val uri = c.getString(c.getColumnIndex(DownloadManager.COLUMN_URI)).orEmpty()
                if ("/translate/offline/" in uri) ids += c.getLong(c.getColumnIndex(DownloadManager.COLUMN_ID))
            }
            ids.toLongArray()
        }
    }.getOrDefault(LongArray(0))

    /**
     * After a failed download: probes Google from this app, reads the DownloadManager, and
     * returns the kind of failure plus one text with everything (logged and shown in the UI).
     */
    fun diagnose(context: Context, error: Throwable): Failure {
        val probeErrors = mutableListOf<String>()
        val primary = probe(MODEL_URL, probeErrors)
        val fallback = probe(FALLBACK_URL, probeErrors)
        val dmEnabled = downloadManagerEnabled(context)
        val status = when {
            primary == HttpURLConnection.HTTP_FORBIDDEN || fallback == HttpURLConnection.HTTP_FORBIDDEN -> 403
            else -> primary ?: fallback
        }
        val kind = classify(status, dmEnabled)
        val detail = buildString {
            append(describe(error))
            append("\ndl.google.com: ").append(primary?.let { "HTTP $it" } ?: "no answer")
            append(", redirector.gvt1.com: ").append(fallback?.let { "HTTP $it" } ?: "no answer")
            probeErrors.forEach { append("\n").append(it) }
            append("\nDownloadManager: ").append(if (dmEnabled) "enabled" else "DISABLED")
            downloadManagerRows(context).forEach { append("\n  ").append(it) }
        }
        return Failure(kind, detail)
    }
}
