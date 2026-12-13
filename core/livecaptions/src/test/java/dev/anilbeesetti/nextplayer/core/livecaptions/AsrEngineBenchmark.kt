package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrBackend
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.PcmConverter
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.StreamingResampler
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in comparison of the recognizers (not a test: nothing is asserted). Every *.wav of the
 * audio directory is streamed in 320 ms chunks as fast as possible through the same
 * [SpeechRecognizer] interface the engine uses; printed per engine, thread count and clip: the
 * real-time factor, how far behind the audio the finals come (audio heard when a word is
 * committed minus the end of that word), the first final, and the transcript (written to
 * -Dbench.out=<dir> for WER scoring).
 *
 * -Dlivecaptions.benchmark=true -Dbench.engines=TINYASR,SHERPA_ZIPFORMER,VOXNEXUS_MNN
 * -Dbench.threads=1,2,4 plus the properties of [NativePipelineIntegrationTest]. Results in
 * docs/LIVE_CAPTIONS_ASR.md.
 */
class AsrEngineBenchmark {
    private val modelsDir = System.getProperty("livecaptions.models.dir")?.let(::File)
    private val audioDir = System.getProperty("livecaptions.audio.dir")?.let(::File)
    private val outDir = System.getProperty("bench.out")?.let(::File)

    private fun readWav16k(file: File): FloatArray {
        val bytes = RandomAccessFile(file, "r").use { f -> ByteArray(f.length().toInt()).also { f.readFully(it) } }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 0
        var ch = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val size = b.getInt(pos + 4)
            if (id == "fmt ") {
                ch = b.getShort(pos + 10).toInt()
                rate = b.getInt(pos + 12)
            }
            if (id == "data") {
                val n = minOf(size, bytes.size - pos - 8)
                val data = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder())
                data.put(bytes, pos + 8, n).flip()
                val mono = FloatArray(n / (2 * ch))
                PcmConverter.downmixToMono(
                    data,
                    ch,
                    PcmConverter.SampleFormat.PCM_16BIT,
                    mono,
                    PcmConverter.downmixWeights(ch),
                )
                val r = StreamingResampler(rate)
                val out = FloatArray(r.maxOutput(mono.size))
                return out.copyOf(r.process(mono, 0, mono.size, out))
            }
            pos += 8 + size + (size and 1)
        }
        error("no data in $file")
    }

    private data class Run(
        val rtf: Double,
        val p95PushMs: Long,
        val maxPushMs: Long,
        val loadMs: Long,
        val meanFinalLagMs: Long,
        val maxFinalLagMs: Long,
        val firstFinalMs: Long?,
        val text: String,
        val label: String,
    )

    private fun run(backend: AsrBackend, threads: Int, pcm: FloatArray): Run {
        val models = ModelFiles(
            File(modelsDir, "en-fa.tzf"),
            File(modelsDir, "silero_vad.onnx"),
            File(modelsDir, "marian"),
            sherpaDir = File(modelsDir, "zipformer-en-20M"),
            voxNexusDir = File(modelsDir, "voxnexus-en-24M-mnn"),
        )
        val config = LiveCaptionsConfig(
            asrBackend = backend,
            asrThreads = threads,
            asrThreadsOverride = threads,
        )
        val loadStarted = System.nanoTime()
        val rec = NativeEngineFactory(models, config).createRecognizer()
        rec.prepareCurrentThread()
        val loadMs = (System.nanoTime() - loadStarted) / 1_000_000
        val words = ArrayList<String>()
        val lags = ArrayList<Long>()
        var firstFinal: Long? = null
        val pushes = ArrayList<Long>()
        var busy = 0L
        rec.use { r ->
            r.newSession("en", "en").use { s ->
                val chunk = 5_120
                var i = 0
                fun take(events: List<AsrEvent>, heardMs: Long) {
                    for (e in events) {
                        if (e is AsrEvent.Commit && e.words.isNotEmpty()) {
                            if (firstFinal == null) firstFinal = heardMs
                            words += e.words.map { it.text }
                            lags += heardMs - (e.words.last().end * 1000).toLong()
                        }
                    }
                }
                while (i < pcm.size) {
                    val n = minOf(chunk, pcm.size - i)
                    val t = System.nanoTime()
                    val ev = s.push(pcm, i, n)
                    val dt = System.nanoTime() - t
                    busy += dt
                    pushes += dt / 1_000_000
                    i += n
                    take(ev, i * 1000L / 16_000)
                }
                val t = System.nanoTime()
                val ev = s.finish()
                busy += System.nanoTime() - t
                take(ev, pcm.size * 1000L / 16_000)
            }
        }
        pushes.sort()
        return Run(
            rtf = busy / 1e9 / (pcm.size / 16_000.0),
            p95PushMs = pushes[pushes.size * 95 / 100],
            maxPushMs = pushes.last(),
            loadMs = loadMs,
            meanFinalLagMs = if (lags.size > 1) lags.dropLast(1).average().toLong() else 0,
            maxFinalLagMs = if (lags.size > 1) lags.dropLast(1).max() else 0,
            firstFinalMs = firstFinal,
            text = words.joinToString(" "),
            label = rec.label,
        )
    }

    @Test
    fun compareRecognizers() {
        assumeTrue(System.getProperty("livecaptions.benchmark") == "true")
        assumeTrue(modelsDir?.isDirectory == true && audioDir?.isDirectory == true)
        val engines = (System.getProperty("bench.engines") ?: "TINYASR,SHERPA_ZIPFORMER,VOXNEXUS_MNN")
            .split(',').map { AsrBackend.valueOf(it.trim()) }
        val threads = (System.getProperty("bench.threads") ?: "1,2,4").split(',').map { it.trim().toInt() }
        val clips = audioDir!!.listFiles { f -> f.name.endsWith(".wav") }!!.sortedBy { it.name }
            .filter { System.getProperty("bench.clips")?.split(',')?.contains(it.name) ?: true }
        println("BENCH cpus=${Runtime.getRuntime().availableProcessors()}")
        for (clip in clips) {
            val pcm = readWav16k(clip)
            for (engine in engines) {
                for (n in threads) {
                    val r = runCatching { run(engine, n, pcm) }.getOrElse {
                        println("BENCH ${clip.name} $engine t=$n FAILED: $it")
                        continue
                    }
                    println(
                        String.format(
                            java.util.Locale.ROOT,
                            "BENCH %-32s %-16s t=%d rtf=%.3f push p95=%dms max=%dms load=%dms " +
                                "final-lag mean=%dms max=%dms first-final=%sms words=%d | %s",
                            clip.name,
                            engine,
                            n,
                            r.rtf,
                            r.p95PushMs,
                            r.maxPushMs,
                            r.loadMs,
                            r.meanFinalLagMs,
                            r.maxFinalLagMs,
                            r.firstFinalMs?.toString() ?: "-",
                            r.text.split(' ').count { it.isNotBlank() },
                            r.label,
                        ),
                    )
                    outDir?.let {
                        it.mkdirs()
                        File(it, "hyp_${engine}_t${n}_${clip.nameWithoutExtension}.txt").writeText(r.text)
                    }
                }
            }
        }
    }
}
