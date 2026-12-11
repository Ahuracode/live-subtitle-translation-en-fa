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
