package dev.anilbeesetti.nextplayer.settings.screens.subtitle

import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.lifecycle.viewModelScope
import dev.anilbeesetti.nextplayer.core.data.repository.PreferencesRepository
import dev.anilbeesetti.nextplayer.core.livecaptions.LiveCaptionsController
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MlKitDownloadDiagnostics
import dev.anilbeesetti.nextplayer.core.model.Font
import dev.anilbeesetti.nextplayer.core.model.LiveCaptionsAsrEngine
import dev.anilbeesetti.nextplayer.core.model.LiveCaptionsTranslator
import dev.anilbeesetti.nextplayer.core.model.PlayerPreferences
import dev.anilbeesetti.nextplayer.core.ui.base.MviViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.koin.core.annotation.InjectedParam
import org.koin.core.annotation.KoinViewModel

@KoinViewModel
class SubtitlePreferencesViewModel(
    private val preferencesRepository: PreferencesRepository,
    private val liveCaptionsController: LiveCaptionsController,
    @InjectedParam internal var output: Output,
) : MviViewModel<SubtitlePreferencesUiState, SubtitlePreferencesUiEvent>() {

    data class Output(val navigateUp: () -> Unit)

    private val stateInternal = MutableStateFlow(
        value = SubtitlePreferencesUiState(
            preferences = preferencesRepository.playerPreferences.value,
            isCTranslate2Available = liveCaptionsController.isCTranslate2Available,
            isZipformerAvailable = liveCaptionsController.isZipformerAvailable,
        ),
    )
    override val state: StateFlow<SubtitlePreferencesUiState> = stateInternal.asStateFlow()

    init {
        refreshLiveCaptionsModels()
        viewModelScope.launch {
            liveCaptionsController.mlKitReady.collect { ready ->
                stateInternal.update { it.copy(mlKitReady = ready) }
            }
        }
        viewModelScope.launch {
            liveCaptionsController.mlKitFailure.collect { failure ->
                stateInternal.update { it.copy(mlKitFailure = failure) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.playerPreferences.collect { preferences ->
                liveCaptionsController.setModelMirror(preferences.liveCaptionsModelMirror)
                liveCaptionsController.setHuggingFaceToken(preferences.liveCaptionsHuggingFaceToken)
                liveCaptionsController.setVerboseLogging(preferences.liveCaptionsVerboseLogging)
                stateInternal.update { currentState ->
                    currentState.copy(preferences = preferences)
                }
            }
        }
    }

    override fun onAction(action: SubtitlePreferencesUiEvent) {
        when (action) {
            is SubtitlePreferencesUiEvent.NavigateUp -> output.navigateUp()

            is SubtitlePreferencesUiEvent.ShowDialog -> showDialog(action.value)

            is SubtitlePreferencesUiEvent.UpdateSubtitleLanguage -> updateSubtitleLanguage(
                action.value,
            )

            is SubtitlePreferencesUiEvent.UpdateSubtitleFont -> updateSubtitleFont(action.value)

            is SubtitlePreferencesUiEvent.ToggleSubtitleTextBold -> toggleSubtitleTextBold()

            is SubtitlePreferencesUiEvent.UpdateSubtitleFontSize -> updateSubtitleFontSize(
                action.value,
            )

            is SubtitlePreferencesUiEvent.ToggleSubtitleBackground -> toggleSubtitleBackground()

            is SubtitlePreferencesUiEvent.ToggleApplyEmbeddedStyles -> toggleApplyEmbeddedStyles()

            is SubtitlePreferencesUiEvent.UpdateSubtitleEncoding -> updateSubtitleEncoding(
                action.value,
            )

            is SubtitlePreferencesUiEvent.ToggleUseSystemCaptionStyle ->
                toggleUseSystemCaptionStyle()

            is SubtitlePreferencesUiEvent.ResetSubtitlePosition -> resetSubtitlePosition()

            is SubtitlePreferencesUiEvent.ToggleLiveCaptions -> updatePreferences {
                it.copy(liveCaptionsEnabled = !it.liveCaptionsEnabled)
            }

            is SubtitlePreferencesUiEvent.UpdateLiveCaptionsTextSize -> updatePreferences {
                it.copy(liveCaptionsTextSize = action.value)
            }

            is SubtitlePreferencesUiEvent.UpdateLiveCaptionsTextColor -> updatePreferences {
                it.copy(liveCaptionsTextColor = action.value)
            }

            is SubtitlePreferencesUiEvent.ToggleLiveCaptionsBackground -> updatePreferences {
                it.copy(liveCaptionsBackground = !it.liveCaptionsBackground)
            }

            is SubtitlePreferencesUiEvent.UpdateLiveCaptionsOffset -> updatePreferences {
                it.copy(liveCaptionsOffsetY = action.value)
            }

            is SubtitlePreferencesUiEvent.DeleteLiveCaptionsModels -> viewModelScope.launch(
                Dispatchers.IO,
            ) {
                liveCaptionsController.deleteModels()
                refreshLiveCaptionsModels()
            }

            is SubtitlePreferencesUiEvent.UpdateLiveCaptionsModelMirror -> updatePreferences {
                it.copy(liveCaptionsModelMirror = action.value.trim())
            }

            is SubtitlePreferencesUiEvent.ImportLiveCaptionsModels -> importModels(action.treeUri)

            is SubtitlePreferencesUiEvent.UpdateLiveCaptionsHuggingFaceToken -> updatePreferences {
                it.copy(liveCaptionsHuggingFaceToken = action.value.trim())
            }

            is SubtitlePreferencesUiEvent.DownloadMlKitModel -> {
                if (!state.value.mlKitDownloading) {
                    stateInternal.update { it.copy(mlKitDownloading = true, mlKitFailed = false) }
                    viewModelScope.launch {
                        val ok = liveCaptionsController.downloadMlKitModel()
                        stateInternal.update { it.copy(mlKitDownloading = false, mlKitFailed = !ok) }
                        refreshLiveCaptionsModels()
                    }
                }
            }

            is SubtitlePreferencesUiEvent.ToggleLiveCaptionsSpeculativeTranslation ->
                updatePreferences {
                    it.copy(
                        liveCaptionsSpeculativeTranslation = !it.liveCaptionsSpeculativeTranslation,
                    )
                }

            is SubtitlePreferencesUiEvent.UpdateLiveCaptionsAsrEngine -> updatePreferences {
                it.copy(liveCaptionsAsrEngine = action.value)
            }

            is SubtitlePreferencesUiEvent.UpdateLiveCaptionsTranslator -> updatePreferences {
                it.copy(liveCaptionsTranslator = action.value)
            }

            is SubtitlePreferencesUiEvent.UpdateLiveCaptionsCt2ModelDir -> updatePreferences {
                it.copy(liveCaptionsCt2ModelDir = action.value.trim())
            }

            is SubtitlePreferencesUiEvent.ToggleLiveCaptionsDeveloperEnglish -> updatePreferences {
                it.copy(liveCaptionsDeveloperEnglish = !it.liveCaptionsDeveloperEnglish)
            }

            is SubtitlePreferencesUiEvent.ToggleLiveCaptionsVerboseLogging -> updatePreferences {
                it.copy(liveCaptionsVerboseLogging = !it.liveCaptionsVerboseLogging)
            }
        }
    }

    private fun importModels(treeUri: Uri) {
        stateInternal.update { it.copy(liveCaptionsImport = LiveCaptionsImportState.Running) }
        viewModelScope.launch {
            val state = runCatching { liveCaptionsController.importModels(treeUri) }.fold(
                onSuccess = {
                    LiveCaptionsImportState.Done(
                        imported = it.imported.size,
                        failed = it.failed,
                        stillMissing = it.stillMissing,
                    )
                },
                onFailure = {
                    LiveCaptionsImportState.Done(
                        0,
                        listOf(it.message.orEmpty()),
                        -1,
                    )
                },
            )
            stateInternal.update { it.copy(liveCaptionsImport = state) }
            refreshLiveCaptionsModels()
        }
    }

    private fun updatePreferences(transform: (PlayerPreferences) -> PlayerPreferences) {
        viewModelScope.launch { preferencesRepository.updatePlayerPreferences(transform) }
    }

    private fun refreshLiveCaptionsModels() {
        viewModelScope.launch(Dispatchers.IO) {
            val missing = liveCaptionsController.missingDownloadBytes()
            val total = liveCaptionsController.totalDownloadBytes
            stateInternal.update {
                it.copy(
                    liveCaptionsMissingBytes = missing,
                    liveCaptionsTotalBytes = total,
                )
            }
        }
    }

    private fun showDialog(value: SubtitlePreferenceDialog?) {
        stateInternal.update { it.copy(showDialog = value) }
    }

    private fun updateSubtitleLanguage(value: String) {
        viewModelScope.launch {
            preferencesRepository.updatePlayerPreferences {
                it.copy(preferredSubtitleLanguage = value)
            }
        }
    }

    private fun updateSubtitleFont(value: Font) {
        viewModelScope.launch {
            preferencesRepository.updatePlayerPreferences { it.copy(subtitleFont = value) }
        }
    }

    private fun toggleSubtitleTextBold() {
        viewModelScope.launch {
            preferencesRepository.updatePlayerPreferences {
                it.copy(subtitleTextBold = !it.subtitleTextBold)
            }
        }
    }

    private fun updateSubtitleFontSize(value: Int) {
        viewModelScope.launch {
            preferencesRepository.updatePlayerPreferences { it.copy(subtitleTextSize = value) }
        }
    }

    private fun toggleSubtitleBackground() {
        viewModelScope.launch {
            preferencesRepository.updatePlayerPreferences {
                it.copy(subtitleBackground = !it.subtitleBackground)
            }
        }
    }

    private fun toggleApplyEmbeddedStyles() {
        viewModelScope.launch {
            preferencesRepository.updatePlayerPreferences {
                it.copy(applyEmbeddedStyles = !it.applyEmbeddedStyles)
            }
        }
    }

    private fun updateSubtitleEncoding(value: String) {
        viewModelScope.launch {
            preferencesRepository.updatePlayerPreferences { it.copy(subtitleTextEncoding = value) }
        }
    }

    private fun resetSubtitlePosition() {
        viewModelScope.launch {
            preferencesRepository.updatePlayerPreferences { it.copy(subtitleOffsetY = 0f) }
        }
    }

    private fun toggleUseSystemCaptionStyle() {
        viewModelScope.launch {
            preferencesRepository.updatePlayerPreferences {
                it.copy(useSystemCaptionStyle = !it.useSystemCaptionStyle)
            }
        }
    }
}

@Stable
data class SubtitlePreferencesUiState(
    val showDialog: SubtitlePreferenceDialog? = null,
    val preferences: PlayerPreferences = PlayerPreferences(),
    val liveCaptionsMissingBytes: Long = 0,
    val liveCaptionsTotalBytes: Long = 0,
    val liveCaptionsImport: LiveCaptionsImportState? = null,
    /** Whether this build carries the optional CTranslate2 translator. */
    val isCTranslate2Available: Boolean = false,
    /** Whether this build carries the Zipformer recognizer's runtime (not in release builds). */
    val isZipformerAvailable: Boolean = false,
    /** Whether Google ML Kit's English → Persian model is downloaded (null: not checked yet). */
    val mlKitReady: Boolean? = null,
    val mlKitDownloading: Boolean = false,
    /** The last ML Kit download from Settings failed. */
    val mlKitFailed: Boolean = false,
    /** Why the last ML Kit download failed (hint kind + technical text), for the owner to send. */
    val mlKitFailure: MlKitDownloadDiagnostics.Failure? = null,
)

sealed interface LiveCaptionsImportState {
    data object Running : LiveCaptionsImportState

    /** [stillMissing]: models still not installed afterwards (-1: the folder could not be read). */
    data class Done(val imported: Int, val failed: List<String>, val stillMissing: Int) :
        LiveCaptionsImportState
}

sealed interface SubtitlePreferenceDialog {
    data object SubtitleLanguageDialog : SubtitlePreferenceDialog
    data object SubtitleFontDialog : SubtitlePreferenceDialog
    data object SubtitleEncodingDialog : SubtitlePreferenceDialog
    data object LiveCaptionsColorDialog : SubtitlePreferenceDialog
    data object LiveCaptionsMirrorDialog : SubtitlePreferenceDialog
    data object LiveCaptionsTranslatorDialog : SubtitlePreferenceDialog
    data object LiveCaptionsAsrEngineDialog : SubtitlePreferenceDialog
    data object LiveCaptionsCt2DirDialog : SubtitlePreferenceDialog
    data object LiveCaptionsHfTokenDialog : SubtitlePreferenceDialog
}

sealed interface SubtitlePreferencesUiEvent {
    data object NavigateUp : SubtitlePreferencesUiEvent

    data class ShowDialog(val value: SubtitlePreferenceDialog?) : SubtitlePreferencesUiEvent
    data class UpdateSubtitleLanguage(val value: String) : SubtitlePreferencesUiEvent
    data class UpdateSubtitleFont(val value: Font) : SubtitlePreferencesUiEvent
    data object ToggleSubtitleTextBold : SubtitlePreferencesUiEvent
    data class UpdateSubtitleFontSize(val value: Int) : SubtitlePreferencesUiEvent
    data object ToggleSubtitleBackground : SubtitlePreferencesUiEvent
    data object ToggleApplyEmbeddedStyles : SubtitlePreferencesUiEvent
    data class UpdateSubtitleEncoding(val value: String) : SubtitlePreferencesUiEvent
    data object ToggleUseSystemCaptionStyle : SubtitlePreferencesUiEvent
    data object ResetSubtitlePosition : SubtitlePreferencesUiEvent
    data object ToggleLiveCaptions : SubtitlePreferencesUiEvent
    data class UpdateLiveCaptionsTextSize(val value: Int) : SubtitlePreferencesUiEvent
    data class UpdateLiveCaptionsTextColor(val value: Int) : SubtitlePreferencesUiEvent
    data object ToggleLiveCaptionsBackground : SubtitlePreferencesUiEvent
    data class UpdateLiveCaptionsOffset(val value: Float) : SubtitlePreferencesUiEvent
    data object DeleteLiveCaptionsModels : SubtitlePreferencesUiEvent
    data class UpdateLiveCaptionsModelMirror(val value: String) : SubtitlePreferencesUiEvent
    data class ImportLiveCaptionsModels(val treeUri: Uri) : SubtitlePreferencesUiEvent
    data object ToggleLiveCaptionsSpeculativeTranslation : SubtitlePreferencesUiEvent
    data class UpdateLiveCaptionsAsrEngine(val value: LiveCaptionsAsrEngine) :
        SubtitlePreferencesUiEvent
    data class UpdateLiveCaptionsTranslator(val value: LiveCaptionsTranslator) :
        SubtitlePreferencesUiEvent
    data class UpdateLiveCaptionsCt2ModelDir(val value: String) : SubtitlePreferencesUiEvent
    data object ToggleLiveCaptionsDeveloperEnglish : SubtitlePreferencesUiEvent
    data class UpdateLiveCaptionsHuggingFaceToken(val value: String) : SubtitlePreferencesUiEvent
    data object DownloadMlKitModel : SubtitlePreferencesUiEvent
    data object ToggleLiveCaptionsVerboseLogging : SubtitlePreferencesUiEvent
}
