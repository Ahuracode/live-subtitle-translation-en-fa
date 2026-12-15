package dev.anilbeesetti.nextplayer.settings.screens.livecaptions

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.anilbeesetti.nextplayer.core.data.repository.PreferencesRepository
import dev.anilbeesetti.nextplayer.core.livecaptions.LiveCaptionsController
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import dev.anilbeesetti.nextplayer.core.ui.R
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * The app's first screen until the live captions models are installed: the user downloads them
 * (after a mobile-data warning, optionally from a mirror) or imports them from a folder. Every
 * file is checked against its pinned SHA-256 either way. [content] (the app) opens once all
 * models are installed and verified. Builds or ABIs without the native recognizer are not gated
 * (captions are unavailable there anyway).
 */
@Composable
fun LiveCaptionsModelGate(content: @Composable () -> Unit) {
    val controller = koinInject<LiveCaptionsController>()
    if (!controller.isSupported) {
        content()
        return
    }
    val ready by controller.modelsReady.collectAsStateWithLifecycle()
    when (ready) {
        true -> content()

        null -> Box(
            Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Text(
                    text = stringResource(R.string.live_captions_setup_checking),
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }

        false -> ModelSetupScreen(controller)
    }
}

@Composable
private fun ModelSetupScreen(controller: LiveCaptionsController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preferencesRepository = koinInject<PreferencesRepository>()
    val preferences by preferencesRepository.playerPreferences.collectAsStateWithLifecycle()
    LaunchedEffect(preferences.liveCaptionsModelMirror) {
        controller.setModelMirror(preferences.liveCaptionsModelMirror)
    }
    LaunchedEffect(preferences.liveCaptionsHuggingFaceToken) {
        controller.setHuggingFaceToken(preferences.liveCaptionsHuggingFaceToken)
    }
    val status by controller.status.collectAsStateWithLifecycle()
    val mlKitReady by controller.mlKitReady.collectAsStateWithLifecycle()
    val mlKitFailure by controller.mlKitFailure.collectAsStateWithLifecycle()
    var missingBytes by remember { mutableStateOf(controller.totalDownloadBytes) }
    var components by remember {
        mutableStateOf<List<LiveCaptionsController.ModelComponent>>(emptyList())
    }
    LaunchedEffect(status, mlKitReady) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            missingBytes = controller.missingDownloadBytes()
            components = controller.modelComponents()
        }
    }
    var confirmDownload by rememberSaveable { mutableStateOf(false) }
    var editMirror by rememberSaveable { mutableStateOf(false) }
    var editHfToken by rememberSaveable { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var importFailed by remember { mutableStateOf<String?>(null) }
    fun size(bytes: Long) = Formatter.formatShortFileSize(
        context,
        bytes,
    )

    val importFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        importFailed = null
        scope.launch {
            val result = runCatching { controller.importModels(uri) }
            importing = false
            val stillMissing = result.getOrNull()?.stillMissing ?: -1
            if (stillMissing != 0) {
                importFailed = result.getOrNull()?.failed?.joinToString()
                    ?: result.exceptionOrNull()?.message.orEmpty()
            }
        }
    }

    val downloading = status as? LiveCaptionsStatus.Downloading
    val error = (status as? LiveCaptionsStatus.Error)?.takeIf {
        it.reason == LiveCaptionsStatus.Reason.DOWNLOAD_FAILED ||
            it.reason == LiveCaptionsStatus.Reason.TRANSLATOR_DOWNLOAD_FAILED ||
            it.reason == LiveCaptionsStatus.Reason.INTEGRITY_CHECK_FAILED ||
            it.reason == LiveCaptionsStatus.Reason.NOT_ENOUGH_SPACE
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.live_captions_setup_title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(
                    R.string.live_captions_setup_message,
                    size(missingBytes),
                ),
                style = MaterialTheme.typography.bodyLarge,
            )
            // per model: what it is, its size, whether it is installed, and its license
            components.forEach { component ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(
                            component.id.titleRes(),
                            size(component.bytes),
                        ) + if (component.installed) {
                            "  " + stringResource(R.string.live_captions_setup_installed)
                        } else {
                            ""
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(component.id.licenseRes()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = stringResource(R.string.live_captions_setup_files),
                style = MaterialTheme.typography.bodySmall,
            )
            if (downloading != null) {
                downloading.item?.let { item ->
                    runCatching { LiveCaptionsController.ModelComponentId.valueOf(item) }.getOrNull()
                        ?.let { id ->
                            Text(
                                text = stringResource(
                                    R.string.live_captions_setup_downloading_item,
                                    stringResource(id.titleRes(), size(components.firstOrNull { it.id == id }?.bytes ?: 0L)),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                }
                val percent = if (downloading.totalBytes > 0) {
                    downloading.downloadedBytes.toFloat() / downloading.totalBytes
                } else {
                    0f
                }
                Text(
                    text = stringResource(
                        R.string.live_captions_downloading,
                        (percent * 100).toInt(),
                    ),
                )
                LinearProgressIndicator(
                    progress = { percent },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = controller::cancelDownload) {
                    Text(stringResource(R.string.live_captions_cancel_download))
                }
            } else if (importing) {
                Text(stringResource(R.string.live_captions_import_running))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                if (error != null) {
                    Text(
                        text = stringResource(R.string.live_captions_setup_failed) + "\n" +
                            stringResource(
                                when (error.reason) {
                                    LiveCaptionsStatus.Reason.INTEGRITY_CHECK_FAILED ->
                                        R.string.live_captions_error_integrity

                                    LiveCaptionsStatus.Reason.NOT_ENOUGH_SPACE ->
                                        R.string.live_captions_error_space

                                    LiveCaptionsStatus.Reason.TRANSLATOR_DOWNLOAD_FAILED ->
                                        R.string.live_captions_error_mlkit_download

                                    else -> R.string.live_captions_error_download
                                },
                            ),
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (error.reason == LiveCaptionsStatus.Reason.TRANSLATOR_DOWNLOAD_FAILED) {
                        MlKitFailureDetail(mlKitFailure)
                    } else if (!error.detail.isNullOrBlank()) {
                        Text(
                            text = stringResource(R.string.live_captions_error_technical_detail, error.detail.orEmpty()),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                importFailed?.let { detail ->
                    Text(
                        text = stringResource(R.string.live_captions_setup_import_failed) +
                            if (detail.isNotBlank()) "\n$detail" else "",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Button(
                    onClick = { confirmDownload = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(
                            R.string.live_captions_setup_download,
                            size(missingBytes),
                        ),
                    )
                }
                OutlinedButton(
                    onClick = { importFolder.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.live_captions_setup_import))
                }
                // VoxNexus straight from Hugging Face (gated) while the release cannot be reached
                TextButton(onClick = { editHfToken = true }) {
                    Text(
                        stringResource(R.string.live_captions_hf_token) + ": " +
                            stringResource(
                                if (preferences.liveCaptionsHuggingFaceToken.isBlank()) {
                                    R.string.live_captions_hf_token_none
                                } else {
                                    R.string.live_captions_hf_token_set
                                },
                            ),
                    )
                }
                TextButton(onClick = { editMirror = true }) {
                    Text(
                        stringResource(R.string.live_captions_mirror) + ": " +
                            preferences.liveCaptionsModelMirror.ifBlank {
                                stringResource(R.string.live_captions_mirror_default)
                            },
                    )
                }
            }
        }
    }

    if (confirmDownload) {
        AlertDialog(
            onDismissRequest = { confirmDownload = false },
            title = { Text(stringResource(R.string.live_captions_setup_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.live_captions_setup_data_warning,
                        size(missingBytes),
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDownload = false
                    importFailed = null
                    controller.downloadModels()
                }) { Text(stringResource(R.string.live_captions_setup_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDownload = false }) {
                    Text(stringResource(R.string.live_captions_not_now))
                }
            },
        )
    }
    if (editHfToken) {
        var token by rememberSaveable { mutableStateOf(preferences.liveCaptionsHuggingFaceToken) }
        AlertDialog(
            onDismissRequest = { editHfToken = false },
            title = { Text(stringResource(R.string.live_captions_hf_token)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.live_captions_hf_token_desc))
                    OutlinedTextField(
                        value = token,
                        onValueChange = { token = it },
                        singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = token.isBlank() || token.trim().startsWith("hf_"),
                    onClick = {
                        editHfToken = false
                        scope.launch {
                            preferencesRepository.updatePlayerPreferences {
                                it.copy(liveCaptionsHuggingFaceToken = token.trim())
                            }
                        }
                    },
                ) { Text(stringResource(R.string.live_captions_setup_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { editHfToken = false }) {
                    Text(stringResource(R.string.live_captions_close))
                }
            },
        )
    }
    if (editMirror) {
        var url by rememberSaveable { mutableStateOf(preferences.liveCaptionsModelMirror) }
        val valid =
            url.isBlank() ||
                url.trim().let { it.startsWith("https://") || it.startsWith("http://") }
        AlertDialog(
            onDismissRequest = { editMirror = false },
            title = { Text(stringResource(R.string.live_captions_mirror)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.live_captions_mirror_desc))
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = valid,
                    onClick = {
                        editMirror = false
                        scope.launch {
                            preferencesRepository.updatePlayerPreferences {
                                it.copy(liveCaptionsModelMirror = url.trim())
                            }
                        }
                    },
                ) { Text(stringResource(R.string.live_captions_setup_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { editMirror = false }) {
                    Text(stringResource(R.string.live_captions_close))
                }
            },
        )
    }
}

private fun LiveCaptionsController.ModelComponentId.titleRes(): Int = when (this) {
    LiveCaptionsController.ModelComponentId.VOXNEXUS -> R.string.live_captions_setup_component_voxnexus
    LiveCaptionsController.ModelComponentId.TINYASR -> R.string.live_captions_setup_component_tinyasr
    LiveCaptionsController.ModelComponentId.MLKIT -> R.string.live_captions_setup_component_mlkit
}

private fun LiveCaptionsController.ModelComponentId.licenseRes(): Int = when (this) {
    LiveCaptionsController.ModelComponentId.VOXNEXUS -> R.string.live_captions_license_voxnexus
    LiveCaptionsController.ModelComponentId.TINYASR -> R.string.live_captions_license_tinyasr
    LiveCaptionsController.ModelComponentId.MLKIT -> R.string.live_captions_license_mlkit
}
