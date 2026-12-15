package dev.anilbeesetti.nextplayer.core.livecaptions.translate

import android.app.DownloadManager
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MlKitDownloadDiagnostics.Kind
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MlKitDownloadDiagnosticsTest {

    @Test
    fun `describe names every cause with its class and message`() {
        // (MlKitException itself cannot be built on the JVM: its constructor calls TextUtils)
        val error = ExecutionException(IllegalStateException("Model downloading failed", java.io.IOException("HTTP 403")))
        assertEquals(
            "ExecutionException → IllegalStateException: Model downloading failed → IOException: HTTP 403",
            MlKitDownloadDiagnostics.describe(error),
        )
    }

    @Test
    fun `describe keeps a message-less timeout readable`() {
        assertEquals("TimeoutException", MlKitDownloadDiagnostics.describe(TimeoutException()))
    }

    @Test
    fun `the message shown to the owner is never just the cause's text`() {
        val wrapped = MlKitTranslator.ModelUnavailableException(
            "ML Kit could not download: " + MlKitDownloadDiagnostics.describe(
                ExecutionException(IllegalStateException("Download manager service is not available in the service.")),
            ),
        )
        assertTrue(wrapped.message!!.contains("IllegalStateException: Download manager service"))
    }

    @Test
    fun `classify tells a Google refusal from an unreachable server`() {
        assertEquals(Kind.GOOGLE_REFUSED, MlKitDownloadDiagnostics.classify(403, true))
        assertEquals(Kind.GOOGLE_UNREACHABLE, MlKitDownloadDiagnostics.classify(null, true))
        assertEquals(Kind.OTHER, MlKitDownloadDiagnostics.classify(206, true))
        assertEquals(Kind.DOWNLOAD_MANAGER_DISABLED, MlKitDownloadDiagnostics.classify(206, false))
    }

    @Test
    fun `failed DownloadManager rows show the HTTP status`() {
        assertEquals("HTTP_403", MlKitDownloadDiagnostics.reasonName(DownloadManager.STATUS_FAILED, 403))
        assertEquals(
            "WAITING_FOR_NETWORK",
            MlKitDownloadDiagnostics.reasonName(DownloadManager.STATUS_PAUSED, DownloadManager.PAUSED_WAITING_FOR_NETWORK),
        )
    }
}
