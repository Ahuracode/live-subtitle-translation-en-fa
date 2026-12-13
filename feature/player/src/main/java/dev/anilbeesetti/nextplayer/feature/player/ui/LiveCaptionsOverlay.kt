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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import dev.anilbeesetti.nextplayer.core.livecaptions.CaptionSnapshot
import dev.anilbeesetti.nextplayer.core.livecaptions.CaptionTimeline
import dev.anilbeesetti.nextplayer.core.livecaptions.LiveCaptionsController
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelCatalog
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelGroup
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment
import dev.anilbeesetti.nextplayer.core.livecaptions.model.TranslatorStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.persianText
import dev.anilbeesetti.nextplayer.core.livecaptions.text.PersianText
import dev.anilbeesetti.nextplayer.core.ui.R
import kotlinx.coroutines.delay

/** How the user styled live captions (from player preferences). */
data class LiveCaptionsStyle(
    val enabled: Boolean,
    val textSizeSp: Int,
    val textColor: Int,
    val background: Boolean,
    /** Distance from the bottom of the video, as a fraction of its height. */
    val offsetY: Float,
    /**
     * Debug option (off by default): also show the recognized English text, to test speech
     * recognition apart from translation. Never on in normal use: captions are Persian only.
     */
    val showEnglishDebug: Boolean = false,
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
    val translatorStatus by controller.translatorStatus.collectAsStateWithLifecycle()
    var positionMs by remember { mutableLongStateOf(player.currentPosition) }
    var isPlaying by remember { mutableStateOf(player.isPlaying) }
    LaunchedEffect(player) {
        while (true) {
            positionMs = player.currentPosition
            isPlaying = player.isPlaying
            delay(if (player.isPlaying) 80 else 250)
        }
    }

    // "Not now" only closes the dialog (until the player is opened again); it never turns the
    // captions setting off (it used to call onDisable, which switched captions off for good)
    var downloadPromptDismissed by rememberSaveable { mutableStateOf(false) }
    (status as? LiveCaptionsStatus.ModelsMissing)?.takeIf { !downloadPromptDismissed }?.let { missing ->
        ModelDownloadDialog(
            missingBytes = missing.missingBytes,
            onDownload = controller::downloadModels,
            onDismiss = { downloadPromptDismissed = true },
        )
    }

    // only Persian is shown (the English recognition reaches the screen only in the debug mode)
    val shown = CaptionTimeline.persianAt(
        snapshot,
        positionMs,
    )
    val line = shown?.let(::captionLine)
    val english = if (style.showEnglishDebug) {
        CaptionTimeline.visibleAt(
            snapshot,
            positionMs,
        )?.originalText
    } else {
        null
    }
    // Why the screen shows no Persian line, logged once per change of reason (also without
    // verbose logging: it is the last stage, the one a "no captions" log must show), with the
    // media times of the captions around the player's position.
    val hiddenReason = if (line == null && status == LiveCaptionsStatus.Listening) {
        CaptionTimeline.hiddenReason(
            snapshot,
            positionMs,
        )
    } else {
        null
    }
    LaunchedEffect(hiddenReason) {
        hiddenReason?.let { reason ->
            controller.logger.event(
                CaptionsLogger.Level.INFO,
                CaptionsLogger.Event.SUBTITLE_HIDDEN,
                "no Persian line: $reason (${CaptionTimeline.describe(
                    snapshot,
                    positionMs,
                )})",
            )
        }
    }
    // the line on screen, logged when it changes to another caption
    val shownKey = shown?.let {
        if (it.isFinal) "final #${it.id}" else "draft at ${it.startTimeMs}ms"
    }
    LaunchedEffect(shownKey) {
        if (shown != null && shownKey != null) {
            controller.logger.event(
                CaptionsLogger.Level.INFO,
                CaptionsLogger.Event.SUBTITLE_PUBLISHED,
                "on screen: $shownKey at player ${positionMs}ms " +
                    "${controller.logger.text(shown.translatedText)} " +
                    "(${CaptionTimeline.describe(
                        snapshot,
                        positionMs,
                    )})",
            )
        }
    }
    val pipeline by controller.pipeline.collectAsStateWithLifecycle()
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
            translatorStatusText(translatorStatus)?.let { text ->
                StatusChip(text = text)
            }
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
            if (style.showEnglishDebug) {
                // debug: which stage the captions reached, without needing the log
                EnglishDebugCaption(
                    "${status.javaClass.simpleName} · audio ${pipeline.audioMs / 1000}s · " +
                        "asr ${pipeline.recognizedMs / 1000}s " +
                        "rtf ${"%.2f".format(
                            java.util.Locale.ROOT,
                            pipeline.realTimeFactor,
                        )} " +
                        "${pipeline.partials}p " +
                        "${pipeline.committedWords}w · fa ${pipeline.persian} · " +
                        "mt ${translatorStatus.javaClass.simpleName} · pos ${positionMs / 1000}s",
                    prefix = "",
                )
            }
            if (english != null) {
                EnglishDebugCaption(english)
            }
            when (
                captionHint(
                    status,
                    translatorStatus,
                    snapshot,
                    isPlaying,
                    lineShown = line != null,
                )
            ) {
                CaptionHint.LOADING_TRANSLATOR ->
                    StatusChip(text = stringResource(R.string.live_captions_loading_translator))

                CaptionHint.LISTENING ->
                    StatusChip(text = stringResource(R.string.live_captions_hint_listening))

                null -> Unit
            }
            if (line != null) {
                PersianCaption(
                    line,
                    style,
                )
            }
        }
    }
}

/** A status line shown in place of a caption, so the user sees the captions are working. */
internal enum class CaptionHint {
    /** Speech is being recognized, but the translation model is still loading. */
    LOADING_TRANSLATOR,

    /** Everything is ready and playing, but nothing was recognized yet in this stream. */
    LISTENING,
}

/**
 * Which [CaptionHint] to show, or null. Before, the screen stayed empty from the moment the
 * recognizer was ready until the first Persian line (the translator loading, the first sentence
 * being recognized and translated: several seconds, much longer on a slow phone), which looked
 * exactly like captions that do not work. Only shown while no caption at all exists yet: normal
 * pauses between sentences stay empty. Errors and loading of the recognizer have their own chips.
 */
internal fun captionHint(
    status: LiveCaptionsStatus,
    translatorStatus: TranslatorStatus,
    snapshot: CaptionSnapshot,
    isPlaying: Boolean,
    lineShown: Boolean,
): CaptionHint? {
    if (lineShown || status != LiveCaptionsStatus.Listening) return null
    return when (translatorStatus) {
        TranslatorStatus.Idle, TranslatorStatus.Loading -> CaptionHint.LOADING_TRANSLATOR

        is TranslatorStatus.Ready -> CaptionHint.LISTENING.takeIf {
            isPlaying && snapshot.finals.none { f -> f.persianText != null } &&
                snapshot.draft?.persianText == null
        }

        // their own error chips
        is TranslatorStatus.LoadFailed, is TranslatorStatus.Failing, is TranslatorStatus.NotReady -> null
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

        LiveCaptionsStatus.Reason.TRANSLATOR_DOWNLOAD_FAILED -> stringResource(
            R.string.live_captions_error_mlkit_download,
        )

        else -> stringResource(R.string.live_captions_error_load)
    }

    else -> null
}

/** The translator's trouble, shown apart from the recognizer's status (which may say "listening"). */
@Composable
private fun translatorStatusText(status: TranslatorStatus): String? = when (status) {
    is TranslatorStatus.NotReady -> stringResource(R.string.live_captions_error_mlkit_not_ready)
    is TranslatorStatus.LoadFailed -> stringResource(R.string.live_captions_error_translator_load)
    is TranslatorStatus.Failing -> stringResource(R.string.live_captions_error_translation)
    else -> null
}

/** Debug only: the recognized English text, small and left-to-right, above the Persian line. */
@Composable
private fun EnglishDebugCaption(text: String, prefix: String = "EN: ") {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Text(
            text = "$prefix$text",
            modifier = Modifier
                .background(
                    Color.Black.copy(alpha = 0.5f),
                    RoundedCornerShape(4.dp),
                )
                .padding(
                    horizontal = 6.dp,
                    vertical = 1.dp,
                ),
            color = Color(0xFFB0BEC5),
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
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

/**
 * The Persian line to show for [segment], or null while it has no Persian text. The recognized
 * English text is never shown. A draft's speculative translation (or a final's, until its own
 * translation arrives) is shown as pending.
 */
internal fun captionLine(segment: SubtitleSegment): CaptionLine? = segment.persianText?.let {
    CaptionLine(
        PersianText.forDisplay(it),
        pending = segment.status != SegmentStatus.DONE,
    )
}

internal data class CaptionLine(val text: String, val pending: Boolean)

@Composable
private fun PersianCaption(line: CaptionLine, style: LiveCaptionsStyle) {
    val color = Color(style.textColor)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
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
                    textDirection = TextDirection.Rtl,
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
                    size(ModelCatalog.MLKIT_APPROX_BYTES),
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
