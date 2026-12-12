package dev.anilbeesetti.nextplayer.logs

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import dev.anilbeesetti.nextplayer.core.common.Logger
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog
import dev.anilbeesetti.nextplayer.core.common.logs.LogLevel

/**
 * Logs the app's lifecycle: activities created/destroyed (and, with detailed logging, every
 * other callback), the app going to the foreground or background, and memory pressure.
 */
class AppLifecycleLogger : Application.ActivityLifecycleCallbacks {

    private var startedActivities = 0

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        Logger.logInfo(
            TAG,
            "${activity.javaClass.simpleName} created" +
                if (savedInstanceState != null) " (restored)" else "",
        )
    }

    override fun onActivityStarted(activity: Activity) {
        Logger.logDebug(
            TAG,
            "${activity.javaClass.simpleName} started",
        )
        if (startedActivities++ == 0) {
            Logger.logInfo(
                TAG,
                "app in foreground",
            )
        }
    }

    override fun onActivityResumed(activity: Activity) {
        Logger.logDebug(
            TAG,
            "${activity.javaClass.simpleName} resumed",
        )
    }

    override fun onActivityPaused(activity: Activity) {
        Logger.logDebug(
            TAG,
            "${activity.javaClass.simpleName} paused",
        )
    }

    override fun onActivityStopped(activity: Activity) {
        Logger.logDebug(
            TAG,
            "${activity.javaClass.simpleName} stopped",
        )
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
        if (startedActivities == 0) {
            Logger.logInfo(
                TAG,
                "app in background",
            )
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        Logger.logInfo(
            TAG,
            "${activity.javaClass.simpleName} destroyed" +
                if (activity.isChangingConfigurations) " (configuration change)" else "",
        )
    }

    companion object {
        private const val TAG = "Lifecycle"
        private const val BYTES_PER_MB = 1_048_576L

        @Suppress("DEPRECATION")
        fun logTrimMemory(level: Int) {
            val name = when (level) {
                ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
                ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
                ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
                ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
                else -> "level $level"
            }
            val message = "onTrimMemory $name, ${heapSummary()}"
            // hiding the UI is routine; the rest is memory pressure
            if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                Logger.logDebug(
                    TAG,
                    message,
                )
            } else {
                Logger.logWarning(
                    TAG,
                    message,
                )
            }
        }

        fun logLowMemory() {
            Logger.logWarning(
                TAG,
                "onLowMemory, ${heapSummary()}",
            )
        }

        private fun heapSummary(): String {
            val runtime = Runtime.getRuntime()
            val used = (runtime.totalMemory() - runtime.freeMemory()) / BYTES_PER_MB
            return "heap $used/${runtime.maxMemory() / BYTES_PER_MB} MB"
        }
    }
}

/**
 * Warns when the main thread stops answering for [thresholdMs] (an ANR in the making), with
 * the main thread's stack at that moment. One daemon thread posts a no-op every second; cheap.
 */
class MainThreadWatchdog(private val thresholdMs: Long = DEFAULT_THRESHOLD_MS) :
    Thread("MainThreadWatchdog") {

    @Volatile
    private var lastTickMs = System.currentTimeMillis()
    private val handler = Handler(Looper.getMainLooper())

    init {
        isDaemon = true
    }

    override fun run() {
        var reported = false
        while (!isInterrupted) {
            handler.post { lastTickMs = System.currentTimeMillis() }
            try {
                sleep(INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
            val stalledMs = System.currentTimeMillis() - lastTickMs
            if (stalledMs >= thresholdMs && !reported) {
                reported = true
                val main = Looper.getMainLooper().thread
                AppLog.record(
                    level = LogLevel.WARN,
                    tag = "MainThreadWatchdog",
                    message = "main thread blocked for ${stalledMs}ms (state ${main.state})",
                    stack = main.stackTrace.joinToString("\n") { "at $it" },
                )
            } else if (stalledMs < thresholdMs && reported) {
                reported = false
                Logger.logInfo(
                    "MainThreadWatchdog",
                    "main thread responsive again",
                )
            }
        }
    }

    companion object {
        const val DEFAULT_THRESHOLD_MS = 4_000L
        private const val INTERVAL_MS = 1_000L
    }
}
