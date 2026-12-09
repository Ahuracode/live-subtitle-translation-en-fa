package dev.anilbeesetti.nextplayer.core.livecaptions

/**
 * Loads the JNI bridges once. They are only packaged for the ABIs tinyasr supports (arm64-v8a,
 * x86_64) and only when the Rust libraries were built (see docs/LIVE_CAPTIONS.md), so a missing
 * library is an expected state that turns the feature off, not a crash.
 */
object NativeLibraries {
    @Volatile
    private var asrLoaded: Boolean? = null

    @Volatile
    private var lidLoaded: Boolean? = null

    /** Error from the last failed load, for diagnostics. */
    @Volatile
    var lastError: Throwable? = null
        private set

    @Synchronized
    fun loadAsr(): Boolean = asrLoaded ?: load("livecaptions_asr").also { asrLoaded = it }

    @Synchronized
    fun loadLid(): Boolean = lidLoaded ?: load("livecaptions_lid").also { lidLoaded = it }

    private fun load(name: String): Boolean {
        // Host-side tests can point at a directory with the host build of the bridges.
        val hostDir = System.getProperty("livecaptions.native.dir")
        return try {
            if (hostDir != null) System.load("$hostDir/lib$name.so") else System.loadLibrary(name)
            true
        } catch (e: UnsatisfiedLinkError) {
            lastError = e
            false
        } catch (e: SecurityException) {
            lastError = e
            false
        }
    }
}
