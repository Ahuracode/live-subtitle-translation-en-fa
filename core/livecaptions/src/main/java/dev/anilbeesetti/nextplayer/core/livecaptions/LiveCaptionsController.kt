package dev.anilbeesetti.nextplayer.core.livecaptions

import android.content.Context
import android.util.Log
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.CaptionsAudioSink
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelManager
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.core.annotation.Single

/**
 * Host of the live captions feature, shared (one instance per process) by the playback service,
 * which feeds it audio and lifecycle, and the player screen, which shows its captions and status.
 * This keeps all caption logic out of the player and its UI: the player only installs
 * [audioSink] in its audio pipeline and reports item changes; the UI only reads [captions] and
 * [status] and positions them on the player's own clock.
 *
 * The heavy models are loaded once, when captions are turned on, and released when they are
 * turned off or the playback service ends.
 */
@Single
class LiveCaptionsController(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val modelManager = ModelManager(File(appContext.noBackupFilesDir, "livecaptions-models"))
    val subtitles = SubtitleManager()

    private val _status = MutableStateFlow<LiveCaptionsStatus>(LiveCaptionsStatus.Off)
    val status: StateFlow<LiveCaptionsStatus> = _status.asStateFlow()

    val captions get() = subtitles.snapshot

    @Volatile private var engine: LiveCaptionsEngine? = null
    private var enabled = false
    private var downloadJob: Job? = null
    private var closingJob: Job? = null

    /** Whether this build/ABI ships the native recognizer (arm64-v8a and x86_64 builds with it). */
    val isSupported: Boolean by lazy { NativeLibraries.loadAsr() && NativeLibraries.loadLid() }

    /** Installed in the player's audio sink; forwards audio to the running engine, if any. */
    val audioSink: CaptionsAudioSink = object : CaptionsAudioSink {
        override val isCapturing: Boolean get() = engine?.isCapturing == true
        override fun onStreamStart(positionUs: Long) {
            engine?.onStreamStart(positionUs)
        }
        override fun onPcm(samples: FloatArray, count: Int, positionUs: Long) {
            engine?.onPcm(samples, count, positionUs)
        }
        override fun onStreamEnd() {
            engine?.onStreamEnd()
        }
    }

    /** Follows the user's live captions switch. */
    @Synchronized
    fun setEnabled(value: Boolean) {
        if (value == enabled) return
        enabled = value
        if (value) startIfPossible() else stop(LiveCaptionsStatus.Off)
    }

    /** The user agreed to download the missing models (sizes were shown). */
    @Synchronized
    fun downloadModels() {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            val total = modelManager.missingDownloadBytes()
            _status.value = LiveCaptionsStatus.Downloading(0, total)
            try {
                modelManager.downloadMissing(
                    onProgress = { done, all -> _status.value = LiveCaptionsStatus.Downloading(done, all) },
                    isCancelled = { !isActive },
                )
                synchronized(this@LiveCaptionsController) { if (enabled) startIfPossible() else _status.value = LiveCaptionsStatus.Off }
            } catch (e: ModelManager.IntegrityException) {
                Log.w(TAG, "model integrity check failed", e)
                _status.value = LiveCaptionsStatus.Error(LiveCaptionsStatus.Reason.INTEGRITY_CHECK_FAILED, e.message)
            } catch (e: InterruptedException) {
                _status.value = LiveCaptionsStatus.ModelsMissing(modelManager.missingDownloadBytes())
            } catch (e: Exception) {
                Log.w(TAG, "model download failed", e)
                _status.value = LiveCaptionsStatus.Error(LiveCaptionsStatus.Reason.DOWNLOAD_FAILED, e.message)
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
    }

    /** Frees the disk space of the downloaded models. */
    @Synchronized
    fun deleteModels() {
        stop(LiveCaptionsStatus.Off)
        modelManager.deleteAll()
        if (enabled) startIfPossible()
    }

    fun missingDownloadBytes(): Long = modelManager.missingDownloadBytes()

    val totalDownloadBytes: Long get() = modelManager.totalDownloadBytes

    /** The player moved to another media item: its captions and language start fresh. */
    fun onMediaItemChanged() {
        engine?.resetForNewItem() ?: subtitles.clear()
    }

    /** The playback service is going away: release the models and threads. */
    @Synchronized
    fun release() {
        downloadJob?.cancel()
        stop(LiveCaptionsStatus.Off)
        enabled = false
    }

    private fun startIfPossible() {
        if (engine != null) return
        if (!isSupported) {
            _status.value = LiveCaptionsStatus.Error(
                LiveCaptionsStatus.Reason.NATIVE_LIBRARY_MISSING,
                NativeLibraries.lastError?.message,
            )
            return
        }
        val missing = modelManager.missingDownloadBytes()
        if (missing > 0) {
            if (downloadJob?.isActive != true) _status.value = LiveCaptionsStatus.ModelsMissing(missing)
            return
        }
        val newEngine = LiveCaptionsEngine(
            factory = NativeEngineFactory(modelManager.modelFiles(), LiveCaptionsConfig()),
            subtitles = subtitles,
            onStatus = { _status.value = it },
            log = { message, error -> Log.w(TAG, message, error) },
        )
        engine = newEngine
        _status.value = LiveCaptionsStatus.Loading
        // never hold two copies of the models: wait until a previous engine released them
        val previous = closingJob
        scope.launch {
            previous?.join()
            if (engine === newEngine) newEngine.start()
        }
    }

    private fun stop(newStatus: LiveCaptionsStatus) {
        val e = engine
        engine = null
        _status.value = newStatus
        // joining the worker threads can take a moment (a decode in progress): not on the caller
        if (e != null) closingJob = scope.launch { e.close() }
        subtitles.clear()
    }

    private companion object {
        const val TAG = "LiveCaptions"
    }
}
