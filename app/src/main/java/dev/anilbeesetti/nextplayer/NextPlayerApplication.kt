package dev.anilbeesetti.nextplayer

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import dev.anilbeesetti.nextplayer.core.common.Logger
import dev.anilbeesetti.nextplayer.core.common.di.DiQualifiers
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog
import dev.anilbeesetti.nextplayer.core.data.repository.NetworkConnectionRepository
import dev.anilbeesetti.nextplayer.core.livecaptions.LiveCaptionsMemoryPressure
import dev.anilbeesetti.nextplayer.core.media.network.keys.SshKeyStore
import dev.anilbeesetti.nextplayer.logs.AppLifecycleLogger
import dev.anilbeesetti.nextplayer.logs.DebugContext
import dev.anilbeesetti.nextplayer.logs.MainThreadWatchdog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.core.annotation.KoinApplication
import org.koin.core.qualifier.named
import org.koin.plugin.module.dsl.startKoin

@KoinApplication(modules = [AppModule::class])
class NextPlayerApplication :
    Application(),
    SingletonImageLoader.Factory {

    private val imageLoader: ImageLoader by inject()

    private val networkConnectionRepository: NetworkConnectionRepository by inject()

    private val sshKeyStore: SshKeyStore by inject()

    private val applicationScope: CoroutineScope by inject(
        qualifier = named(DiQualifiers.APPLICATION_SCOPE),
    )

    override fun onCreate() {
        super.onCreate()
        AppLog.install(context = this)
        registerActivityLifecycleCallbacks(AppLifecycleLogger())
        MainThreadWatchdog().start()
        startKoin<NextPlayerApplication> {
            allowOverride(override = false)
            androidContext(androidContext = this@NextPlayerApplication)
        }
        applicationScope.launch {
            // the debug context at the head of this session's log
            Logger.logInfo(
                tag = TAG,
                message = "debug context:\n" + DebugContext.build(this@NextPlayerApplication),
            )
        }
        applicationScope.launch {
            runCatching {
                initializeSshKeyStore(
                    repository = networkConnectionRepository,
                    sshKeyStore = sshKeyStore,
                )
            }.onFailure { error ->
                Logger.logError(
                    tag = TAG,
                    message = "Couldn't reconcile SSH keys: ${error.message}",
                )
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AppLifecycleLogger.logTrimMemory(level)
        // RUNNING_LOW / RUNNING_CRITICAL arrive while playing (the Galaxy A31 sent
        // RUNNING_CRITICAL every few seconds): drop caches that can be rebuilt, never the models
        if (level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= TRIM_MEMORY_MODERATE
        ) {
            val critical = level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_MODERATE
            runCatching { imageLoader.memoryCache?.clear() }
            // only a controller that exists already (never created here)
            runCatching { LiveCaptionsMemoryPressure.onTrimMemory(critical) }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        AppLifecycleLogger.logLowMemory()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = imageLoader

    private companion object {
        const val TAG = "NextPlayerApplication"
    }
}
