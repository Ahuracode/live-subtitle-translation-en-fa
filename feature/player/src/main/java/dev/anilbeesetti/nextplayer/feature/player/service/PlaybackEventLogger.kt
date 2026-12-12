package dev.anilbeesetti.nextplayer.feature.player.service

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import dev.anilbeesetti.nextplayer.core.common.Logger
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog

/**
 * Writes what a bug report needs about playback to the app log: which kind of media was opened
 * (scheme, file extension and mime type; the full address only with detailed logging, since it
 * names the user's files), its duration, the tracks with their codecs, state changes and errors.
 */
internal class PlaybackEventLogger(private val player: Player) : Player.Listener {

    private var durationLoggedFor: String? = null

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (mediaItem == null) {
            Logger.logInfo(
                TAG,
                "media closed",
            )
            return
        }
        durationLoggedFor = null
        Logger.logInfo(
            TAG,
            "media opened (${transitionReason(reason)}): " +
                describeMedia(
                    uri = mediaItem.localConfiguration?.uri?.toString(),
                    mimeType = mediaItem.localConfiguration?.mimeType,
                    detailed = AppLog.detailedLogging.value,
                ),
        )
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        Logger.logDebug(
            TAG,
            "state ${stateName(playbackState)}",
        )
        val id = player.currentMediaItem?.mediaId
        if (playbackState == Player.STATE_READY && durationLoggedFor != id) {
            durationLoggedFor = id
            val duration = player.duration
            Logger.logInfo(
                TAG,
                "ready: duration=${if (duration == C.TIME_UNSET) "unknown" else "${duration}ms"}" +
                    ", seekable=${player.isCurrentMediaItemSeekable}" +
                    ", live=${player.isCurrentMediaItemLive}",
            )
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        Logger.logDebug(
            TAG,
            "playing=$isPlaying at ${player.currentPosition}ms",
        )
    }

    override fun onTracksChanged(tracks: Tracks) {
        if (tracks.groups.isEmpty()) return
        val lines = tracks.groups.mapIndexed { index, group ->
            val formats = (0 until group.length).joinToString(" | ") { track ->
                describeFormat(group.getTrackFormat(track)) +
                    if (group.isTrackSelected(track)) " [selected]" else ""
            }
            "  #$index ${trackTypeName(group.type)} supported=${group.isSupported}: $formats"
        }
        Logger.logInfo(
            TAG,
            "tracks:\n" + lines.joinToString("\n"),
        )
    }

    override fun onPlayerError(error: PlaybackException) {
        Logger.logError(
            TAG,
            "playback error ${error.errorCodeName} (${error.errorCode}) " +
                "at ${player.currentPosition}ms: ${error.message}",
            error,
        )
    }

    companion object {
        private const val TAG = "Playback"

        /** "file .mkv (video/x-matroska)"; the full [uri] only when [detailed]. */
        fun describeMedia(uri: String?, mimeType: String?, detailed: Boolean): String {
            if (uri == null) return "no uri"
            val scheme = uri.substringBefore(
                ':',
                missingDelimiterValue = "?",
            )
            val path = uri.substringBefore('?').substringBefore('#')
            val name = path.substringAfterLast('/')
            val extension = name.substringAfterLast(
                '.',
                missingDelimiterValue = "",
            )
                .takeIf { it.isNotEmpty() && it.length <= MAX_EXTENSION_LENGTH }
            return buildString {
                append(scheme)
                append(' ')
                append(if (extension != null) ".${extension.lowercase()}" else "(no extension)")
                if (mimeType != null) append(" ($mimeType)")
                if (detailed) append(" uri=$uri")
            }
        }

        fun describeFormat(format: Format): String = buildList {
            add(format.sampleMimeType ?: format.containerMimeType ?: "unknown")
            format.codecs?.let { add("codecs=$it") }
            if (format.width > 0 && format.height > 0) add("${format.width}x${format.height}")
            if (format.frameRate > 0) add("${format.frameRate}fps")
            if (format.channelCount > 0) add("${format.channelCount}ch")
            if (format.sampleRate > 0) add("${format.sampleRate}Hz")
            if (format.bitrate > 0) add("${format.bitrate}bps")
            format.language?.let { add("lang=$it") }
        }.joinToString(" ")

        private fun trackTypeName(type: Int) = when (type) {
            C.TRACK_TYPE_VIDEO -> "video"
            C.TRACK_TYPE_AUDIO -> "audio"
            C.TRACK_TYPE_TEXT -> "text"
            C.TRACK_TYPE_IMAGE -> "image"
            C.TRACK_TYPE_METADATA -> "metadata"
            else -> "type$type"
        }

        private fun stateName(state: Int) = when (state) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> "$state"
        }

        private fun transitionReason(reason: Int) = when (reason) {
            Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "repeat"
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "auto"
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "seek"
            Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "playlist changed"
            else -> "reason $reason"
        }

        private const val MAX_EXTENSION_LENGTH = 6
    }
}
