package dev.anilbeesetti.nextplayer.settings.screens.livecaptions

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MlKitDownloadDiagnostics
import dev.anilbeesetti.nextplayer.core.ui.R

/**
 * Why ML Kit's model did not download: a Persian hint for the kind of failure, then the full
 * technical text (exception chain, Google's HTTP answer, DownloadManager state), selectable so the
 * owner can copy and send it.
 */
@Composable
fun MlKitFailureDetail(failure: MlKitDownloadDiagnostics.Failure?) {
    if (failure == null) return
    val hint = when (failure.kind) {
        MlKitDownloadDiagnostics.Kind.GOOGLE_REFUSED -> R.string.live_captions_error_mlkit_google_refused
        MlKitDownloadDiagnostics.Kind.GOOGLE_UNREACHABLE -> R.string.live_captions_error_mlkit_unreachable
        MlKitDownloadDiagnostics.Kind.DOWNLOAD_MANAGER_DISABLED -> R.string.live_captions_error_mlkit_dm_disabled
        MlKitDownloadDiagnostics.Kind.OTHER -> null
    }
    if (hint != null) {
        Text(text = stringResource(hint), color = MaterialTheme.colorScheme.error)
    }
    SelectionContainer {
        Text(
            text = stringResource(R.string.live_captions_error_technical_detail, failure.detail),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
