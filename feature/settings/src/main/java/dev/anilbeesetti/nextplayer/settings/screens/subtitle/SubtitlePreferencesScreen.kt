package dev.anilbeesetti.nextplayer.settings.screens.subtitle

import android.content.Intent
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.anilbeesetti.nextplayer.core.model.Font
import dev.anilbeesetti.nextplayer.core.model.LiveCaptionsAsrEngine
import dev.anilbeesetti.nextplayer.core.model.LiveCaptionsTranslator
import dev.anilbeesetti.nextplayer.core.model.PlayerPreferences
import dev.anilbeesetti.nextplayer.core.ui.R
import dev.anilbeesetti.nextplayer.core.ui.components.CancelButton
import dev.anilbeesetti.nextplayer.core.ui.components.ClickablePreferenceItem
import dev.anilbeesetti.nextplayer.core.ui.components.DoneButton
import dev.anilbeesetti.nextplayer.core.ui.components.ListSectionTitle
import dev.anilbeesetti.nextplayer.core.ui.components.NextDialog
import dev.anilbeesetti.nextplayer.core.ui.components.NextOutlinedTextField
import dev.anilbeesetti.nextplayer.core.ui.components.NextTopAppBar
import dev.anilbeesetti.nextplayer.core.ui.components.PreferenceSlider
import dev.anilbeesetti.nextplayer.core.ui.components.PreferenceSwitch
import dev.anilbeesetti.nextplayer.core.ui.components.PreferenceSwitchWithDivider
import dev.anilbeesetti.nextplayer.core.ui.components.RadioTextButton
import dev.anilbeesetti.nextplayer.core.ui.components.rememberTvListFocusRequester
import dev.anilbeesetti.nextplayer.core.ui.components.tvFocusDown
import dev.anilbeesetti.nextplayer.core.ui.components.tvListFocus
import dev.anilbeesetti.nextplayer.core.ui.designsystem.NextIcons
import dev.anilbeesetti.nextplayer.core.ui.theme.NextPlayerTheme
import dev.anilbeesetti.nextplayer.settings.composables.OptionsDialog
import dev.anilbeesetti.nextplayer.settings.extensions.name
import dev.anilbeesetti.nextplayer.settings.screens.livecaptions.MlKitFailureDetail
import dev.anilbeesetti.nextplayer.settings.utils.LocalesHelper
import java.nio.charset.Charset

@Composable
fun SubtitlePreferencesScreen(viewModel: SubtitlePreferencesViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    SubtitlePreferencesScreenContent(
        state = state,
        onAction = viewModel::onAction,
    )
}

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
)
@Composable
private fun SubtitlePreferencesScreenContent(
    state: SubtitlePreferencesUiState,
    onAction: (SubtitlePreferencesUiEvent) -> Unit,
) {
    val languages = remember {
        listOf(
            element = Pair(
                first = "None",
                second = "",
            ),
        ) +
            LocalesHelper.getAvailableLocales()
    }
    val charsetResource = stringArrayResource(id = R.array.charsets_list)
    val context = LocalContext.current

    val listFocusRequester = rememberTvListFocusRequester()
    Scaffold(
        topBar = {
            NextTopAppBar(
                title = stringResource(id = R.string.subtitle),
                navigationIcon = {
                    FilledTonalIconButton(
                        onClick = {
                            onAction(SubtitlePreferencesUiEvent.NavigateUp)
                        },
                        modifier = Modifier.tvFocusDown(target = listFocusRequester),
                    ) {
                        Icon(
                            imageVector = NextIcons.ArrowBack,
                            contentDescription = stringResource(id = R.string.navigate_up),
                        )
                    }
                },
            )
        },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(state = rememberScrollState())
                .tvListFocus(focusRequester = listFocusRequester)
                .padding(paddingValues = innerPadding)
                .padding(horizontal = 16.dp),
        ) {
            ListSectionTitle(text = stringResource(id = R.string.playback))
            Column(
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                ClickablePreferenceItem(
                    title = stringResource(id = R.string.preferred_subtitle_lang),
                    description =
                        LocalesHelper.getLocaleDisplayLanguage(
                            state.preferences.preferredSubtitleLanguage,
                        )
                            .takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.preferred_subtitle_lang_description),
                    icon = NextIcons.Language,
                    onClick = {
                        onAction(
                            SubtitlePreferencesUiEvent.ShowDialog(
                                value = SubtitlePreferenceDialog.SubtitleLanguageDialog,
                            ),
                        )
                    },
                    isFirstItem = true,
                )
                ClickablePreferenceItem(
                    title = stringResource(R.string.subtitle_text_encoding),
                    description = charsetResource.first {
                        it.contains(state.preferences.subtitleTextEncoding)
                    },
                    icon = NextIcons.Subtitle,
                    onClick = {
                        onAction(
                            SubtitlePreferencesUiEvent.ShowDialog(
                                value = SubtitlePreferenceDialog.SubtitleEncodingDialog,
                            ),
                        )
                    },
                    isLastItem = true,
                )
            }
            ListSectionTitle(text = stringResource(id = R.string.appearance_name))
            Column(
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                PreferenceSwitchWithDivider(
                    title = stringResource(R.string.system_caption_style),
                    description = stringResource(R.string.system_caption_style_desc),
                    icon = NextIcons.Caption,
                    isChecked = state.preferences.useSystemCaptionStyle,
                    onChecked = {
                        onAction(SubtitlePreferencesUiEvent.ToggleUseSystemCaptionStyle)
                    },
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_CAPTIONING_SETTINGS))
                    },
                    isFirstItem = true,
                )
                ClickablePreferenceItem(
                    title = stringResource(id = R.string.subtitle_font),
                    description = state.preferences.subtitleFont.name(),
                    icon = NextIcons.Font,
                    enabled = state.preferences.useSystemCaptionStyle.not(),
                    onClick = {
                        onAction(
                            SubtitlePreferencesUiEvent.ShowDialog(
                                value = SubtitlePreferenceDialog.SubtitleFontDialog,
                            ),
                        )
                    },
                )
                PreferenceSwitch(
                    title = stringResource(id = R.string.subtitle_text_bold),
                    description = stringResource(id = R.string.subtitle_text_bold_desc),
                    icon = NextIcons.Bold,
                    enabled = state.preferences.useSystemCaptionStyle.not(),
                    isChecked = state.preferences.subtitleTextBold,
                    onClick = { onAction(SubtitlePreferencesUiEvent.ToggleSubtitleTextBold) },
                )
                PreferenceSlider(
                    title = stringResource(id = R.string.subtitle_text_size),
                    description = state.preferences.subtitleTextSize.toString(),
                    icon = NextIcons.FontSize,
                    enabled = state.preferences.useSystemCaptionStyle.not(),
                    value = state.preferences.subtitleTextSize.toFloat(),
                    valueRange = 10f..60f,
                    onValueChange = {
                        onAction(SubtitlePreferencesUiEvent.UpdateSubtitleFontSize(it.toInt()))
                    },
                    trailingContent = {
                        FilledIconButton(
                            enabled = state.preferences.useSystemCaptionStyle.not(),
                            onClick = {
                                onAction(
                                    SubtitlePreferencesUiEvent.UpdateSubtitleFontSize(
                                        PlayerPreferences.DEFAULT_SUBTITLE_TEXT_SIZE,
                                    ),
                                )
                            },
                        ) {
                            Icon(
                                imageVector = NextIcons.History,
                                contentDescription = stringResource(
                                    id = R.string.reset_seek_increment,
                                ),
                            )
                        }
                    },
                )
                PreferenceSwitch(
                    title = stringResource(id = R.string.subtitle_background),
                    description = stringResource(id = R.string.subtitle_background_desc),
                    icon = NextIcons.Background,
                    enabled = state.preferences.useSystemCaptionStyle.not(),
                    isChecked = state.preferences.subtitleBackground,
                    onClick = { onAction(SubtitlePreferencesUiEvent.ToggleSubtitleBackground) },
                )
                PreferenceSwitch(
                    title = stringResource(R.string.embedded_styles),
                    description = stringResource(R.string.embedded_styles_desc),
                    icon = NextIcons.Style,
                    isChecked = state.preferences.applyEmbeddedStyles,
                    onClick = { onAction(SubtitlePreferencesUiEvent.ToggleApplyEmbeddedStyles) },
                )
                ClickablePreferenceItem(
                    title = stringResource(id = R.string.reset_subtitle_position),
                    description = stringResource(id = R.string.reset_subtitle_position_desc),
                    icon = NextIcons.History,
                    enabled = state.preferences.subtitleOffsetY != 0f,
                    onClick = { onAction(SubtitlePreferencesUiEvent.ResetSubtitlePosition) },
                    isLastItem = true,
                )
            }
            LiveCaptionsPreferences(
                state = state,
                onAction = onAction,
            )
        }

        state.showDialog?.let { showDialog ->
            when (showDialog) {
                SubtitlePreferenceDialog.SubtitleLanguageDialog -> {
                    OptionsDialog(
                        text = stringResource(id = R.string.preferred_subtitle_lang),
                        onDismissClick = {
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                    ) {
                        items(items = languages) {
                            RadioTextButton(
                                text = it.first,
                                selected = it.second == state.preferences.preferredSubtitleLanguage,
                                onClick = {
                                    onAction(
                                        SubtitlePreferencesUiEvent.UpdateSubtitleLanguage(
                                            it.second,
                                        ),
                                    )
                                    onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                                },
                            )
                        }
                    }
                }

                SubtitlePreferenceDialog.SubtitleFontDialog -> {
                    OptionsDialog(
                        text = stringResource(id = R.string.subtitle_font),
                        onDismissClick = {
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                    ) {
                        items(Font.entries.toTypedArray()) {
                            RadioTextButton(
                                text = it.name(),
                                selected = it == state.preferences.subtitleFont,
                                onClick = {
                                    onAction(
                                        SubtitlePreferencesUiEvent.UpdateSubtitleFont(value = it),
                                    )
                                    onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                                },
                            )
                        }
                    }
                }

                SubtitlePreferenceDialog.LiveCaptionsColorDialog -> {
                    OptionsDialog(
                        text = stringResource(id = R.string.live_captions_text_color),
                        onDismissClick = {
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                    ) {
                        items(LIVE_CAPTION_COLORS) { (color, label) ->
                            RadioTextButton(
                                text = stringResource(label),
                                selected = color == state.preferences.liveCaptionsTextColor,
                                onClick = {
                                    onAction(
                                        SubtitlePreferencesUiEvent.UpdateLiveCaptionsTextColor(
                                            color,
                                        ),
                                    )
                                    onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                                },
                            )
                        }
                    }
                }

                SubtitlePreferenceDialog.LiveCaptionsMirrorDialog -> {
                    LiveCaptionsMirrorDialog(
                        current = state.preferences.liveCaptionsModelMirror,
                        onDismiss = {
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                        onDone = {
                            onAction(SubtitlePreferencesUiEvent.UpdateLiveCaptionsModelMirror(it))
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                    )
                }

                SubtitlePreferenceDialog.LiveCaptionsAsrEngineDialog -> {
                    OptionsDialog(
                        text = stringResource(id = R.string.live_captions_asr_engine),
                        onDismissClick = {
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                    ) {
                        // Zipformer is offered only in builds that carry its runtime (or while still selected)
                        val engines = LiveCaptionsAsrEngine.entries.filter {
                            it != LiveCaptionsAsrEngine.ZIPFORMER || state.isZipformerAvailable ||
                                it == state.preferences.liveCaptionsAsrEngine
                        }
                        items(engines.toTypedArray()) { engine ->
                            RadioTextButton(
                                text = stringResource(engine.labelRes()),
                                selected = engine == state.preferences.liveCaptionsAsrEngine,
                                onClick = {
                                    onAction(
                                        SubtitlePreferencesUiEvent.UpdateLiveCaptionsAsrEngine(
                                            engine,
                                        ),
                                    )
                                    onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                                },
                            )
                        }
                    }
                }

                SubtitlePreferenceDialog.LiveCaptionsTranslatorDialog -> {
                    OptionsDialog(
                        text = stringResource(id = R.string.live_captions_translator),
                        onDismissClick = {
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                    ) {
                        // CTranslate2 is offered only in builds that carry it (no fake choice)
                        val translators = LiveCaptionsTranslator.entries.filter {
                            it != LiveCaptionsTranslator.CTRANSLATE2 || state.isCTranslate2Available
                        }
                        items(translators.toTypedArray()) { translator ->
                            RadioTextButton(
                                text = stringResource(translator.labelRes()),
                                selected = translator == state.preferences.liveCaptionsTranslator,
                                onClick = {
                                    onAction(
                                        SubtitlePreferencesUiEvent.UpdateLiveCaptionsTranslator(
                                            translator,
                                        ),
                                    )
                                    onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                                },
                            )
                        }
                    }
                }

                SubtitlePreferenceDialog.LiveCaptionsHfTokenDialog -> {
                    LiveCaptionsHfTokenDialog(
                        current = state.preferences.liveCaptionsHuggingFaceToken,
                        onDismiss = {
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                        onDone = {
                            onAction(SubtitlePreferencesUiEvent.UpdateLiveCaptionsHuggingFaceToken(it))
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                    )
                }

                SubtitlePreferenceDialog.LiveCaptionsCt2DirDialog -> {
                    LiveCaptionsCt2DirDialog(
                        current = state.preferences.liveCaptionsCt2ModelDir,
                        onDismiss = {
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                        onDone = {
                            onAction(SubtitlePreferencesUiEvent.UpdateLiveCaptionsCt2ModelDir(it))
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                    )
                }

                SubtitlePreferenceDialog.SubtitleEncodingDialog -> {
                    OptionsDialog(
                        text = stringResource(id = R.string.subtitle_text_encoding),
                        onDismissClick = {
                            onAction(SubtitlePreferencesUiEvent.ShowDialog(value = null))
                        },
                    ) {
                        items(items = charsetResource) {
                            val currentCharset = it.substringAfterLast(
                                delimiter = "(",
                                missingDelimiterValue = "",
                            ).removeSuffix(suffix = ")")
                            if (currentCharset.isEmpty() || Charset.isSupported(currentCharset)) {
                                RadioTextButton(
                                    text = it,
                                    selected =
                                        currentCharset == state.preferences.subtitleTextEncoding,
                                    onClick = {
                                        onAction(
                                            SubtitlePreferencesUiEvent.UpdateSubtitleEncoding(
                                                value = currentCharset,
                                            ),
                                        )
                                        onAction(
                                            SubtitlePreferencesUiEvent.ShowDialog(value = null),
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@PreviewLightDark
@Composable
private fun SubtitlePreferencesScreenPreview() {
    NextPlayerTheme {
        SubtitlePreferencesScreenContent(
            state = SubtitlePreferencesUiState(),
            onAction = {},
        )
    }
}

private val LIVE_CAPTION_COLORS = listOf(
    0xFFFFFFFF.toInt() to R.string.live_captions_color_white,
    0xFFFFEB3B.toInt() to R.string.live_captions_color_yellow,
    0xFF4DD0E1.toInt() to R.string.live_captions_color_cyan,
    0xFFA5D6A7.toInt() to R.string.live_captions_color_green,
)

private fun LiveCaptionsAsrEngine.labelRes(): Int = when (this) {
    LiveCaptionsAsrEngine.AUTO -> R.string.live_captions_asr_engine_auto
    LiveCaptionsAsrEngine.VOXNEXUS -> R.string.live_captions_asr_engine_voxnexus
    LiveCaptionsAsrEngine.ZIPFORMER -> R.string.live_captions_asr_engine_zipformer
    LiveCaptionsAsrEngine.TINYASR -> R.string.live_captions_asr_engine_tinyasr
}

private fun LiveCaptionsTranslator.labelRes(): Int = when (this) {
    LiveCaptionsTranslator.MLKIT -> R.string.live_captions_translator_mlkit
    LiveCaptionsTranslator.MARIAN_CPU -> R.string.live_captions_translator_marian_cpu
    LiveCaptionsTranslator.MARIAN_NNAPI -> R.string.live_captions_translator_marian_nnapi
    LiveCaptionsTranslator.CTRANSLATE2 -> R.string.live_captions_translator_ct2
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LiveCaptionsPreferences(
    state: SubtitlePreferencesUiState,
    onAction: (SubtitlePreferencesUiEvent) -> Unit,
) {
    val context = LocalContext.current
    val prefs = state.preferences
    val enabled = prefs.liveCaptionsEnabled
    ListSectionTitle(text = stringResource(id = R.string.live_captions))
    Column(
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        PreferenceSwitch(
            title = stringResource(id = R.string.live_captions),
            description = stringResource(id = R.string.live_captions_desc),
            icon = NextIcons.Caption,
            isChecked = enabled,
            onClick = { onAction(SubtitlePreferencesUiEvent.ToggleLiveCaptions) },
            isFirstItem = true,
        )
        PreferenceSlider(
            title = stringResource(id = R.string.live_captions_text_size),
            description = prefs.liveCaptionsTextSize.toString(),
            icon = NextIcons.FontSize,
            enabled = enabled,
            value = prefs.liveCaptionsTextSize.toFloat(),
            valueRange = 12f..40f,
            onValueChange = {
                onAction(SubtitlePreferencesUiEvent.UpdateLiveCaptionsTextSize(it.toInt()))
            },
        )
        ClickablePreferenceItem(
            title = stringResource(id = R.string.live_captions_text_color),
            description = stringResource(
                LIVE_CAPTION_COLORS.firstOrNull { it.first == prefs.liveCaptionsTextColor }?.second
                    ?: R.string.live_captions_color_white,
            ),
            icon = NextIcons.Style,
            enabled = enabled,
            onClick = {
                onAction(
                    SubtitlePreferencesUiEvent.ShowDialog(
                        SubtitlePreferenceDialog.LiveCaptionsColorDialog,
                    ),
                )
            },
        )
        PreferenceSwitch(
            title = stringResource(id = R.string.live_captions_background),
            description = stringResource(id = R.string.live_captions_background_desc),
            icon = NextIcons.Background,
            enabled = enabled,
            isChecked = prefs.liveCaptionsBackground,
            onClick = { onAction(SubtitlePreferencesUiEvent.ToggleLiveCaptionsBackground) },
        )
        PreferenceSlider(
            title = stringResource(id = R.string.live_captions_position),
            description = "${(prefs.liveCaptionsOffsetY * 100).toInt()}%",
            icon = NextIcons.SwipeVertical,
            enabled = enabled,
            value = prefs.liveCaptionsOffsetY,
            valueRange = 0f..0.5f,
            onValueChange = { onAction(SubtitlePreferencesUiEvent.UpdateLiveCaptionsOffset(it)) },
        )
        PreferenceSwitch(
            title = stringResource(id = R.string.live_captions_speculative),
            description = stringResource(id = R.string.live_captions_speculative_desc),
            icon = NextIcons.Language,
            enabled = enabled,
            isChecked = prefs.liveCaptionsSpeculativeTranslation,
            onClick = {
                onAction(SubtitlePreferencesUiEvent.ToggleLiveCaptionsSpeculativeTranslation)
            },
        )
        ClickablePreferenceItem(
            title = stringResource(id = R.string.live_captions_asr_engine),
            description = stringResource(prefs.liveCaptionsAsrEngine.labelRes()),
            icon = NextIcons.Language,
            enabled = enabled,
            onClick = {
                onAction(
                    SubtitlePreferencesUiEvent.ShowDialog(
                        SubtitlePreferenceDialog.LiveCaptionsAsrEngineDialog,
                    ),
                )
            },
        )
        val translator = prefs.liveCaptionsTranslator
        ClickablePreferenceItem(
            title = stringResource(id = R.string.live_captions_translator),
            description = if (translator == LiveCaptionsTranslator.CTRANSLATE2 &&
                !state.isCTranslate2Available
            ) {
                stringResource(id = R.string.live_captions_translator_ct2_unavailable)
            } else {
                stringResource(translator.labelRes())
            },
            icon = NextIcons.Language,
            enabled = enabled,
            onClick = {
                onAction(
                    SubtitlePreferencesUiEvent.ShowDialog(
                        SubtitlePreferenceDialog.LiveCaptionsTranslatorDialog,
                    ),
                )
            },
        )
        ClickablePreferenceItem(
            title = stringResource(id = R.string.live_captions_mlkit_model),
            description = when {
                state.mlKitDownloading -> stringResource(
                    R.string.live_captions_setup_downloading_item,
                    stringResource(R.string.live_captions_mlkit_model),
                )

                state.mlKitFailed -> stringResource(R.string.live_captions_error_mlkit_download)

                state.mlKitReady == true -> stringResource(R.string.live_captions_mlkit_model_ready)

                state.mlKitReady == null -> stringResource(R.string.live_captions_mlkit_model_checking)

                else -> stringResource(
                    R.string.live_captions_mlkit_model_missing,
                    android.text.format.Formatter.formatShortFileSize(
                        context,
                        dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelCatalog.MLKIT_APPROX_BYTES,
                    ),
                )
            },
            icon = NextIcons.Language,
            enabled = state.mlKitReady != true && !state.mlKitDownloading,
            onClick = { onAction(SubtitlePreferencesUiEvent.DownloadMlKitModel) },
        )
        if (state.mlKitFailed && !state.mlKitDownloading) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                MlKitFailureDetail(state.mlKitFailure)
            }
        }
        if (translator == LiveCaptionsTranslator.CTRANSLATE2 && state.isCTranslate2Available) {
            ClickablePreferenceItem(
                title = stringResource(id = R.string.live_captions_ct2_dir),
                description = prefs.liveCaptionsCt2ModelDir.ifBlank {
                    stringResource(id = R.string.live_captions_ct2_dir_none)
                },
                icon = NextIcons.Folder,
                enabled = enabled,
                onClick = {
                    onAction(
                        SubtitlePreferencesUiEvent.ShowDialog(
                            SubtitlePreferenceDialog.LiveCaptionsCt2DirDialog,
                        ),
                    )
                },
            )
        }
        ClickablePreferenceItem(
            title = stringResource(id = R.string.live_captions_hf_token),
            description = stringResource(
                if (prefs.liveCaptionsHuggingFaceToken.isBlank()) {
                    R.string.live_captions_hf_token_none
                } else {
                    R.string.live_captions_hf_token_set
                },
            ),
            icon = NextIcons.Network,
            onClick = {
                onAction(
                    SubtitlePreferencesUiEvent.ShowDialog(
                        SubtitlePreferenceDialog.LiveCaptionsHfTokenDialog,
                    ),
                )
            },
        )
        val mirror = prefs.liveCaptionsModelMirror
        ClickablePreferenceItem(
            title = stringResource(id = R.string.live_captions_mirror),
            description = mirror.ifBlank {
                stringResource(id = R.string.live_captions_mirror_default)
            },
            icon = NextIcons.Network,
            onClick = {
                onAction(
                    SubtitlePreferencesUiEvent.ShowDialog(
                        SubtitlePreferenceDialog.LiveCaptionsMirrorDialog,
                    ),
                )
            },
        )
        val importFolder = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocumentTree(),
        ) { uri ->
            if (uri != null) onAction(SubtitlePreferencesUiEvent.ImportLiveCaptionsModels(uri))
        }
        val import = state.liveCaptionsImport
        ClickablePreferenceItem(
            title = stringResource(id = R.string.live_captions_import),
            description = when (import) {
                null -> stringResource(id = R.string.live_captions_import_desc)

                LiveCaptionsImportState.Running -> stringResource(
                    id = R.string.live_captions_import_running,
                )

                is LiveCaptionsImportState.Done -> when {
                    import.failed.isNotEmpty() -> stringResource(
                        R.string.live_captions_import_failed,
                        import.failed.joinToString(),
                    )

                    import.stillMissing == 0 -> stringResource(
                        R.string.live_captions_import_complete,
                    )

                    else -> stringResource(
                        R.string.live_captions_import_partial,
                        import.imported,
                        import.stillMissing,
                    )
                }
            },
            icon = NextIcons.Folder,
            enabled = import != LiveCaptionsImportState.Running,
            onClick = { importFolder.launch(null) },
        )
        val missing = state.liveCaptionsMissingBytes
        ClickablePreferenceItem(
            title = stringResource(id = R.string.live_captions_delete_models),
            description = if (missing == 0L) {
                stringResource(
                    R.string.live_captions_models_installed,
                    Formatter.formatShortFileSize(
                        context,
                        state.liveCaptionsTotalBytes,
                    ),
                )
            } else {
                stringResource(
                    R.string.live_captions_models_missing,
                    Formatter.formatShortFileSize(
                        context,
                        missing,
                    ),
                )
            },
            icon = NextIcons.Delete,
            enabled = missing < state.liveCaptionsTotalBytes,
            onClick = { onAction(SubtitlePreferencesUiEvent.DeleteLiveCaptionsModels) },
            isLastItem = true,
        )
    }
    ListSectionTitle(text = stringResource(id = R.string.live_captions_logging))
    Column(
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        PreferenceSwitch(
            title = stringResource(id = R.string.live_captions_verbose_logging),
            description = stringResource(id = R.string.live_captions_verbose_logging_desc),
            icon = NextIcons.BugReport,
            isChecked = prefs.liveCaptionsVerboseLogging,
            onClick = { onAction(SubtitlePreferencesUiEvent.ToggleLiveCaptionsVerboseLogging) },
            isFirstItem = true,
        )
        // developer option (off by default): normal captions are Persian only
        PreferenceSwitch(
            title = stringResource(id = R.string.live_captions_debug_english),
            description = stringResource(id = R.string.live_captions_debug_english_desc),
            icon = NextIcons.BugReport,
            isChecked = prefs.liveCaptionsDeveloperEnglish,
            onClick = { onAction(SubtitlePreferencesUiEvent.ToggleLiveCaptionsDeveloperEnglish) },
            isLastItem = true,
        )
    }
}

@Composable
private fun LiveCaptionsMirrorDialog(
    current: String,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
) {
    var url by rememberSaveable { mutableStateOf(current) }
    val valid =
        url.isBlank() || url.trim().let { it.startsWith("https://") || it.startsWith("http://") }
    NextDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.live_captions_mirror)) },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = stringResource(R.string.live_captions_mirror_desc))
                NextOutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            DoneButton(
                enabled = valid,
                onClick = { onDone(url) },
            )
        },
        dismissButton = { CancelButton(onClick = onDismiss) },
    )
}

@Composable
private fun LiveCaptionsHfTokenDialog(
    current: String,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
) {
    var token by rememberSaveable { mutableStateOf(current) }
    NextDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.live_captions_hf_token)) },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = stringResource(R.string.live_captions_hf_token_desc))
                NextOutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            DoneButton(
                enabled = token.isBlank() || token.trim().startsWith("hf_"),
                onClick = { onDone(token) },
            )
        },
        dismissButton = { CancelButton(onClick = onDismiss) },
    )
}

@Composable
private fun LiveCaptionsCt2DirDialog(
    current: String,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
) {
    var path by rememberSaveable { mutableStateOf(current) }
    NextDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.live_captions_ct2_dir)) },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = stringResource(R.string.live_captions_ct2_dir_desc))
                NextOutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            DoneButton(
                enabled = path.isBlank() || path.trim().startsWith("/"),
                onClick = { onDone(path) },
            )
        },
        dismissButton = { CancelButton(onClick = onDismiss) },
    )
}
