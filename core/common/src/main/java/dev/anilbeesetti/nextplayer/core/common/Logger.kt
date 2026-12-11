package dev.anilbeesetti.nextplayer.core.common

import android.util.Log
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog

object Logger {

    fun logDebug(tag: String, message: String) {
        Log.d(
            "Logger - $tag",
            message,
        )
        AppLog.record(
            level = 'D',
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
            level = 'I',
            tag = tag,
            message = message,
        )
    }

    fun logError(tag: String, message: String) {
        Log.e(
            "Logger - $tag",
            message,
        )
        AppLog.record(
            level = 'E',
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
            level = 'E',
            tag = tag,
            message = message,
            stack = error.stackTraceToString(),
        )
    }
}
