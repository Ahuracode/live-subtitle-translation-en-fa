package dev.anilbeesetti.nextplayer.core.model

import kotlinx.serialization.Serializable

@Serializable
data class PlayerPreferences(
    val resume: Resume = Resume.YES,
    val rememberPlayerBrightness: Boolean = false,
    val playerBrightness: Float = 0.5f,
    val minDurationForFastSeek: Long = 120000L,
    val rememberSelections: Boolean = true,
    val playerScreenOrientation: ScreenOrientation = ScreenOrientation.VIDEO_ORIENTATION,
    val playerVideoZoom: VideoContentScale = VideoContentScale.BEST_FIT,
    val defaultPlaybackSpeed: Float = 1.0f,
    val autoplay: Boolean = true,
    val enableTunneledPlayback: Boolean = false,
    val autoPip: Boolean = true,
    val autoBackgroundPlay: Boolean = false,
    val loopMode: LoopMode = LoopMode.OFF,

    // Controls (Gestures)
    @Deprecated(
        message =
            "Use individual enableVolumeSwipeGesture and enableBrightnessSwipeGesture instead",
    )
    val useSwipeControls: Boolean = true,
    val enableVolumeSwipeGesture: Boolean = true,
    val enableBrightnessSwipeGesture: Boolean = true,
    val useSeekControls: Boolean = true,
    val useZoomControls: Boolean = true,
    val enablePanGesture: Boolean = false,
    val doubleTapGesture: DoubleTapGesture = DoubleTapGesture.BOTH,
    val useLongPressControls: Boolean = false,
    val longPressControlsSpeed: Float = 2.0f,
    val seekIncrement: Int = DEFAULT_SEEK_INCREMENT,
    val seekSensitivity: Float = DEFAULT_SEEK_SENSITIVITY,
    val volumeGestureSensitivity: Float = DEFAULT_VOLUME_GESTURE_SENSITIVITY,
    val brightnessGestureSensitivity: Float = DEFAULT_BRIGHTNESS_GESTURE_SENSITIVITY,

    // Player Interface
    val controllerAutoHideTimeout: Int = DEFAULT_CONTROLLER_AUTO_HIDE_TIMEOUT,
    val controlButtonsPosition: ControlButtonsPosition = ControlButtonsPosition.LEFT,
    val hidePlayerButtonsBackground: Boolean = false,
    val useMaterialYouControls: Boolean = false,
    val showRemainingTime: Boolean = false,

    // Audio Preferences
    val preferredAudioLanguage: String = "",
    val pauseOnHeadsetDisconnect: Boolean = true,
    val requireAudioFocus: Boolean = true,
    val showSystemVolumePanel: Boolean = true,
    val enableVolumeBoost: Boolean = false,

    // Subtitle Preferences
    val useSystemCaptionStyle: Boolean = false,
    val preferredSubtitleLanguage: String = "",
    val subtitleTextEncoding: String = "",
    val subtitleTextSize: Int = DEFAULT_SUBTITLE_TEXT_SIZE,
    val subtitleBackground: Boolean = false,
    val subtitleFont: Font = Font.DEFAULT,
    val subtitleTextBold: Boolean = true,
    val applyEmbeddedStyles: Boolean = true,
    // Vertical distance from the default subtitle spot, as a fraction of the player height.
    val subtitleOffsetY: Float = 0f,

    // Live captions (offline speech recognition + English to Persian translation). Only the
    // Persian translation is ever shown (the English text only with the debug option below).
    // On by default: live captions are what this app is for, and the first screen makes the user
    // download their models; with this off nothing showed until the player menu switch was found.
    // Stored preferences omit default values (Json encodeDefaults = false), so installs that never
    // turned captions on explicitly get the new default after the update.
    val liveCaptionsEnabled: Boolean = true,
    val liveCaptionsTextSize: Int = DEFAULT_LIVE_CAPTIONS_TEXT_SIZE,
    val liveCaptionsTextColor: Int = DEFAULT_LIVE_CAPTIONS_TEXT_COLOR,
    val liveCaptionsBackground: Boolean = true,
    // Distance of the captions from the bottom of the video, as a fraction of the video height.
    val liveCaptionsOffsetY: Float = DEFAULT_LIVE_CAPTIONS_OFFSET_Y,
    // Base URL of a mirror for the caption models (blank: the upstream hosts).
    val liveCaptionsModelMirror: String = "",
    // Optional Hugging Face read token (an account with access to the gated VoxNexus model):
    // VoxNexus is then downloaded from Hugging Face instead of the project's GitHub release.
    val liveCaptionsHuggingFaceToken: String = "",
    // Translate the sentence being spoken and show a Persian draft before it is final.
    val liveCaptionsSpeculativeTranslation: Boolean = true,
    // Translator: Google ML Kit by default since round 7. Stored preferences omit defaults, so
    // installs that never picked a translator get ML Kit; an explicit earlier choice is kept.
    val liveCaptionsTranslator: LiveCaptionsTranslator = LiveCaptionsTranslator.MLKIT,
    // Speech recognizer: automatic (default: VoxNexus when downloaded), VoxNexus, Zipformer or tinyasr.
    val liveCaptionsAsrEngine: LiveCaptionsAsrEngine = LiveCaptionsAsrEngine.AUTO,
    // CTranslate2 model folder (absolute path), for LiveCaptionsTranslator.CTRANSLATE2.
    val liveCaptionsCt2ModelDir: String = "",
    // Developer option, off by default: also show the recognized English text (tests recognition
    // apart from translation). Normal captions are Persian only. Stored under a new key since
    // 0.21.6: a value saved by the old "Show English text (debug)" switch
    // (liveCaptionsShowEnglishDebug) is ignored, so no update turns English on.
    val liveCaptionsDeveloperEnglish: Boolean = false,
    // Detailed live captions log (every draft, overlay decisions, caption text).
    val liveCaptionsVerboseLogging: Boolean = false,
) {

    companion object {
        const val DEFAULT_SEEK_INCREMENT = 10
        const val DEFAULT_SEEK_SENSITIVITY = 0.50f
        const val DEFAULT_VOLUME_GESTURE_SENSITIVITY = 0.50f
        const val DEFAULT_BRIGHTNESS_GESTURE_SENSITIVITY = 0.50f
        const val DEFAULT_SUBTITLE_TEXT_SIZE = 20
        const val DEFAULT_CONTROLLER_AUTO_HIDE_TIMEOUT = 4
        const val DEFAULT_LIVE_CAPTIONS_TEXT_SIZE = 18
        const val DEFAULT_LIVE_CAPTIONS_TEXT_COLOR = 0xFFFFFFFF.toInt()
        const val DEFAULT_LIVE_CAPTIONS_OFFSET_Y = 0.06f
    }
}
