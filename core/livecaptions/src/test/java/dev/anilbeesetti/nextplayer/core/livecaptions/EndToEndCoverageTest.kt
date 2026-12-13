package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.audio.PcmConverter
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.StreamingResampler
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * End to end with the real models, at real-time playback: the decoded audio of a clip (any rate,
 * any channel count) goes through the tap's downmix and resampler into the engine in 20 ms
 * buffers, while the player's position follows 250 ms behind (the audio sink's buffer), and the
 * overlay's own [CaptionTimeline.persianAt] decides what is on screen every 100 ms.
 *
 * Measures, per clip: the share of the speech time (energy-based, from the audio itself) with a
 * Persian line on screen, and how long after the first speech the first Persian line appears.
 * Opt-in (-Dlivecaptions.e2e=true, takes as long as the clips), plus the properties of
 * [NativePipelineIntegrationTest]; every *.wav in the audio directory is played. Results in
 * docs/LIVE_CAPTIONS.md.
 */
class EndToEndCoverageTest {
    private val nativeDir = System.getProperty("livecaptions.native.dir")
    private val modelsDir = System.getProperty("livecaptions.models.dir")?.let(::File)
    private val audioDir = System.getProperty("livecaptions.audio.dir")?.let(::File)
    private val clipFilter = System.getProperty("livecaptions.e2e.clips")?.split(',')

    /** -Dlivecaptions.e2e.engine=AUTO|VOXNEXUS_MNN|SHERPA_ZIPFORMER|TINYASR (default TINYASR). */
    private val engineUnderTest = dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrBackend.valueOf(
        System.getProperty("livecaptions.e2e.engine") ?: "TINYASR",
    )
    private val threadsUnderTest = System.getProperty("livecaptions.e2e.threads")?.toInt() ?: 0

    private class Wav(val rate: Int, val channels: Int, val data: ByteBuffer)

    private fun readWav(file: File): Wav {
        val bytes = RandomAccessFile(
            file,
            "r",
        ).use { f -> ByteArray(f.length().toInt()).also { f.readFully(it) } }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 0
        var channels = 0
        while (pos + 8 <= bytes.size) {
            val id = String(
                bytes,
                pos,
                4,
            )
            val size = b.getInt(pos + 4)
            if (id == "fmt ") {
                channels = b.getShort(pos + 10).toInt()
                rate = b.getInt(pos + 12)
            }
            if (id == "data") {
                val n = minOf(
                    size,
                    bytes.size - pos - 8,
                )
                val data = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder())
                data.put(
                    bytes,
                    pos + 8,
                    n,
                ).flip()
                return Wav(
                    rate,
                    channels,
                    data,
                )
            }
            pos += 8 + size + (size and 1)
        }
        error("no data chunk in $file")
    }

    /** As the tap does it: downmix with the tap's channel weights, then resample to 16 kHz. */
    private fun to16kMono(wav: Wav): FloatArray {
        val mono = FloatArray(wav.data.remaining() / (2 * wav.channels))
        PcmConverter.downmixToMono(
            wav.data,
            wav.channels,
            PcmConverter.SampleFormat.PCM_16BIT,
            mono,
            PcmConverter.downmixWeights(wav.channels),
        )
        val r = StreamingResampler(wav.rate)
        val out = FloatArray(r.maxOutput(mono.size))
        return out.copyOf(
            r.process(
                mono,
                0,
                mono.size,
                out,
            ),
        )
    }

    /** Speech per 100 ms step: RMS above a threshold relative to the clip, 300 ms hangover. */
    private fun speechSteps(pcm: FloatArray): BooleanArray {
        val steps = pcm.size / STEP_SAMPLES
        val rms = DoubleArray(steps) { s ->
            var sum = 0.0
            for (i in s * STEP_SAMPLES until (s + 1) * STEP_SAMPLES) sum += pcm[i] * pcm[i]
            sqrt(sum / STEP_SAMPLES)
        }
        val loud = rms.sorted()[(steps * 0.9).toInt().coerceAtMost(steps - 1)]
        val threshold = loud * 0.1
        val speech = BooleanArray(steps) { rms[it] > threshold }
        var hang = 0
        for (s in speech.indices) {
            if (speech[s]) {
                hang = 3
            } else if (hang > 0) {
                speech[s] = true
                hang--
            }
        }
        return speech
    }

    private data class Result(
        val clip: String,
        val seconds: Double,
        val speechSeconds: Double,
        val coverage: Double,
        val shownSeconds: Double,
        val firstPersianAfterSpeechMs: Long?,
        val rtf: Double,
        val catchUps: Int,
        val persianTexts: Int,
    )

    private fun play(file: File): Result {
        val pcm = to16kMono(readWav(file))
        val speech = speechSteps(pcm)
        val models = ModelFiles(
            File(
                modelsDir,
                "en-fa.tzf",
            ),
            File(
                modelsDir,
                "silero_vad.onnx",
            ),
            File(
                modelsDir,
                "marian",
            ),
            sherpaDir = File(modelsDir, "zipformer-en-20M"),
            voxNexusDir = File(modelsDir, "voxnexus-en-24M-mnn"),
        )
        val subtitles = SubtitleManager()
        val config = LiveCaptionsConfig(
            // ML Kit is Android-only: the host measures with Marian (the developer translator)
            translatorBackend = TranslatorBackend.MARIAN_ONNX_CPU,
            asrBackend = engineUnderTest,
            asrThreadsOverride = threadsUnderTest,
        )
        val factory = NativeEngineFactory(
            models,
            config,
            { m, t -> println("E2E log: $m ${t?.message ?: ""}") },
        )
        val engine = LiveCaptionsEngine(
            factory,
            subtitles,
            config,
            logger = CaptionsLogger { level, _, message, _ ->
                if (level >= CaptionsLogger.Level.INFO && (message.contains("ASR_INITIALIZED") ||
                        message.contains("forcing a final") || message.contains("METRICS at stop"))
                ) {
                    println("E2E ${file.name}: $message")
                }
            },
        )
        engine.start()
        val deadline = System.currentTimeMillis() + 60_000
        while (!engine.isReady && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(
            "models did not load",
            engine.isReady,
        )
        val buffer = 320 // 20 ms
        val started = System.nanoTime()
        var nextStep = 0
        var covered = 0
        var shown = 0
        var firstSpeechStep = -1
        var firstPersianStep = -1
        var i = 0
        while (i < pcm.size) {
            val n = minOf(
                buffer,
                pcm.size - i,
            )
            engine.onPcm(
                pcm.copyOfRange(
                    i,
                    i + n,
                ),
                n,
                i * 1_000_000L / 16_000,
            )
            i += n
            val positionMs = i * 1_000L / 16_000 - SINK_DELAY_MS
            while (positionMs >= 0 && nextStep * STEP_MS <= positionMs && nextStep < speech.size) {
                val onScreen = CaptionTimeline.persianAt(
                    subtitles.current(),
                    nextStep * STEP_MS,
                ) != null
                if (speech[nextStep] && firstSpeechStep < 0) firstSpeechStep = nextStep
                if (onScreen) {
                    shown++
                    if (firstPersianStep < 0) firstPersianStep = nextStep
                    if (speech[nextStep]) covered++
                }
                nextStep++
            }
            val sleep = (i / 16_000.0 * 1e9).toLong() - (System.nanoTime() - started)
            if (sleep > 0) {
                Thread.sleep(
                    sleep / 1_000_000,
                    (sleep % 1_000_000).toInt(),
                )
            }
        }
        val rtf = engine.stats.realTimeFactor()
        val catchUps = engine.stats.asrCatchUps.get()
        val persian = engine.stats.persianTexts.get()
        engine.close()
        val speechCount = speech.count { it }
        return Result(
            clip = file.name,
            seconds = pcm.size / 16_000.0,
            speechSeconds = speechCount * STEP_MS / 1000.0,
            coverage = covered.toDouble() / speechCount.coerceAtLeast(1),
            shownSeconds = shown * STEP_MS / 1000.0,
            firstPersianAfterSpeechMs = if (firstPersianStep >= 0 && firstSpeechStep >= 0) {
                (firstPersianStep - firstSpeechStep) * STEP_MS
            } else {
                null
            },
            rtf = rtf,
            catchUps = catchUps,
            persianTexts = persian,
        )
    }

    @Test
    fun persianCoversTheSpeechOfRealClips() {
        assumeTrue(System.getProperty("livecaptions.e2e") == "true")
        assumeTrue(
            nativeDir != null && modelsDir?.isDirectory == true && audioDir?.isDirectory == true,
        )
        val clips = audioDir!!.listFiles { f -> f.name.endsWith(".wav") }!!.sortedBy { it.name }
            .filter { clipFilter == null || it.name in clipFilter }
        assumeTrue(clips.isNotEmpty())
        val results = clips.map { play(it) }
        for (r in results) {
            println(
                "E2E [$engineUnderTest t=$threadsUnderTest] %-34s %5.1fs speech %5.1fs | Persian on screen during %4.1f%% of the speech, %5.1fs in total | first Persian %s after the first speech | asr rtf %.2f catch-ups %d persian texts %d"
                    .format(
                        r.clip,
                        r.seconds,
                        r.speechSeconds,
                        r.coverage * 100,
                        r.shownSeconds,
                        r.firstPersianAfterSpeechMs?.let { "${it}ms" } ?: "never",
                        r.rtf,
                        r.catchUps,
                        r.persianTexts,
                    ),
            )
        }
        for (r in results) {
            assertTrue(
                "${r.clip}: no Persian line at all",
                r.firstPersianAfterSpeechMs != null,
            )
            assertTrue(
                "${r.clip}: Persian during only ${r.coverage} of the speech",
                r.coverage >= MIN_COVERAGE,
            )
        }
    }

    private companion object {
        const val STEP_MS = 100L
        const val STEP_SAMPLES = 1_600
        const val SINK_DELAY_MS = 250L
        const val MIN_COVERAGE = 0.4
    }
}
