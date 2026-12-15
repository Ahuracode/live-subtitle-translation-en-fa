package dev.anilbeesetti.nextplayer.core.livecaptions

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import dev.anilbeesetti.nextplayer.core.common.logs.AppLog
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrBackend
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.DeviceProfile
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.CaptionsAudioSink
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelCatalog
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelFile
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelManager
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger.Stage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.TranslatorStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MlKitDownloadDiagnostics
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MlKitTranslator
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
import java.io.File
import java.io.FileNotFoundException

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
    init {
        LiveCaptionsMemoryPressure.controller = java.lang.ref.WeakReference(this)
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val modelManager = ModelManager(
        File(
            appContext.noBackupFilesDir,
            "livecaptions-models",
        ),
    )
    val subtitles = SubtitleManager()

    /**
     * The live captions log: logcat plus the app-wide [AppLog] trail, so caption events appear
     * on the System logs screen (and in its .txt export and crash reports).
     */
    val logger = CaptionsLogger { level, tag, message, error ->
        when (level) {
            CaptionsLogger.Level.VERBOSE -> Log.v(
                tag,
                message,
                error,
            )

            CaptionsLogger.Level.DEBUG -> Log.d(
                tag,
                message,
                error,
            )

            CaptionsLogger.Level.INFO -> Log.i(
                tag,
                message,
                error,
            )

            CaptionsLogger.Level.WARN -> Log.w(
                tag,
                message,
                error,
            )

            CaptionsLogger.Level.ERROR -> Log.e(
                tag,
                message,
                error,
            )
        }
        // the logger already applied its own level switch ([setVerboseLogging])
        AppLog.record(
            level = level.letter,
            tag = tag,
            message = message,
            stack = error?.stackTraceToString(),
            force = true,
        )
    }

    private val _status = MutableStateFlow<LiveCaptionsStatus>(LiveCaptionsStatus.Off)
    val status: StateFlow<LiveCaptionsStatus> = _status.asStateFlow()

    private val _translatorStatus = MutableStateFlow<TranslatorStatus>(TranslatorStatus.Idle)

    /** The translator's own state; never overwritten by the recognizer's [status]. */
    val translatorStatus: StateFlow<TranslatorStatus> = _translatorStatus.asStateFlow()

    private val _pipeline = MutableStateFlow(PipelineStats.Snapshot())

    /**
     * Per-stage counters of the running engine (audio received, recognized, Persian texts),
     * refreshed every second; shown by the player's debug line.
     */
    val pipeline: StateFlow<PipelineStats.Snapshot> = _pipeline.asStateFlow()

    private val _modelsReady = MutableStateFlow<Boolean?>(null)

    /**
     * Whether every model is installed and verified (null: not checked yet). The app does not
     * open its main screens until this is true (the user downloads or imports the models first).
     */
    val modelsReady: StateFlow<Boolean?> = _modelsReady.asStateFlow()

    init {
        scope.launch {
            // the app-wide "detailed logging" switch also turns on verbose captions logging
            AppLog.detailedLogging.collect { applyVerbose() }
        }
        scope.launch {
            logger.i(
                Stage.APP,
                deviceInfo().replace(
                    "\n",
                    "; ",
                ),
            )
            val orphans = modelManager.deleteOrphans()
            if (orphans.isNotEmpty()) {
                logger.i(
                    Stage.MODELS,
                    "deleted files no model uses anymore: ${orphans.joinToString()}",
                )
            }
            checkModels("app start")
        }
    }

    private val _mlKitReady = MutableStateFlow<Boolean?>(null)

    /**
     * Whether Google ML Kit's English → Persian model is on the device (null: not checked yet).
     * ML Kit downloads it from Google itself; the first screen and Settings offer the download.
     */
    val mlKitReady: StateFlow<Boolean?> = _mlKitReady.asStateFlow()

    /**
     * Checks the installed models (logs each file) and ML Kit's model, updates [modelsReady];
     * returns it. ML Kit's state is read only off the main thread (its check blocks); on the main
     * thread the last known state is used.
     */
    fun checkModels(reason: String = "check"): Boolean {
        val lines = modelManager.describe()
        val filesReady = modelManager.missing().isEmpty()
        if (Looper.myLooper() != Looper.getMainLooper()) {
            _mlKitReady.value = runCatching { MlKitTranslator.isDownloaded() }.getOrDefault(false)
        }
        val mlKit = _mlKitReady.value
        val ready = filesReady && mlKit != false
        logger.event(
            if (ready) CaptionsLogger.Level.INFO else CaptionsLogger.Level.WARN,
            CaptionsLogger.Event.MODELS_CHECKED,
            "($reason): ${if (ready) "all installed" else "MISSING"} in ${modelManager.modelsDir}",
        )
        lines.forEach {
            logger.i(
                Stage.MODELS,
                "  $it",
            )
        }
        logger.i(
            Stage.MODELS,
            "  Google ML Kit en→fa translation model: " +
                when (mlKit) {
                    true -> "downloaded"
                    false -> "NOT downloaded"
                    null -> "not checked yet"
                },
        )
        _modelsReady.value = ready
        return ready
    }

    /** Which part of the required downloads a [ModelComponent] is. */
    enum class ModelComponentId { VOXNEXUS, TINYASR, MLKIT }

    /** One required download for the first screen: its size and whether it is installed. */
    data class ModelComponent(val id: ModelComponentId, val bytes: Long, val installed: Boolean)

    /** The required downloads, per model (reads file sizes: call off the main thread). */
    fun modelComponents(): List<ModelComponent> {
        fun files(list: List<ModelFile>) = ModelComponent(
            if (list === ModelCatalog.VOXNEXUS_FILES) ModelComponentId.VOXNEXUS else ModelComponentId.TINYASR,
            list.sumOf { it.downloadBytes },
            list.all(modelManager::isInstalled),
        )
        return listOf(
            files(ModelCatalog.VOXNEXUS_FILES),
            files(listOf(ModelCatalog.ASR, ModelCatalog.VAD)),
            ModelComponent(ModelComponentId.MLKIT, ModelCatalog.MLKIT_APPROX_BYTES, _mlKitReady.value == true),
        )
    }

    private fun componentOf(file: ModelFile): ModelComponentId =
        if (file in ModelCatalog.VOXNEXUS_FILES) ModelComponentId.VOXNEXUS else ModelComponentId.TINYASR

    /** Whether Google Play services is installed (only to explain a failed ML Kit download). */
    private fun hasPlayServices(): Boolean = runCatching {
        appContext.packageManager.getPackageInfo("com.google.android.gms", 0)
        true
    }.getOrDefault(false)

    /** Device, OS, ABI and app version: the head of every exported log. */
    fun deviceInfo(): String {
        val version = runCatching {
            val info = appContext.packageManager.getPackageInfo(
                appContext.packageName,
                0,
            )
            "${info.versionName} (${if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else 0})"
        }.getOrDefault("?")
        return "app ${appContext.packageName} $version\n" +
            "device ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), " +
            "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
            "ABIs ${Build.SUPPORTED_ABIS.joinToString()}, native recognizer ${if (isSupported) "available" else "MISSING: ${NativeLibraries.lastError?.message}"}"
    }

    @Volatile
    private var verboseSetting = false

    /**
     * Verbose live captions logging from the user's settings (off by default). It is also on
     * while the app-wide detailed logging ([AppLog.detailedLogging]) is on.
     */
    fun setVerboseLogging(value: Boolean) {
        verboseSetting = value
        applyVerbose()
    }

    @Synchronized
    private fun applyVerbose() {
        val value = verboseSetting || AppLog.detailedLogging.value
        if (logger.verbose == value) return
        logger.verbose = value
        logger.i(
            Stage.APP,
            "verbose logging ${if (value) "on" else "off"}",
        )
    }

    /**
     * Live captions state for the head of an exported log: native libraries, model files (size
     * and verification), status and settings. Reads files: call off the main thread.
     */
    fun diagnostics(): String = buildString {
        val asrError = NativeLibraries.lastError?.message
        appendLine(
            "Native recognizer (liblivecaptions_asr): " +
                if (isSupported) "loaded" else "MISSING ($asrError)",
        )
        appendLine(
            "CTranslate2 bridge (liblivecaptions_ct2): " +
                if (isCTranslate2Available) "loaded" else "not in this build",
        )
        appendLine("Models dir: ${modelManager.modelsDir}")
        appendLine("Models ready: ${modelManager.missing().isEmpty()}")
        modelManager.describe().forEach { appendLine("  $it") }
        appendLine("Captions enabled: $enabled")
        appendLine("Status: ${status.value}")
        appendLine("Translator status: ${translatorStatus.value}")
        appendLine("Translator backend (selected): ${tuning.translatorBackend}")
        appendLine("Speech recognizer: ${tuning.asrBackend}")
        appendLine(
            "Zipformer library (libsherpa-onnx-jni): " +
                if (NativeLibraries.loadSherpa()) "loaded" else "unavailable: ${NativeLibraries.sherpaError?.message}",
        )
        appendLine("Device profile: ${DeviceProfile.read()}")
        appendLine("Speculative translation: ${tuning.speculativeTranslation}")
        appendLine("CT2 model dir set: ${tuning.ct2ModelDir.isNotBlank()}")
        appendLine("Model mirror set: ${modelManager.mirrorBaseUrl != null}")
        appendLine("Hugging Face token set: ${modelManager.huggingFaceToken != null}")
        appendLine("Google ML Kit en-fa model: ${_mlKitReady.value}")
        append("Verbose captions logging: ${logger.verbose}")
    }

    private fun setStatus(value: LiveCaptionsStatus) {
        if (_status.value != value && value !is LiveCaptionsStatus.Downloading) {
            logger.i(
                Stage.ASR,
                "status $value",
            )
        }
        _status.value = value
    }

    val captions get() = subtitles.snapshot

    @Volatile private var engine: LiveCaptionsEngine? = null

    @Volatile private var enabled = false

    /** Whether the user's live captions switch is on (read from the audio thread). */
    val isEnabled: Boolean get() = enabled
    private var downloadJob: Job? = null

    /** Completes when every engine stopped so far has released its threads and models. */
    private var closingJob: Job? = null

    /** Whether this build/ABI ships the native recognizer (arm64-v8a and x86_64 builds with it). */
    val isSupported: Boolean by lazy { NativeLibraries.loadAsr() }

    /** Whether this build carries the optional CTranslate2 translator (-Plivecaptions.ct2=true). */
    val isCTranslate2Available: Boolean by lazy { NativeLibraries.loadCt2() }

    /** Whether this build carries the sherpa-onnx runtime of the Zipformer recognizer (-Plivecaptions.sherpa=true). */
    val isZipformerAvailable: Boolean by lazy { NativeLibraries.loadSherpa() }

    /** The user's latency/translator settings, applied when the engine (re)starts. */
    private var tuning = LiveCaptionsTuning()

    /** Installed in the player's audio sink; forwards audio to the running engine, if any. */
    val audioSink: CaptionsAudioSink = object : CaptionsAudioSink {
        override val isCapturing: Boolean get() = engine?.isCapturing == true

        override fun onStreamStart(positionUs: Long) {
            unsupportedAudio = false
            pcmLogged = false
            val at = if (positionUs < 0) "unknown position" else "${positionUs / 1000}ms"
            val state = when {
                engine?.isCapturing == true -> "capturing"
                engine != null -> "loading"
                else -> "not running"
            }
            logger.event(
                CaptionsLogger.Level.INFO,
                CaptionsLogger.Event.AUDIO_CAPTURE_STARTED,
                "stream at $at, engine $state",
            )
            engine?.onStreamStart(positionUs)
        }

        override fun onCaptureUnsupported() {
            unsupportedAudio = true
            logger.event(
                CaptionsLogger.Level.ERROR,
                CaptionsLogger.Event.AUDIO_UNAVAILABLE,
                "the player's PCM encoding cannot be converted: no audio for captions",
            )
        }

        override fun onAudioFormat(sampleRate: Int, channels: Int, encoding: String) {
            logger.i(
                Stage.AUDIO,
                "decoded audio $sampleRate Hz, $channels ch, $encoding → 16 kHz mono float",
            )
        }

        override fun onPcm(samples: FloatArray, count: Int, positionUs: Long) {
            lastAudioAtMs = SystemClock.elapsedRealtime()
            unsupportedAudio = false
            if (!pcmLogged) {
                // once per stream: the audio thread must not log per buffer
                pcmLogged = true
                logger.event(
                    CaptionsLogger.Level.INFO,
                    CaptionsLogger.Event.AUDIO_PCM_RECEIVED,
                    "first $count samples at ${positionUs / 1000}ms (16 kHz mono)",
                )
            }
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

    @Volatile private var pcmLogged = false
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
        _pipeline.value = e.stats.snapshot()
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
                logger.event(
                    CaptionsLogger.Level.WARN,
                    CaptionsLogger.Event.AUDIO_UNAVAILABLE,
                    if (unsupportedAudio) {
                        "unsupported PCM encoding"
                    } else {
                        "no audio for ${NO_AUDIO_TIMEOUT_MS}ms while playing (passthrough, offload or tunneling?)"
                    },
                )
                setStatus(LiveCaptionsStatus.Error(LiveCaptionsStatus.Reason.AUDIO_UNAVAILABLE))
            } else if (!unavailable && showsUnavailable) {
                setStatus(LiveCaptionsStatus.Listening)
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
     * Optional Hugging Face access token (Settings) of an account that was granted access to the
     * gated VoxNexus repository: VoxNexus is then downloaded from Hugging Face instead of the
     * project's GitHub release. Sent only to huggingface.co; never logged.
     */
    fun setHuggingFaceToken(token: String?) {
        modelManager.huggingFaceToken = token?.trim()?.takeIf { it.isNotEmpty() }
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

    /**
     * The system is short of memory (onTrimMemory RUNNING_LOW / RUNNING_CRITICAL, as the
     * Galaxy A31 reported every few seconds): drop what can be rebuilt. The running engine keeps
     * its models (reloading them would cost more memory at once and stop the captions).
     */
    fun onTrimMemory(critical: Boolean) {
        val e = engine
        val released = e?.releaseCaches(critical) ?: subtitles.trimHistory(LiveCaptionsEngine.keepFinals(critical))
        logger.i(
            Stage.APP,
            "memory ${if (critical) "critical" else "low"}: released $released caption entries",
        )
    }

    /** The user agreed to download the missing models (sizes were shown). */
    @Synchronized
    fun downloadModels() {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            // after a cancel nothing of this job may touch the status anymore
            fun report(status: LiveCaptionsStatus) {
                synchronized(this@LiveCaptionsController) { if (isActive) setStatus(status) }
            }
            val mlKitTodo = _mlKitReady.value != true && !MlKitTranslator.isDownloaded()
            val mlKitBytes = if (mlKitTodo) ModelCatalog.MLKIT_APPROX_BYTES else 0L
            report(
                LiveCaptionsStatus.Downloading(
                    0,
                    modelManager.missingDownloadBytes() + mlKitBytes,
                ),
            )
            try {
                var item: String? = null
                var filesTotal = 0L
                modelManager.downloadMissing(
                    onProgress = { done, all ->
                        filesTotal = all
                        report(
                            LiveCaptionsStatus.Downloading(
                                done,
                                all + mlKitBytes,
                                item,
                            ),
                        )
                    },
                    isCancelled = { !isActive },
                    onItem = { file -> item = componentOf(file).name },
                )
                if (mlKitTodo && isActive) {
                    // ML Kit downloads from Google itself and reports no progress
                    report(
                        LiveCaptionsStatus.Downloading(
                            filesTotal,
                            filesTotal + mlKitBytes,
                            ModelComponentId.MLKIT.name,
                        ),
                    )
                    logger.i(Stage.MODELS, "downloading the Google ML Kit en→fa model from Google")
                    try {
                        prepareMlKitDownload()
                        MlKitTranslator.download()
                        _mlKitReady.value = true
                        _mlKitFailure.value = null
                        logger.i(Stage.MODELS, "Google ML Kit en→fa model downloaded")
                    } catch (e: MlKitTranslator.ModelUnavailableException) {
                        val failure = onMlKitDownloadFailed(e)
                        report(
                            LiveCaptionsStatus.Error(
                                LiveCaptionsStatus.Reason.TRANSLATOR_DOWNLOAD_FAILED,
                                failure.detail,
                            ),
                        )
                        return@launch
                    }
                }
                if (isActive) onModelsChanged()
            } catch (e: ModelManager.InsufficientSpaceException) {
                logger.e(
                    Stage.MODELS,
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
                logger.e(
                    Stage.MODELS,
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
                logger.e(
                    Stage.MODELS,
                    "model download failed (from ${modelManager.mirrorBaseUrl ?: "upstream"})",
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
        setStatus(
            if (enabled) {
                LiveCaptionsStatus.ModelsMissing(modelManager.missingDownloadBytes())
            } else {
                LiveCaptionsStatus.Off
            },
        )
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
            logger.i(
                Stage.MODELS,
                "import from $treeUri: ${candidates.size} files",
            )
            val result = modelManager.import(candidates)
            logger.i(
                Stage.MODELS,
                "import: ${result.imported.size} installed, failed ${result.failed}, still missing ${result.stillMissing}",
            )
            if (result.imported.isNotEmpty()) onModelsChanged()
            if (result.failed.isNotEmpty()) {
                setStatus(
                    LiveCaptionsStatus.Error(
                        LiveCaptionsStatus.Reason.IMPORT_FAILED,
                        result.failed.joinToString(),
                    ),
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
        checkModels("models changed")
        synchronized(this) {
            if (enabled) startIfPossible() else setStatus(LiveCaptionsStatus.Off)
        }
    }

    /**
     * Downloads only Google ML Kit's English → Persian model (Settings), from Google. Returns
     * whether it is on the device afterwards; a failure is logged and shown as
     * [LiveCaptionsStatus.Reason.TRANSLATOR_DOWNLOAD_FAILED].
     */
    suspend fun downloadMlKitModel(): Boolean = withContext(Dispatchers.IO) {
        try {
            logger.i(Stage.MODELS, "downloading the Google ML Kit en→fa model from Google (settings)")
            _mlKitFailure.value = null
            prepareMlKitDownload()
            MlKitTranslator.download()
            _mlKitReady.value = true
            onModelsChanged()
            true
        } catch (e: MlKitTranslator.ModelUnavailableException) {
            val failure = onMlKitDownloadFailed(e)
            setStatus(
                LiveCaptionsStatus.Error(
                    LiveCaptionsStatus.Reason.TRANSLATOR_DOWNLOAD_FAILED,
                    failure.detail,
                ),
            )
            false
        }
    }

    private val _mlKitFailure = MutableStateFlow<MlKitDownloadDiagnostics.Failure?>(null)

    /** Why the last ML Kit download failed (kind + full technical text), null after a success. */
    val mlKitFailure: StateFlow<MlKitDownloadDiagnostics.Failure?> = _mlKitFailure.asStateFlow()

    /** Clears downloads a previous attempt left stuck in the system DownloadManager. Blocking. */
    private fun prepareMlKitDownload() {
        val cleared = runCatching { MlKitTranslator.clearStaleDownloads(appContext) }.getOrDefault(0)
        if (cleared > 0) {
            logger.i(Stage.MODELS, "ML Kit: removed $cleared stuck/failed DownloadManager download(s) before retrying")
        }
    }

    /**
     * Logs everything known about a failed ML Kit download (exception chain, an HTTP probe of
     * Google's model server from this app, the DownloadManager rows) and publishes it. Blocking.
     */
    private fun onMlKitDownloadFailed(e: Exception): MlKitDownloadDiagnostics.Failure {
        val failure = runCatching { MlKitDownloadDiagnostics.diagnose(appContext, e) }
            .getOrElse { MlKitDownloadDiagnostics.Failure(MlKitDownloadDiagnostics.Kind.OTHER, MlKitDownloadDiagnostics.describe(e)) }
        val playServices = hasPlayServices()
        logger.e(
            Stage.MODELS,
            "Google ML Kit model download failed [${failure.kind}] (Google Play services " +
                "${if (playServices) "installed" else "not visible"}):\n${failure.detail}",
            e,
        )
        _mlKitFailure.value = failure
        _mlKitReady.value = false
        checkModels("ML Kit download failed")
        return failure
    }

    /** Frees the disk space of the downloaded models; returns once they are deleted. */
    suspend fun deleteModels() {
        val closing = synchronized(this) {
            stop(LiveCaptionsStatus.Off)
            closingJob
        }
        // the stopped engine may still read the files while it shuts down
        closing?.join()
        withContext(Dispatchers.IO) {
            modelManager.deleteAll()
            MlKitTranslator.delete()
            checkModels("models deleted")
        }
        synchronized(this) { if (enabled) startIfPossible() }
    }

    /** Bytes still to download, ML Kit's model (approximate) included when it is missing. */
    fun missingDownloadBytes(): Long = modelManager.missingDownloadBytes() +
        if (_mlKitReady.value == false) ModelCatalog.MLKIT_APPROX_BYTES else 0L

    val totalDownloadBytes: Long get() = modelManager.totalDownloadBytes + ModelCatalog.MLKIT_APPROX_BYTES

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
            logger.event(
                CaptionsLogger.Level.ERROR,
                CaptionsLogger.Event.NATIVE_LIBRARY_MISSING,
                "liblivecaptions_asr.so not loadable on ${Build.SUPPORTED_ABIS.joinToString()}: " +
                    NativeLibraries.lastError?.message,
                NativeLibraries.lastError,
            )
            setStatus(
                LiveCaptionsStatus.Error(
                    LiveCaptionsStatus.Reason.NATIVE_LIBRARY_MISSING,
                    NativeLibraries.lastError?.message,
                ),
            )
            return
        }
        // ML Kit's model counts only when ML Kit is the translator (no other is used in its place)
        val missing = modelManager.missingDownloadBytes() +
            if (tuning.translatorBackend == TranslatorBackend.MLKIT && _mlKitReady.value == false) {
                ModelCatalog.MLKIT_APPROX_BYTES
            } else {
                0L
            }
        if (missing > 0) {
            if (downloadJob?.isActive !=
                true
            ) {
                setStatus(LiveCaptionsStatus.ModelsMissing(missing))
            }
            return
        }
        lateinit var newEngine: LiveCaptionsEngine
        val log = { message: String, error: Throwable? ->
            logger.w(
                Stage.APP,
                message,
                error,
            )
        }
        // CTranslate2 chosen in an earlier version but not in this build: said in the log and in
        // Settings, and the translator status names the backend that really runs (ML Kit)
        val translatorBackend = if (tuning.translatorBackend == TranslatorBackend.CTRANSLATE2 &&
            !isCTranslate2Available
        ) {
            logger.w(Stage.TRANSLATOR, "CTranslate2 is not in this build: using Google ML Kit")
            TranslatorBackend.MLKIT
        } else {
            tuning.translatorBackend
        }
        val config = LiveCaptionsConfig(
            translatorBackend = translatorBackend,
            asrBackend = tuning.asrBackend,
            ct2ModelDir = tuning.ct2ModelDir,
            speculativeTranslation = tuning.speculativeTranslation,
        )
        newEngine = LiveCaptionsEngine(
            factory = NativeEngineFactory(
                modelManager.modelFiles(),
                config,
                log,
                mlKit = { MlKitTranslator.load() },
            ),
            subtitles = subtitles,
            config = config,
            // an engine that was stopped meanwhile must not overwrite the current status
            onStatus = { status -> if (engine === newEngine) setStatus(status) },
            log = log,
            // adb logcat -s LiveCaptionsPerf, or the log file (verbose)
            perf = { line ->
                Log.i(
                    PERF_TAG,
                    line,
                )
                logger.d(Stage.PERF) { line }
            },
            logger = logger,
            onTranslatorStatus = { status ->
                if (engine === newEngine) {
                    if (_translatorStatus.value !=
                        status
                    ) {
                        logger.i(
                            Stage.TRANSLATOR,
                            "translator status $status",
                        )
                    }
                    _translatorStatus.value = status
                }
            },
        )
        engine = newEngine
        _pipeline.value = PipelineStats.Snapshot()
        logger.i(
            Stage.APP,
            "starting captions: recognizer ${config.asrBackend}, translator ${config.translatorBackend}, " +
                "speculative ${config.speculativeTranslation}",
        )
        checkModels("engine start")
        setStatus(LiveCaptionsStatus.Loading)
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
        setStatus(newStatus)
        _translatorStatus.value = TranslatorStatus.Idle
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
        const val PERF_TAG = "LiveCaptionsPerf"
        const val MAX_IMPORT_DEPTH = 3
        const val WATCHDOG_INTERVAL_MS = 1_000L
        const val NO_AUDIO_TIMEOUT_MS = 4_000L
    }
}

/** User settings that change how captions are translated (see [LiveCaptionsController.setTuning]). */
data class LiveCaptionsTuning(
    val translatorBackend: TranslatorBackend = TranslatorBackend.MLKIT,
    /** Speech recognizer; [AsrBackend.AUTO] lets the device profile decide. */
    val asrBackend: AsrBackend = AsrBackend.AUTO,
    /** CTranslate2 model directory, for [TranslatorBackend.CTRANSLATE2]. */
    val ct2ModelDir: String = "",
    val speculativeTranslation: Boolean = true,
)

/**
 * Forwards the application's onTrimMemory to the live captions controller if one exists, without
 * creating it (it is created lazily by dependency injection when the player needs it).
 */
object LiveCaptionsMemoryPressure {
    @Volatile
    internal var controller: java.lang.ref.WeakReference<LiveCaptionsController>? = null

    fun onTrimMemory(critical: Boolean) {
        controller?.get()?.onTrimMemory(critical)
    }
}
