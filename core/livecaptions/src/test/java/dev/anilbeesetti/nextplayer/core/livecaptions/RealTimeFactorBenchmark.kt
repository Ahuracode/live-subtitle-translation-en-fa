package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.audio.PcmConverter
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.StreamingResampler
import dev.anilbeesetti.nextplayer.core.livecaptions.translate.MarianTranslator
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in measurements with the real models and the host native library (not a test: nothing is
 * asserted). Run with -Dlivecaptions.benchmark=true plus the properties of
 * [NativePipelineIntegrationTest]; numbers are in docs/LIVE_CAPTIONS.md.
 */
class RealTimeFactorBenchmark {
    private val nativeDir = System.getProperty("livecaptions.native.dir")
    private val modelsDir = System.getProperty("livecaptions.models.dir")?.let(::File)
    private val audioDir = System.getProperty("livecaptions.audio.dir")?.let(::File)
    private val only = System.getProperty("bench.only").orEmpty()

    private val models by lazy {
        ModelFiles(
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
        )
    }

    private fun readWav16k(file: File): FloatArray {
        val bytes = RandomAccessFile(
            file,
            "r",
        ).use { f ->
            ByteArray(f.length().toInt()).also { f.readFully(it) }
        }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 0
        var ch = 0
        while (pos + 8 <= bytes.size) {
            val id = String(
                bytes,
                pos,
                4,
            )
            val size = b.getInt(pos + 4)
            if (id == "fmt ") {
                ch = b.getShort(pos + 10).toInt()
                rate = b.getInt(pos + 12)
            }
            if (id == "data") {
                val data = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
                data.put(
                    bytes,
                    pos + 8,
                    minOf(
                        size,
                        bytes.size - pos - 8,
                    ),
                ).flip()
                val mono = FloatArray(data.remaining() / (2 * ch))
                PcmConverter.downmixToMono(
                    data,
                    ch,
                    false,
                    mono,
                )
                val r = StreamingResampler(rate)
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
            pos += 8 + size + (size and 1)
        }
        error("no data")
    }

    /** jfk.wav four times with 1 s of silence between: ~48 s of speech-like load. */
    private fun clip(): FloatArray {
        val one = readWav16k(
            File(
                audioDir,
                "jfk.wav",
            ),
        )
        val gap = FloatArray(16_000)
        val out = ArrayList<Float>()
        repeat(4) {
            one.forEach(out::add)
            gap.forEach(out::add)
        }
        return out.toFloatArray()
    }

    private fun avail() {
        assumeTrue(System.getProperty("livecaptions.benchmark") == "true")
        assumeTrue(
            nativeDir != null && modelsDir?.isDirectory == true && audioDir?.isDirectory == true,
        )
    }

    /** Streams [pcm] in chunkMs pieces as fast as possible: rtf, p95 and max push ms. */
    private fun asrRun(
        config: LiveCaptionsConfig,
        pcm: FloatArray,
        stop: AtomicBoolean? = null,
    ): Triple<Double, Long, Long> {
        val rec = NativeEngineFactory(
            models,
            config,
        ).createRecognizer()
        rec.use { r ->
            r.prepareCurrentThread()
            val chunk = r.chunkMs * 16
            val pushes = ArrayList<Long>()
            val started = System.nanoTime()
            r.newSession(
                "en",
                "en",
            ).use { s ->
                var i = 0
                while (i < pcm.size) {
                    val n = minOf(
                        chunk,
                        pcm.size - i,
                    )
                    val t = System.nanoTime()
                    s.push(
                        pcm,
                        i,
                        n,
                    )
                    pushes += (System.nanoTime() - t) / 1_000_000
                    i += n
                }
                s.finish()
            }
            val sec = (System.nanoTime() - started) / 1e9
            stop?.set(true)
            pushes.sort()
            return Triple(
                sec / (pcm.size / 16_000.0),
                pushes[pushes.size * 95 / 100],
                pushes.last(),
            )
        }
    }

    @Test
    fun asrRealTimeFactor() {
        avail()
        if (only.isNotEmpty() && only != "asr") return
        val pcm = clip()
        println(
            "BENCH clip ${pcm.size / 16_000.0}s, " +
                "cpus=${Runtime.getRuntime().availableProcessors()}",
        )
        for (threads in listOf(
            1,
            2,
        )) {
            for (beam in listOf(
                1,
                2,
            )) {
                for (low in listOf(
                    true,
                    false,
                )) {
                    val (rtf, p95, max) = asrRun(
                        LiveCaptionsConfig(
                            asrThreads = threads,
                            asrBeam = beam,
                            lowCpu = low,
                        ),
                        pcm,
                    )
                    println(
                        (
                            "BENCH ASR threads=$threads beam=$beam lowCpu=$low rtf=%.3f " +
                                "push p95=${p95}ms max=${max}ms"
                            ).format(
                            rtf,
                        ),
                    )
                }
            }
        }
    }

    private val sentences = listOf(
        "And so my fellow Americans, ask not what your country can do for you.",
        "Ask what you can do for your country.",
        "I don't know what you're talking about, but we need to leave right now.",
        "The weather tomorrow will be sunny with a chance of rain in the evening.",
        "She told me that she would never come back to this city again.",
        "We have been working on this project for almost three years.",
        "Can you please tell me where the nearest train station is?",
        "If we don't find the money by Friday, everything we built will be lost.",
    )

    private fun mtRun(t: MarianTranslator, beam: Int): Double {
        repeat(2) {
            t.translate(
                sentences[it],
                beam,
            )
        }
        val started = System.nanoTime()
        sentences.forEach {
            t.translate(
                it,
                beam,
            )
        }
        return (System.nanoTime() - started) / 1e6 / sentences.size
    }

    @Test
    fun translatorLatency() {
        assumeTrue(
            System.getProperty(
                "livecaptions.benchmark",
            ) == "true" && modelsDir?.isDirectory == true,
        )
        if (only.isNotEmpty() && only != "mt") return
        for (threads in listOf(
            1,
            2,
        )) {
            for (spin in listOf(
                true,
                false,
            )) {
                val loadStart = System.nanoTime()
                MarianTranslator.load(
                    models.marianDir,
                    threads = threads,
                    allowSpinning = spin,
                ).use { t ->
                    val loadMs = (System.nanoTime() - loadStart) / 1_000_000
                    val greedy = mtRun(
                        t,
                        1,
                    )
                    val beam2 = if (spin) {
                        Double.NaN
                    } else {
                        mtRun(
                            t,
                            2,
                        )
                    }
                    println(
                        (
                            "BENCH MT threads=$threads spin=$spin load=${loadMs}ms " +
                                "greedy=%.0fms/sentence beam2=%.0fms/sentence"
                            ).format(
                            greedy,
                            beam2,
                        ),
                    )
                }
            }
        }
        val mem = Runtime.getRuntime()
        println("BENCH JVM heap used ${(mem.totalMemory() - mem.freeMemory()) / 1_000_000} MB")
    }

    /** The app's case: recognition and translation at the same time on the same cores. */
    @Test
    fun asrWhileTranslating() {
        avail()
        if (only.isNotEmpty() && only != "both") return
        val pcm = clip()
        val (alone, _, _) = asrRun(
            LiveCaptionsConfig(translatorBackend = TranslatorBackend.MARIAN_ONNX_CPU),
            pcm,
        )
        println("BENCH BOTH asr alone (app config) rtf=%.3f".format(alone))
        for (spin in listOf(
            true,
            false,
        )) {
            val stop = AtomicBoolean(false)
            val count = AtomicInteger()
            val translator = MarianTranslator.load(
                models.marianDir,
                threads = 2,
                allowSpinning = spin,
            )
            val mt = Thread {
                var i = 0
                while (!stop.get()) {
                    translator.translate(
                        sentences[i++ % sentences.size],
                        1,
                    )
                    count.incrementAndGet()
                    // the app translates a sentence every couple of seconds, not back to back
                    Thread.sleep(300)
                }
            }.apply { start() }
            val (rtf, p95, max) = asrRun(
                LiveCaptionsConfig(translatorBackend = TranslatorBackend.MARIAN_ONNX_CPU),
                pcm,
                stop,
            )
            mt.join()
            translator.close()
            println(
                (
                    "BENCH BOTH mt spin=$spin asr rtf=%.3f push p95=${p95}ms max=${max}ms, " +
                        "translations=${count.get()}"
                    ).format(
                    rtf,
                ),
            )
        }
    }
}
