package dev.anilbeesetti.nextplayer.core.common

import android.util.Log
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog
import dev.anilbeesetti.nextplayer.core.common.logs.LogLevel

/**
 * App logger: every line goes to logcat and to [AppLog] (memory + persistent log file).
 * DEBUG lines reach [AppLog] only with detailed logging on.
 */
object Logger {

    fun logDebug(tag: String, message: String) {
        Log.d(
            "Logger - $tag",
            message,
        )
        AppLog.record(
            level = LogLevel.DEBUG,
            tag = tag,
            message = message,
        )
    }

    fun logInfo(tag: String, message: String) {
        Log.i(
            "Logger - $tag",
            message,
        )
        AppLog.record(
            level = LogLevel.INFO,
            tag = tag,
            message = message,
        )
    }

    fun logWarning(tag: String, message: String, error: Throwable? = null) {
        Log.w(
            "Logger - $tag",
            message,
            error,
        )
        AppLog.record(
            level = LogLevel.WARN,
            tag = tag,
            message = message,
            stack = error?.stackTraceToString(),
        )
    }

    fun logError(tag: String, message: String) {
        Log.e(
            "Logger - $tag",
            message,
        )
        AppLog.record(
            level = LogLevel.ERROR,
            tag = tag,
            message = message,
        )
    }

    fun logError(tag: String, message: String, error: Throwable) {
        Log.e(
            "Logger - $tag",
            message,
            error,
        )
        AppLog.record(
            level = LogLevel.ERROR,
            tag = tag,
            message = message,
            stack = error.stackTraceToString(),
        )
    }
}
