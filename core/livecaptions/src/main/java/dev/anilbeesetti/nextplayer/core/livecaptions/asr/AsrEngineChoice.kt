package dev.anilbeesetti.nextplayer.core.livecaptions.asr

import java.io.File

/** Which speech recognizer live captions use (Settings › Live captions › Speech recognizer). */
enum class AsrBackend {
    /** Chosen from the device profile and a short benchmark on first use; see [AsrEngineChoice]. */
    AUTO,

    /**
     * VoxNexus-ASR-en-24M-v1 (streaming Zipformer2, 8-bit MNN) on VoxNexus-sherpa-mnn: the
     * preferred recognizer once its (gated, separately licensed) weights are downloaded.
     */
    VOXNEXUS_MNN,

    /** sherpa-onnx streaming Zipformer (English, int8) with case and punctuation restored. */
    SHERPA_ZIPFORMER,

    /** tinyasr (the original recognizer); always the fallback. */
    TINYASR,
}

/**
 * The phone as far as recognition cares: how many fast ("big") cores, how many in total, how
 * much RAM. Read from sysfs and /proc, so it works the same on the host in tests.
 */
data class DeviceProfile(val bigCores: Int, val totalCores: Int, val ramMb: Long) {
    val littleCores: Int get() = (totalCores - bigCores).coerceAtLeast(0)

    /** 2+6 (Helio P65/G85 class), 4 GB or less: the phones the recognizer has to fit. */
    val isWeak: Boolean get() = bigCores <= 2 || ramMb in 1..4_096

    override fun toString() = "big=$bigCores/$totalCores cores ram=${ramMb}MB${if (isWeak) " (weak)" else ""}"

    companion object {
        /**
         * Big cores from cpu_capacity, as the native pinning picks them: the fastest cluster
         * (within 90% of the fastest core), plus the next cluster (within 60%) when the fastest
         * is a single prime core. Unknown capacities count every core as big.
         */
        fun bigCoreCount(capacities: List<Int>): Int {
            val max = capacities.maxOrNull() ?: return 0
            if (max <= 0) return capacities.size
            val top = capacities.count { it * 10 >= max * 9 }
            return if (top == 1) capacities.count { it * 10 >= max * 6 } else top
        }

        fun read(): DeviceProfile {
            val capacities = ArrayList<Int>()
            var cpu = 0
            while (true) {
                val dir = File("/sys/devices/system/cpu/cpu$cpu")
                if (!dir.isDirectory) break
                val capacity = runCatching { File(dir, "cpu_capacity").readText().trim().toInt() }
                    .getOrNull()
                    ?: runCatching {
                        File(dir, "cpufreq/cpuinfo_max_freq").readText().trim().toInt() / 1000
                    }.getOrNull()
                    ?: 0
                capacities += capacity
                cpu++
            }
            val total = if (capacities.isEmpty()) Runtime.getRuntime().availableProcessors() else capacities.size
            val big = if (capacities.isEmpty()) total else bigCoreCount(capacities)
            val ramMb = runCatching {
                File("/proc/meminfo").useLines { lines ->
                    lines.first { it.startsWith("MemTotal:") }
                        .filter(Char::isDigit).toLong() / 1024
                }
            }.getOrDefault(0L)
            return DeviceProfile(
                big.coerceAtLeast(1),
                total,
                ramMb,
            )
        }
    }
}

/**
 * The automatic choice of recognizer and thread count.
 *
 * - VoxNexus-ASR-en-24M (MNN W8) when its library and downloaded weights are there (the owner's
 *   choice), with 2 threads on A31-class phones (2 big cores) and up to one per big core (max 4)
 *   on phones with more big cores.
 * - Otherwise the k2-fsa Zipformer-20M on sherpa-onnx: 6-10x faster than tinyasr on the host
 *   (docs/LIVE_CAPTIONS_ASR.md); 1 thread (a second one was slower on the host), 2 on strong
 *   phones only if the first-run benchmark finds it faster.
 * - tinyasr when neither can be loaded, or when chosen in Settings.
 * On strong phones (4+ big cores, more than 4 GB) a short first-run benchmark on synthetic audio
 * compares the thread counts and keeps the faster, once per process.
 */
object AsrEngineChoice {
    data class Choice(val backend: AsrBackend, val threads: Int, val reason: String)

    /** Which engines can be loaded right now (library in the build and model files downloaded). */
    data class Availability(val voxNexus: Boolean, val zipformer: Boolean)

    fun choose(
        requested: AsrBackend,
        profile: DeviceProfile,
        available: Availability,
        requestedThreads: Int,
    ): Choice {
        fun tiny(reason: String) = Choice(
            AsrBackend.TINYASR,
            requestedThreads.coerceIn(1, maxOf(1, profile.bigCores)),
            reason,
        )
        fun vox(reason: String) = Choice(AsrBackend.VOXNEXUS_MNN, voxThreads(profile), reason)
        fun zip(reason: String) = Choice(AsrBackend.SHERPA_ZIPFORMER, sherpaThreads(profile), reason)
        return when (requested) {
            AsrBackend.TINYASR -> tiny("chosen in settings")

            AsrBackend.VOXNEXUS_MNN -> when {
                available.voxNexus -> vox("chosen in settings")
                available.zipformer -> zip("VoxNexus chosen in settings but unavailable")
                else -> tiny("VoxNexus chosen in settings but unavailable")
            }

            AsrBackend.SHERPA_ZIPFORMER -> when {
                available.zipformer -> zip("chosen in settings")
                else -> tiny("Zipformer chosen in settings but unavailable")
            }

            AsrBackend.AUTO -> when {
                available.voxNexus -> vox("auto: $profile")
                available.zipformer -> zip("auto: $profile, VoxNexus unavailable")
                else -> tiny("auto: no faster recognizer available")
            }
        }
    }

    /** VoxNexus threads: 2 on A31-class phones, one per big core (max 4) when there are more. */
    fun voxThreads(profile: DeviceProfile): Int = profile.bigCores.coerceIn(2, 4)

    /** Zipformer-20M threads before the benchmark: 1, or 2 on a strong phone. */
    fun sherpaThreads(profile: DeviceProfile): Int =
        if (!profile.isWeak && profile.bigCores >= 4 && profile.ramMb > 4_096) 2 else 1

    /** Thread counts the first-run benchmark compares (one entry: no benchmark). */
    fun benchmarkCandidates(backend: AsrBackend, profile: DeviceProfile): List<Int> {
        if (profile.isWeak || profile.bigCores < 4) return emptyList()
        return when (backend) {
            AsrBackend.VOXNEXUS_MNN -> listOf(2, voxThreads(profile)).distinct()
            AsrBackend.SHERPA_ZIPFORMER -> listOf(1, 2)
            else -> emptyList()
        }.takeIf { it.size > 1 } ?: emptyList()
    }

    /** Results of the thread benchmark of this process, per engine. */
    val benchmarkedThreads = java.util.concurrent.ConcurrentHashMap<AsrBackend, Int>()

    /**
     * Whether the translator thread should move to the little cores: on a phone with at most two
     * big cores when the recognizer uses both of them (tinyasr, VoxNexus with 2 threads), where
     * the translator's ONNX Runtime threads competed with it (the A31 log: recognizer from 0.35x
     * to 0.72x real time). The 1-thread Zipformer-20M leaves a big core free, and Marian is
     * slower on little cores, so it stays unpinned then.
     */
    fun translatorOnLittleCores(backend: AsrBackend, profile: DeviceProfile): Boolean =
        backend != AsrBackend.SHERPA_ZIPFORMER && profile.bigCores <= 2 && profile.littleCores >= 2
}
