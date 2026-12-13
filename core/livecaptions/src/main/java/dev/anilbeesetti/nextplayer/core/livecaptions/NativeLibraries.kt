package dev.anilbeesetti.nextplayer.core.livecaptions

/**
 * Loads the JNI bridges once. They are only packaged for the ABIs tinyasr supports (arm64-v8a,
 * x86_64) and only when the Rust libraries were built (see docs/LIVE_CAPTIONS.md), so a missing
 * library is an expected state that turns the feature off, not a crash. The CTranslate2 bridge
 * is optional and missing from default builds.
 */
object NativeLibraries {
    @Volatile
    private var asrLoaded: Boolean? = null

    @Volatile
    private var ct2Loaded: Boolean? = null

    @Volatile
    private var sherpaLoaded: Boolean? = null

    /** Error from the last failed sherpa-onnx load, for diagnostics. */
    @Volatile
    var sherpaError: Throwable? = null
        private set

    /** Error from the last failed load, for diagnostics. */
    @Volatile
    var lastError: Throwable? = null
        private set

    @Synchronized
    fun loadAsr(): Boolean = asrLoaded ?: load("livecaptions_asr").also { asrLoaded = it }

    /** The optional CTranslate2 bridge, only in builds made with -Plivecaptions.ct2=true. */
    @Synchronized
    fun loadCt2(): Boolean = ct2Loaded ?: load(
        "livecaptions_ct2",
        recordError = false,
    ).also { ct2Loaded = it }

    /**
     * sherpa-onnx's JNI library (libsherpa-onnx-jni.so, ONNX Runtime linked in statically), for
     * the Zipformer recognizer. Host tests point -Dlivecaptions.sherpa.native.dir at the Linux
     * build (it comes with its own libonnxruntime.so, which must not be mixed with the one of the
     * ONNX Runtime Java package), falling back to -Dlivecaptions.native.dir.
     */
    @Synchronized
    fun loadSherpa(): Boolean = sherpaLoaded ?: run {
        val dir = System.getProperty("livecaptions.sherpa.native.dir")
            ?: System.getProperty("livecaptions.native.dir")
        try {
            if (dir != null) System.load("$dir/libsherpa-onnx-jni.so") else System.loadLibrary("sherpa-onnx-jni")
            true
        } catch (e: UnsatisfiedLinkError) {
            sherpaError = e
            false
        } catch (e: SecurityException) {
            sherpaError = e
            false
        }
    }.also { sherpaLoaded = it }

    @Volatile
    private var voxLoaded: Boolean? = null

    /** Error from the last failed VoxNexus-sherpa-mnn load, for diagnostics. */
    @Volatile
    var voxError: Throwable? = null
        private set

    /**
     * VoxNexus-sherpa-mnn (libMNN.so, libsherpa-mnn-c-api.so) and our bridge
     * liblivecaptions_vox.so. Host tests: -Dlivecaptions.vox.native.dir with the Linux builds.
     */
    @Synchronized
    fun loadVoxMnn(): Boolean = voxLoaded ?: run {
        val dir = System.getProperty("livecaptions.vox.native.dir")
        try {
            for (name in listOf("MNN", "sherpa-mnn-c-api", "livecaptions_vox")) {
                if (dir != null) System.load("$dir/lib$name.so") else System.loadLibrary(name)
            }
            true
        } catch (e: UnsatisfiedLinkError) {
            voxError = e
            false
        } catch (e: SecurityException) {
            voxError = e
            false
        }
    }.also { voxLoaded = it }

    private fun load(name: String, recordError: Boolean = true): Boolean {
        // Host-side tests can point at a directory with the host build of the bridges.
        val hostDir = System.getProperty("livecaptions.native.dir")
        return try {
            if (hostDir != null) System.load("$hostDir/lib$name.so") else System.loadLibrary(name)
            true
        } catch (e: UnsatisfiedLinkError) {
            if (recordError) lastError = e
            false
        } catch (e: SecurityException) {
            if (recordError) lastError = e
            false
        }
    }
}
