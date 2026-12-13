package dev.anilbeesetti.nextplayer.logs

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import dev.anilbeesetti.nextplayer.BuildConfig
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog
import dev.anilbeesetti.nextplayer.core.data.repository.PreferencesRepository
import dev.anilbeesetti.nextplayer.core.livecaptions.LiveCaptionsController
import java.util.Locale
import java.util.TimeZone
import org.koin.core.context.GlobalContext

/**
 * The facts a bug report starts with: build, device, memory and storage, live captions state
 * and the relevant settings. Written to the log at app start and put at the head of every
 * export. Reads files and system services: call off the main thread.
 */
object DebugContext {

    private const val BYTES_PER_MB = 1_048_576L

    fun build(context: Context): String = buildString {
        appendLine("[app]")
        appendLine("Package: ${context.packageName}")
        appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Build type: ${BuildConfig.BUILD_TYPE}")
        appendLine("Git commit: ${BuildConfig.GIT_SHA}")
        runCatching {
            context.packageManager.getPackageInfo(
                context.packageName,
                0,
            )
        }.getOrNull()?.let { info ->
            appendLine("Installed: ${AppLog.formatStamp(info.firstInstallTime)}")
            appendLine("Updated: ${AppLog.formatStamp(info.lastUpdateTime)}")
        }
        appendLine("Process: pid ${android.os.Process.myPid()}")
        appendLine("Detailed logging: ${AppLog.detailedLogging.value}")
        appendLine()
        appendLine("[device]")
        appendLine(
            "Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}, ${Build.PRODUCT})",
        )
        appendLine("Hardware: ${Build.HARDWARE} / ${Build.BOARD}")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Build id: ${Build.DISPLAY}")
        appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
        appendLine("CPU cores: ${Runtime.getRuntime().availableProcessors()}")
        appendLine(
            "NNAPI: ${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) "yes" else "no"}",
        )
        appendLine("Locale: ${Locale.getDefault().toLanguageTag()}")
        appendLine("Time zone: ${TimeZone.getDefault().id}")
        appendMemory(context)
        appendLine()
        appendLine("[live captions]")
        appendLiveCaptions()
        appendLine()
        appendLine("[settings]")
        appendSettings()
    }.trimEnd()

    private fun StringBuilder.appendMemory(context: Context) {
        val activityManager = context.getSystemService(ActivityManager::class.java)
        if (activityManager != null) {
            val memory = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo)
            appendLine(
                "RAM: ${memory.availMem / BYTES_PER_MB} MB available of " +
                    "${memory.totalMem / BYTES_PER_MB} MB, low=${memory.lowMemory}, " +
                    "app limit ${activityManager.memoryClass} MB " +
                    "(large ${activityManager.largeMemoryClass} MB)",
            )
        }
        val runtime = Runtime.getRuntime()
        appendLine(
            "Heap: ${(runtime.totalMemory() - runtime.freeMemory()) / BYTES_PER_MB} MB used, " +
                "max ${runtime.maxMemory() / BYTES_PER_MB} MB",
        )
        runCatching {
            val stats = StatFs(Environment.getDataDirectory().absolutePath)
            appendLine(
                "Storage: ${stats.availableBytes / BYTES_PER_MB} MB free " +
                    "of ${stats.totalBytes / BYTES_PER_MB} MB",
            )
        }
        val power = context.getSystemService(PowerManager::class.java)
        if (power != null) appendLine("Battery saver: ${power.isPowerSaveMode}")
    }

    private fun StringBuilder.appendLiveCaptions() {
        val controller = runCatching {
            GlobalContext.get().get<LiveCaptionsController>()
        }.getOrNull()
        if (controller == null) {
            appendLine("(not available)")
            return
        }
        appendLine(runCatching { controller.diagnostics() }.getOrElse { "error: $it" })
    }

    private fun StringBuilder.appendSettings() {
        val preferences = runCatching {
            GlobalContext.get().get<PreferencesRepository>()
        }.getOrNull()
        if (preferences == null) {
            appendLine("(not available)")
            return
        }
        val player = preferences.playerPreferences.value
        appendLine("Live captions on: ${player.liveCaptionsEnabled}")
        appendLine("Speech recognizer: ${player.liveCaptionsAsrEngine}")
        appendLine("Translator: ${player.liveCaptionsTranslator}")
        appendLine("Speculative translation: ${player.liveCaptionsSpeculativeTranslation}")
        appendLine("English debug line: ${player.liveCaptionsDeveloperEnglish}")
        appendLine("Verbose captions logging: ${player.liveCaptionsVerboseLogging}")
        appendLine("Model mirror set: ${player.liveCaptionsModelMirror.isNotBlank()}")
        if (AppLog.detailedLogging.value) {
            // every setting, only with detailed logging (it includes folder paths)
            appendLine("Player: $player")
            appendLine("Application: ${preferences.applicationPreferences.value}")
        }
    }
}
