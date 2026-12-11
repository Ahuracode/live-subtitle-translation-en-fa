package dev.anilbeesetti.nextplayer.core.livecaptions

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.CaptionsAudioSink
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelManager
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private val modelManager = ModelManager(
        File(
            appContext.noBackupFilesDir,
            "livecaptions-models",
        ),
    )
    val subtitles = SubtitleManager()

    private val _status = MutableStateFlow<LiveCaptionsStatus>(LiveCaptionsStatus.Off)
    val status: StateFlow<LiveCaptionsStatus> = _status.asStateFlow()

    val captions get() = subtitles.snapshot

    @Volatile private var engine: LiveCaptionsEngine? = null
    private var enabled = false
    private var downloadJob: Job? = null

    /** Completes when every engine stopped so far has released its threads and models. */
    private var closingJob: Job? = null

    /** Whether this build/ABI ships the native recognizer (arm64-v8a and x86_64 builds with it). */
    val isSupported: Boolean by lazy { NativeLibraries.loadAsr() }

    /** Whether this build carries the optional CTranslate2 translator (-Plivecaptions.ct2=true). */
    val isCTranslate2Available: Boolean by lazy { NativeLibraries.loadCt2() }

    /** The user's latency/translator settings, applied when the engine (re)starts. */
    private var tuning = LiveCaptionsTuning()

    /** Installed in the player's audio sink; forwards audio to the running engine, if any. */
    val audioSink: CaptionsAudioSink = object : CaptionsAudioSink {
        override val isCapturing: Boolean get() = engine?.isCapturing == true

        override fun onStreamStart(positionUs: Long) {
            unsupportedAudio = false
            engine?.onStreamStart(positionUs)
        }

        override fun onCaptureUnsupported() {
            unsupportedAudio = true
        }

        override fun onPcm(samples: FloatArray, count: Int, positionUs: Long) {
            lastAudioAtMs = SystemClock.elapsedRealtime()
            unsupportedAudio = false
            engine?.onPcm(
                samples,
                count,
                positionUs,
            )
        }

        override fun onStreamEnd() {
            engine?.onStreamEnd()
        }
    }

    // ---- audio watchdog ----
    // Passthrough (encoded audio to an HDMI receiver), offload and tunneling bypass the audio
    // processors, and some PCM encodings are not converted: then no audio reaches the captions
    // at all. Without this check the status would say "listening" forever.

    @Volatile private var playing = false

    @Volatile private var playingSinceMs = 0L

    @Volatile private var lastAudioAtMs = 0L

    @Volatile private var unsupportedAudio = false
    private var watchdog: Job? = null

    /** From the player: whether it is playing now (audio is expected only then). */
    fun setPlaying(isPlaying: Boolean) {
        if (isPlaying && !playing) playingSinceMs = SystemClock.elapsedRealtime()
        playing = isPlaying
    }

    private fun startWatchdog() {
        if (watchdog?.isActive == true) return
        watchdog = scope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                checkAudio()
            }
        }
    }

    private fun checkAudio() {
        val e = engine ?: return
        if (!e.isReady) return
        val now = SystemClock.elapsedRealtime()
        val silentWhilePlaying = playing &&
            now - playingSinceMs > NO_AUDIO_TIMEOUT_MS &&
            now - lastAudioAtMs > NO_AUDIO_TIMEOUT_MS
        val unavailable = unsupportedAudio || silentWhilePlaying
        synchronized(this) {
            if (engine !== e) return
            val current = _status.value
            val showsUnavailable = current is LiveCaptionsStatus.Error &&
                current.reason == LiveCaptionsStatus.Reason.AUDIO_UNAVAILABLE
            if (unavailable && current == LiveCaptionsStatus.Listening) {
                _status.value =
                    LiveCaptionsStatus.Error(LiveCaptionsStatus.Reason.AUDIO_UNAVAILABLE)
            } else if (!unavailable && showsUnavailable) {
                _status.value = LiveCaptionsStatus.Listening
            }
        }
    }

    /** Follows the user's live captions switch. */
    @Synchronized
    fun setEnabled(value: Boolean) {
        if (value == enabled) return
        enabled = value
        if (value) {
            startIfPossible()
        } else {
            cancelDownload()
            stop(LiveCaptionsStatus.Off)
        }
    }

    /**
     * Mirror to download the models from instead of the upstream hosts (blank: upstream), from
     * the user's settings. Files from a mirror are checked against the same pinned hashes.
     */
    fun setModelMirror(baseUrl: String?) {
        modelManager.mirrorBaseUrl = baseUrl?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Translator backend and speculative translation from the user's settings. A running engine
     * is restarted (the models are loaded again) when they change.
     */
    @Synchronized
    fun setTuning(value: LiveCaptionsTuning) {
        if (value == tuning) return
        tuning = value
        if (engine != null) {
            stop(LiveCaptionsStatus.Loading)
            startIfPossible()
        }
    }

    /** The user agreed to download the missing models (sizes were shown). */
    @Synchronized
    fun downloadModels() {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            // after a cancel nothing of this job may touch the status anymore
            fun report(status: LiveCaptionsStatus) {
                synchronized(this@LiveCaptionsController) { if (isActive) _status.value = status }
            }
            report(
                LiveCaptionsStatus.Downloading(
                    0,
                    modelManager.missingDownloadBytes(),
                ),
            )
            try {
                modelManager.downloadMissing(
                    onProgress = { done, all ->
                        report(
                            LiveCaptionsStatus.Downloading(
                                done,
                                all,
                            ),
                        )
                    },
                    isCancelled = { !isActive },
                )
                if (isActive) onModelsChanged()
            } catch (e: ModelManager.InsufficientSpaceException) {
                Log.w(
                    TAG,
                    "not enough storage for the models",
                    e,
                )
                report(
                    LiveCaptionsStatus.Error(
                        LiveCaptionsStatus.Reason.NOT_ENOUGH_SPACE,
                        e.message,
                    ),
                )
            } catch (e: ModelManager.IntegrityException) {
                Log.w(
                    TAG,
                    "model integrity check failed",
                    e,
                )
                report(
                    LiveCaptionsStatus.Error(
                        LiveCaptionsStatus.Reason.INTEGRITY_CHECK_FAILED,
                        e.message,
                    ),
                )
            } catch (e: InterruptedException) {
                // cancelled: cancelDownload() already set the status
            } catch (e: Exception) {
                Log.w(
                    TAG,
                    "model download failed",
                    e,
                )
                report(
                    LiveCaptionsStatus.Error(
                        LiveCaptionsStatus.Reason.DOWNLOAD_FAILED,
                        e.message,
                    ),
                )
            }
        }
    }

    /**
     * Stops a download at once (the connection is closed, not left to time out). The partial
     * file is kept, so the next download resumes where this one stopped.
     */
    @Synchronized
    fun cancelDownload() {
        val job = downloadJob ?: return
        downloadJob = null
        job.cancel()
        modelManager.abortDownload()
        if (job.isCompleted) return
        _status.value = if (enabled) {
            LiveCaptionsStatus.ModelsMissing(modelManager.missingDownloadBytes())
        } else {
            LiveCaptionsStatus.Off
        }
    }

    /**
     * Installs models from a folder the user picked (Storage Access Framework tree URI), for
     * devices that cannot reach the download hosts. Files are matched by name in the folder and
     * its subfolders and verified against the pinned hashes.
     */
    suspend fun importModels(treeUri: Uri): ModelManager.ImportResult =
        withContext(Dispatchers.IO) {
            val candidates = listTree(treeUri).map { (name, uri) ->
                ModelManager.ImportCandidate(name) {
                    appContext.contentResolver.openInputStream(uri)
                        ?: throw FileNotFoundException(uri.toString())
                }
            }
            val result = modelManager.import(candidates)
            if (result.imported.isNotEmpty()) onModelsChanged()
            if (result.failed.isNotEmpty()) {
                _status.value = LiveCaptionsStatus.Error(
                    LiveCaptionsStatus.Reason.IMPORT_FAILED,
                    result.failed.joinToString(),
                )
            }
            result
        }

    /** (display name, document URI) of every file in the tree, a few levels deep. */
    private fun listTree(treeUri: Uri): List<Pair<String, Uri>> {
        val out = ArrayList<Pair<String, Uri>>()
        fun walk(documentId: String, depth: Int) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                documentId,
            )
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            appContext.contentResolver.query(
                children,
                projection,
                null,
                null,
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth < MAX_IMPORT_DEPTH) {
                            walk(
                                id,
                                depth + 1,
                            )
                        }
                    } else {
                        out += name to DocumentsContract.buildDocumentUriUsingTree(
                            treeUri,
                            id,
                        )
                    }
                }
            }
        }
        walk(
            DocumentsContract.getTreeDocumentId(treeUri),
            0,
        )
        return out
    }

    /** Models were installed: start captions if they are on. */
    private fun onModelsChanged() {
        synchronized(this) {
            if (enabled) startIfPossible() else _status.value = LiveCaptionsStatus.Off
        }
    }

    /** Frees the disk space of the downloaded models; returns once they are deleted. */
    suspend fun deleteModels() {
        val closing = synchronized(this) {
            stop(LiveCaptionsStatus.Off)
            closingJob
        }
        // the stopped engine may still read the files while it shuts down
        closing?.join()
        withContext(Dispatchers.IO) { modelManager.deleteAll() }
        synchronized(this) { if (enabled) startIfPossible() }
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
        enabled = false
        cancelDownload()
        stop(LiveCaptionsStatus.Off)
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
            if (downloadJob?.isActive !=
                true
            ) {
                _status.value = LiveCaptionsStatus.ModelsMissing(missing)
            }
            return
        }
        lateinit var newEngine: LiveCaptionsEngine
        val log = { message: String, error: Throwable? ->
            Log.w(
                TAG,
                message,
                error,
            )
            Unit
        }
        val config = LiveCaptionsConfig(
            translatorBackend = tuning.translatorBackend,
            ct2ModelDir = tuning.ct2ModelDir,
            speculativeTranslation = tuning.speculativeTranslation,
        )
        newEngine = LiveCaptionsEngine(
            factory = NativeEngineFactory(
                modelManager.modelFiles(),
                config,
                log,
            ),
            subtitles = subtitles,
            config = config,
            // an engine that was stopped meanwhile must not overwrite the current status
            onStatus = { status -> if (engine === newEngine) _status.value = status },
            log = log,
            // adb logcat -s LiveCaptionsPerf
            perf = { line ->
                Log.i(
                    PERF_TAG,
                    line,
                )
            },
        )
        engine = newEngine
        _status.value = LiveCaptionsStatus.Loading
        lastAudioAtMs = SystemClock.elapsedRealtime()
        startWatchdog()
        // never hold two copies of the models: start only once every earlier engine released them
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
        if (e != null) {
            // joining the worker threads can take a moment (a decode in progress): not on the
            // caller. Chained, so closingJob covers every engine stopped so far.
            val previous = closingJob
            closingJob = scope.launch {
                previous?.join()
                e.close()
            }
        }
        subtitles.clear()
    }

    private companion object {
        const val TAG = "LiveCaptions"
        const val PERF_TAG = "LiveCaptionsPerf"
        const val MAX_IMPORT_DEPTH = 3
        const val WATCHDOG_INTERVAL_MS = 1_000L
        const val NO_AUDIO_TIMEOUT_MS = 4_000L
    }
}

/** User settings that change how captions are translated (see [LiveCaptionsController.setTuning]). */
data class LiveCaptionsTuning(
    val translatorBackend: TranslatorBackend = TranslatorBackend.MARIAN_ONNX_CPU,
    /** CTranslate2 model directory, for [TranslatorBackend.CTRANSLATE2]. */
    val ct2ModelDir: String = "",
    val speculativeTranslation: Boolean = true,
)
