package dev.anilbeesetti.nextplayer.feature.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import dev.anilbeesetti.nextplayer.core.livecaptions.CaptionTimeline
import dev.anilbeesetti.nextplayer.core.livecaptions.LiveCaptionsController
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelCatalog
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelGroup
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment
import dev.anilbeesetti.nextplayer.core.livecaptions.text.PersianText
import dev.anilbeesetti.nextplayer.core.model.LiveCaptionsDisplayMode
import dev.anilbeesetti.nextplayer.core.ui.R
import kotlinx.coroutines.delay

/** How the user styled live captions (from player preferences). */
data class LiveCaptionsStyle(
    val enabled: Boolean,
    val mode: LiveCaptionsDisplayMode,
    val textSizeSp: Int,
    val textColor: Int,
    val background: Boolean,
    /** Distance from the bottom of the video, as a fraction of its height. */
    val offsetY: Float,
)

/**
 * Live captions on top of the video. [modifier] must give the video's own bounds, so captions
 * never leave the picture. Captions are chosen by the player's position (media clock), polled
 * while the overlay is visible.
 */
@Composable
fun LiveCaptionsOverlay(
    controller: LiveCaptionsController,
    player: Player,
    style: LiveCaptionsStyle,
    onDisable: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!style.enabled) return
    val snapshot by controller.captions.collectAsStateWithLifecycle()
    val status by controller.status.collectAsStateWithLifecycle()
    var positionMs by remember { mutableLongStateOf(player.currentPosition) }
    LaunchedEffect(player) {
        while (true) {
            positionMs = player.currentPosition
            delay(if (player.isPlaying) 80 else 250)
        }
    }

    (status as? LiveCaptionsStatus.ModelsMissing)?.let { missing ->
        ModelDownloadDialog(
            missingBytes = missing.missingBytes,
            onDownload = controller::downloadModels,
            onDismiss = onDisable,
        )
    }

    val segment = CaptionTimeline.visibleAt(
        snapshot,
        positionMs,
    )
    BoxWithConstraints(modifier) {
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(
                    bottom = maxHeight * style.offsetY.coerceIn(
                        0f,
                        0.8f,
                    ),
                )
                .padding(horizontal = 12.dp)
                .widthIn(max = maxWidth * 0.92f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            statusText(status)?.let { text ->
                StatusChip(
                    text = text,
                    // a download can take a while: let the user stop it from the player
                    actionLabel = if (status is LiveCaptionsStatus.Downloading) {
                        stringResource(R.string.live_captions_cancel_download)
                    } else {
                        null
                    },
                    onAction = controller::cancelDownload,
                )
            }
            if (segment != null) {
                CaptionLines(
                    segment,
                    style,
                )
            }
        }
    }
}

@Composable
private fun statusText(status: LiveCaptionsStatus): String? = when (status) {
    is LiveCaptionsStatus.Downloading -> stringResource(
        R.string.live_captions_downloading,
        if (status.totalBytes >
            0
        ) {
            (status.downloadedBytes * 100 / status.totalBytes).toInt()
        } else {
            0
        },
    )

    LiveCaptionsStatus.Loading -> stringResource(R.string.live_captions_loading)

    is LiveCaptionsStatus.Error -> when (status.reason) {
        LiveCaptionsStatus.Reason.NATIVE_LIBRARY_MISSING -> stringResource(
            R.string.live_captions_error_unsupported,
        )

        LiveCaptionsStatus.Reason.DOWNLOAD_FAILED -> stringResource(
            R.string.live_captions_error_download,
        )

        LiveCaptionsStatus.Reason.INTEGRITY_CHECK_FAILED -> stringResource(
            R.string.live_captions_error_integrity,
        )

        LiveCaptionsStatus.Reason.RUNTIME_FAILED -> stringResource(
            R.string.live_captions_error_runtime,
        )

        LiveCaptionsStatus.Reason.NOT_ENOUGH_SPACE -> stringResource(
            R.string.live_captions_error_space,
        )

        LiveCaptionsStatus.Reason.AUDIO_UNAVAILABLE -> stringResource(
            R.string.live_captions_error_audio,
        )

        LiveCaptionsStatus.Reason.IMPORT_FAILED -> stringResource(
            R.string.live_captions_error_import,
            status.detail.orEmpty(),
        )

        else -> stringResource(R.string.live_captions_error_load)
    }

    LiveCaptionsStatus.UnsupportedLanguage -> stringResource(
        R.string.live_captions_language_unsupported,
    )

    else -> null
}

@Composable
private fun StatusChip(text: String, actionLabel: String? = null, onAction: () -> Unit = {}) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .background(
                Color.Black.copy(alpha = 0.55f),
                RoundedCornerShape(12.dp),
            )
            .padding(
                start = 10.dp,
                end = if (actionLabel != null) 2.dp else 10.dp,
                top = 4.dp,
                bottom = 4.dp,
            ),
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = 12.sp,
        )
        if (actionLabel != null) {
            TextButton(
                onClick = onAction,
                contentPadding = PaddingValues(
                    horizontal = 8.dp,
                    vertical = 0.dp,
                ),
                modifier = Modifier.heightIn(min = 32.dp),
            ) {
                Text(
                    text = actionLabel,
                    color = Color(0xFF8AB4F8),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

/** The lines to show for [segment] in the chosen mode, each with its own direction. */
internal fun captionLines(
    segment: SubtitleSegment,
    mode: LiveCaptionsDisplayMode,
): List<CaptionLine> {
    val original = segment.originalText
    val isPersian = segment.language == CaptionLanguage.PERSIAN
    val originalLine = if (isPersian) {
        CaptionLine(
            PersianText.forDisplay(original),
            rtl = true,
            pending = !segment.isFinal,
        )
    } else {
        CaptionLine(
            original,
            rtl = false,
            pending = !segment.isFinal,
        )
    }
    // a draft's speculative translation (or a final's, until its own translation arrives) is
    // shown as pending
    val translation = segment.translatedText?.takeIf { it.isNotBlank() }
        ?.let {
            CaptionLine(
                PersianText.forDisplay(it),
                rtl = true,
                pending = segment.status != SegmentStatus.DONE,
            )
        }
    return when (mode) {
        LiveCaptionsDisplayMode.ORIGINAL -> listOf(originalLine)

        LiveCaptionsDisplayMode.PERSIAN -> when {
            isPersian -> listOf(originalLine)

            // the translation was skipped (a speculative one covers only part of the sentence),
            // or an unknown language: show what was said
            segment.language == CaptionLanguage.UNKNOWN ||
                segment.status == SegmentStatus.TRANSLATION_SKIPPED ->
                listOf(originalLine)

            translation != null -> listOf(translation)

            else -> emptyList() // English still being recognized / translated
        }

        LiveCaptionsDisplayMode.DUAL -> listOfNotNull(
            originalLine,
            translation,
        )
    }
}

internal data class CaptionLine(val text: String, val rtl: Boolean, val pending: Boolean)

@Composable
private fun CaptionLines(segment: SubtitleSegment, style: LiveCaptionsStyle) {
    val color = Color(style.textColor)
    for (line in captionLines(
        segment,
        style.mode,
    )) {
        val direction = if (line.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            Box(
                modifier = if (style.background) {
                    Modifier
                        .background(
                            Color.Black.copy(alpha = 0.6f),
                            RoundedCornerShape(6.dp),
                        )
                        .padding(
                            horizontal = 8.dp,
                            vertical = 2.dp,
                        )
                } else {
                    Modifier
                },
            ) {
                Text(
                    text = line.text,
                    style = TextStyle(
                        color = if (line.pending) color.copy(alpha = 0.8f) else color,
                        fontSize = style.textSizeSp.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        textDirection = if (line.rtl) TextDirection.Rtl else TextDirection.Ltr,
                        shadow = if (style.background) {
                            null
                        } else {
                            Shadow(
                                Color.Black,
                                blurRadius = 6f,
                            )
                        },
                    ),
                    maxLines = 3,
                )
            }
        }
    }
}

@Composable
private fun ModelDownloadDialog(missingBytes: Long, onDownload: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    fun size(bytes: Long) = android.text.format.Formatter.formatShortFileSize(
        context,
        bytes,
    )
    fun groupBytes(g: ModelGroup) =
        ModelCatalog.ALL.filter { it.group == g }.sumOf { it.downloadBytes }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.live_captions_download_title)) },
        text = {
            Text(
                stringResource(
                    R.string.live_captions_download_message,
                    size(missingBytes),
                    size(groupBytes(ModelGroup.SPEECH)),
                    size(groupBytes(ModelGroup.TRANSLATION)),
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onDownload) {
                Text(stringResource(R.string.live_captions_download))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.live_captions_not_now)) }
        },
    )
}
