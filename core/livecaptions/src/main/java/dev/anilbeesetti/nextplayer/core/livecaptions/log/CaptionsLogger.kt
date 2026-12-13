package dev.anilbeesetti.nextplayer.core.livecaptions.log

/**
 * Structured front end of the live captions log. It does not store anything itself: every line
 * goes to [sink], which in the app writes to logcat and to the app-wide
 * [dev.anilbeesetti.nextplayer.core.common.logs.AppLog] trail, so live caption events show up
 * (with crash reports and the rest of the app) on the System logs screen and in its .txt export.
 *
 * What it adds on top of a plain logger:
 * - stable pipeline milestone ids ([Event], such as `TRANSLATION_DROPPED`) at the start of a
 *   line, so a log can be searched for them whatever the message says;
 * - the media position, stream epoch and recognizer session on every line;
 * - a verbose switch (off by default, a user setting): DEBUG/VERBOSE lines (every draft
 *   translation, why a caption is hidden) and the caption text itself are only logged, and only
 *   built, when it is on. Off, a line about caption text carries only its length.
 */
class CaptionsLogger(
    private val sink: (Level, String, String, Throwable?) -> Unit = { _, _, _, _ -> },
) {
    enum class Level(val letter: Char) {
        VERBOSE('V'),
        DEBUG('D'),
        INFO('I'),
        WARN('W'),
        ERROR('E'),
    }

    /** Pipeline stage a line is about. */
    enum class Stage { MODELS, AUDIO, VAD, ASR, STABILIZER, TRANSLATOR, OVERLAY, PERF, APP }

    /** Stable ids of pipeline milestones, written at the start of their lines. */
    enum class Event(val stage: Stage) {
        AUDIO_CAPTURE_STARTED(Stage.AUDIO),
        AUDIO_PCM_RECEIVED(Stage.AUDIO),
        AUDIO_UNAVAILABLE(Stage.AUDIO),
        ASR_INITIALIZED(Stage.ASR),
        ASR_FAILED(Stage.ASR),
        ASR_PARTIAL(Stage.ASR),
        ASR_FINAL(Stage.ASR),
        TRANSLATOR_INITIALIZED(Stage.TRANSLATOR),
        TRANSLATOR_FAILED(Stage.TRANSLATOR),
        TRANSLATION_QUEUED(Stage.TRANSLATOR),
        TRANSLATION_STARTED(Stage.TRANSLATOR),
        TRANSLATION_COMPLETED(Stage.TRANSLATOR),
        TRANSLATION_FAILED(Stage.TRANSLATOR),
        TRANSLATION_DROPPED(Stage.TRANSLATOR),
        TRANSLATION_CANCELLED(Stage.TRANSLATOR),
        SEGMENT_CREATED(Stage.STABILIZER),
        SUBTITLE_PUBLISHED(Stage.OVERLAY),
        SUBTITLE_HIDDEN(Stage.OVERLAY),
        NATIVE_LIBRARY_MISSING(Stage.APP),
        MODELS_CHECKED(Stage.MODELS),
        METRICS(Stage.PERF),
    }

    /** Detailed logging: DEBUG/VERBOSE lines and caption text. Off by default. */
    @Volatile
    var verbose: Boolean = false

    /** Media position of the newest audio, added to every line (-1: unknown). */
    @Volatile
    var positionMs: Long = -1

    /** Stream epoch (bumps on seek / new item) and recognizer session number, added to lines. */
    @Volatile
    var epoch: Int = -1

    @Volatile
    var session: Int = -1

    fun isLoggable(level: Level): Boolean = verbose || level >= Level.INFO

    fun log(level: Level, stage: Stage, message: String, error: Throwable? = null) {
        if (!isLoggable(level)) return
        runCatching {
            sink(
                level,
                tag(stage),
                format(message),
                error,
            )
        }
    }

    /** A milestone line: "EVENT message", at [level]. */
    fun event(level: Level, event: Event, message: String, error: Throwable? = null) {
        if (!isLoggable(level)) return
        log(
            level,
            event.stage,
            "${event.name} $message",
            error,
        )
    }

    /** A frequent milestone (partials, published drafts, PCM): built only when verbose. */
    inline fun eventV(event: Event, message: () -> String) {
        if (isLoggable(Level.DEBUG)) {
            event(
                Level.DEBUG,
                event,
                message(),
            )
        }
    }

    inline fun v(stage: Stage, message: () -> String) {
        if (isLoggable(Level.VERBOSE)) {
            log(
                Level.VERBOSE,
                stage,
                message(),
            )
        }
    }

    inline fun d(stage: Stage, message: () -> String) {
        if (isLoggable(Level.DEBUG)) {
            log(
                Level.DEBUG,
                stage,
                message(),
            )
        }
    }

    fun i(stage: Stage, message: String) = log(
        Level.INFO,
        stage,
        message,
    )

    fun w(stage: Stage, message: String, error: Throwable? = null) = log(
        Level.WARN,
        stage,
        message,
        error,
    )

    fun e(stage: Stage, message: String, error: Throwable? = null) = log(
        Level.ERROR,
        stage,
        message,
        error,
    )

    /** Caption text in a line: the text itself only when verbose, otherwise its length. */
    fun text(value: String?): String = when {
        value == null -> "null"
        verbose -> "\"$value\""
        else -> "<${value.length} chars>"
    }

    /** "[pos=12.3s ep=2 sess=7] message" (the context part only when known). */
    internal fun format(message: String): String {
        val pos = positionMs
        if (pos < 0 && epoch < 0 && session < 0) return message
        val sb = StringBuilder(32 + message.length).append('[')
        if (pos >= 0) {
            sb.append("pos=").append(pos / 1000).append('.').append(pos % 1000 / 100).append("s ")
        }
        if (epoch >= 0) sb.append("ep=").append(epoch).append(' ')
        if (session >= 0) sb.append("sess=").append(session).append(' ')
        sb.setLength(sb.length - 1)
        return sb.append("] ").append(message).toString()
    }

    companion object {
        fun tag(stage: Stage) = "LiveCaptions/${stage.name}"

        /** Logs nowhere; the default for engines built without one (tests). */
        val NONE = CaptionsLogger()
    }
}
