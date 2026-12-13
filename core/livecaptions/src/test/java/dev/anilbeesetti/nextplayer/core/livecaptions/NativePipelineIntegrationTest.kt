package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.PcmConverter
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.StreamingResampler
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelCatalog
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelManager
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.text.PersianText
import dev.anilbeesetti.nextplayer.core.livecaptions.text.joinToCaptionText
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Real tinyasr (host build of the JNI bridge) + real models + real speech.
 * Skipped unless -Dlivecaptions.native.dir, -Dlivecaptions.models.dir and -Dlivecaptions.audio.dir
 * are set. Prints transcripts, WER and timings; asserts only loose bounds, since this runs on
 * whatever host CPU is available (numbers in docs/LIVE_CAPTIONS.md).
 */
class NativePipelineIntegrationTest {
    private val nativeDir = System.getProperty("livecaptions.native.dir")
    private val modelsDir = System.getProperty("livecaptions.models.dir")?.let(::File)
    private val audioDir = System.getProperty("livecaptions.audio.dir")?.let(::File)

    /**
     * Only jfk.wav is always downloaded by CI; the other clips come from an optional archive.
     * A missing one skips its test instead of failing the job that gates releases (it failed on
     * every run with FileNotFoundException, hiding whether the real pipeline worked).
     */
    private fun assumeFixture(name: String) {
        assumeTrue(
            "missing test audio $name",
            File(
                audioDir,
                name,
            ).isFile,
        )
    }

    private fun assumeAvailable() {
        assumeTrue(
            nativeDir != null && modelsDir?.isDirectory == true && audioDir?.isDirectory == true,
        )
    }

    private val models by lazy {
        ModelFiles(
            asrModel = File(
                modelsDir,
                "en-fa.tzf",
            ),
            vadModel = File(
                modelsDir,
                "silero_vad.onnx",
            ),
            marianDir = File(
                modelsDir,
                "marian",
            ),
        )
    }

    /** 16-bit PCM WAV → (sampleRate, channels, interleaved samples as bytes). */
    private fun readWav(file: File): Triple<Int, Int, ByteBuffer> {
        RandomAccessFile(
            file,
            "r",
        ).use { f ->
            val bytes = ByteArray(f.length().toInt()).also { f.readFully(it) }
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
                    val data = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
                    data.put(
                        bytes,
                        pos + 8,
                        minOf(
                            size,
                            bytes.size - pos - 8,
                        ),
                    ).flip()
                    return Triple(
                        rate,
                        channels,
                        data,
                    )
                }
                pos += 8 + size + (size and 1)
            }
            error("no data chunk in $file")
        }
    }

    /** Through the same downmix + resampler the player tap uses. */
    private fun to16kMono(file: File): FloatArray {
        val (rate, channels, data) = readWav(file)
        val mono = FloatArray(data.remaining() / (2 * channels))
        PcmConverter.downmixToMono(
            data,
            channels,
            false,
            mono,
        )
        val r = StreamingResampler(rate)
        val out = FloatArray(r.maxOutput(mono.size))
        val n = r.process(
            mono,
            0,
            mono.size,
            out,
        )
        return out.copyOf(n)
    }

    private fun normalize(s: String) = PersianText.normalize(s).lowercase()
        .replace(
            '\u200C',
            ' ',
        )
        .replace(
            Regex("[^\\p{L}\\p{N}' ]"),
            " ",
        )
        .split(Regex("\\s+")).filter { it.isNotBlank() }

    private fun wer(ref: String, hyp: String): Double {
        val r = normalize(ref)
        val h = normalize(hyp)
        val d = Array(r.size + 1) { IntArray(h.size + 1) }
        for (i in 0..r.size) d[i][0] = i
        for (j in 0..h.size) d[0][j] = j
        for (i in 1..r.size) {
            for (j in 1..h.size) {
                d[i][j] = minOf(
                    d[i - 1][j] + 1,
                    d[i][j - 1] + 1,
                    d[i - 1][j - 1] + if (r[i - 1] == h[j - 1]) 0 else 1,
                )
            }
        }
        return d[r.size][h.size].toDouble() / r.size.coerceAtLeast(1)
    }

    /** Streams [pcm] through one tinyasr session as fast as possible. */
    private fun transcribe(
        recognizer: SpeechRecognizer,
        pcm: FloatArray,
        langs: String?,
    ): Pair<String, Double> {
        val words = ArrayList<CaptionWord>()
        val chunk = recognizer.chunkMs * 16
        val started = System.nanoTime()
        recognizer.newSession(
            langs,
            langs?.substringBefore(','),
        ).use { s ->
            var i = 0
            val handle = { events: List<AsrEvent> ->
                events.filterIsInstance<AsrEvent.Commit>().forEach { c ->
                    c.words.forEach { w ->
                        words +=
                            CaptionWord(
                                w.text,
                                (w.start * 1000).toLong(),
                                (w.end * 1000).toLong(),
                                w.join,
                            )
                    }
                }
            }
            while (i < pcm.size) {
                val n = minOf(
                    chunk,
                    pcm.size - i,
                )
                handle(
                    s.push(
                        pcm,
                        i,
                        n,
                    ),
                )
                i += n
            }
            handle(s.finish())
        }
        val seconds = (System.nanoTime() - started) / 1e9
        return words.joinToCaptionText() to seconds / (pcm.size / 16_000.0)
    }

    @Test
    fun modelFilesMatchTheCatalogHashes() {
        assumeTrue(modelsDir?.isDirectory == true)
        assertEquals(
            ModelCatalog.ASR.installedSha256,
            ModelManager.sha256(models.asrModel),
        )
        assertEquals(
            ModelCatalog.VAD.installedSha256,
            ModelManager.sha256(models.vadModel),
        )
        for (m in ModelCatalog.MARIAN_FILES) {
            assertEquals(
                m.fileName,
                m.installedSha256,
                ModelManager.sha256(
                    File(
                        models.marianDir,
                        m.fileName.substringAfter('/'),
                    ),
                ),
            )
        }
    }

    @Test
    fun recognizesEnglishAndPersianSpeech() {
        assumeAvailable()
        assumeFixture("librispeech_refs.txt")
        assumeFixture("fa_refs.txt")
        val factory = NativeEngineFactory(
            models,
            LiveCaptionsConfig(translatorBackend = TranslatorBackend.MARIAN_ONNX_CPU),
        )
        factory.createRecognizer().use { recognizer ->
            recognizer.prepareCurrentThread()
            val enRefs = File(
                audioDir,
                "librispeech_refs.txt",
            ).readLines().filter {
                it.isNotBlank()
            }
            val faRefs = File(
                audioDir,
                "fa_refs.txt",
            ).readLines().filter { it.isNotBlank() }
            val enHyp = StringBuilder()
            var rtfSum = 0.0
            for (i in enRefs.indices) {
                val (text, rtf) = transcribe(
                    recognizer,
                    to16kMono(
                        File(
                            audioDir,
                            "ls${i}_16k.wav",
                        ),
                    ),
                    "en",
                )
                println(
                    "ASR en[$i] rtf=%.3f wer=%.3f | %s".format(
                        rtf,
                        wer(
                            enRefs[i],
                            text,
                        ),
                        text,
                    ),
                )
                enHyp.append(text).append(' ')
                rtfSum += rtf
            }
            val faHyp = StringBuilder()
            for (i in faRefs.indices) {
                val (text, rtf) = transcribe(
                    recognizer,
                    to16kMono(
                        File(
                            audioDir,
                            "fa$i.wav",
                        ),
                    ),
                    "fa",
                )
                println(
                    "ASR fa[$i] rtf=%.3f wer=%.3f | %s | ref: %s".format(
                        rtf,
                        wer(
                            faRefs[i],
                            text,
                        ),
                        text,
                        faRefs[i],
                    ),
                )
                faHyp.append(text).append(' ')
                rtfSum += rtf
            }
            val enWer = wer(
                enRefs.joinToString(" "),
                enHyp.toString(),
            )
            val faWer = wer(
                faRefs.joinToString(" "),
                faHyp.toString(),
            )
            println(
                "ASR corpus WER en=%.3f (LibriSpeech dummy, 8 utt) fa=%.3f (Common Voice fa, 8 utt), mean RTF=%.3f"
                    .format(
                        enWer,
                        faWer,
                        rtfSum / (enRefs.size + faRefs.size),
                    ),
            )
            assertTrue(
                "English WER $enWer",
                enWer < 0.35,
            )
            assertTrue(
                "Persian WER $faWer",
                faWer < 0.6,
            )
        }
    }

    /**
     * Whole pipeline as in the app: audio delivered in 20 ms buffers at [speed] × real time with
     * media timestamps, language gate, sentence stabilizer and translation. Checks that captions
     * land on the media timeline where the speech is.
     */
    private fun runPipeline(
        file: String,
        speed: Double,
        startUs: Long = 5_000_000L,
    ): List<dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment> {
        // optional fixtures (LIVECAPTIONS_FIXTURES_URL in CI): skip, not fail, when absent
        assumeFixture(file)
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            NativeEngineFactory(
                models,
                LiveCaptionsConfig(translatorBackend = TranslatorBackend.MARIAN_ONNX_CPU),
            ),
            subtitles,
            log = {
                    m,
                    t,
                ->
                println("engine: $m ${t ?: ""}")
            },
            perf = { println("perf: $it") },
        )
        engine.start()
        val pcm = to16kMono(
            File(
                audioDir,
                file,
            ),
        )
        val buffer = 320 // 20 ms
        val started = System.nanoTime()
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
                startUs + i * 1_000_000L / 16_000,
            )
            i += n
            val due = (i / 16_000.0 / speed * 1e9).toLong()
            val sleep = due - (System.nanoTime() - started)
            if (sleep > 0) {
                Thread.sleep(
                    sleep / 1_000_000,
                    (sleep % 1_000_000).toInt(),
                )
            }
        }
        engine.onStreamEnd()
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline &&
            (
                !engine.isDrained ||
                    subtitles.current().finals.any { it.status == SegmentStatus.TRANSLATING }
                )
        ) {
            Thread.sleep(50)
        }
        println(
            "drained ${engine.isDrained} %.1f s after the last audio".format(
                (System.nanoTime() - started) / 1e9 - pcm.size / 16_000.0 / speed,
            ),
        )
        val finals = subtitles.current().finals
        engine.close()
        val endUs = startUs + pcm.size * 1_000_000L / 16_000
        for (s in finals) {
            val lagMs = s.availableAtMs - s.endTimeMs
            println(
                "SEG [%6d-%6d] avail+%5d %s %-19s | %s | %s".format(
                    s.startTimeMs,
                    s.endTimeMs,
                    lagMs,
                    s.language,
                    s.status,
                    s.originalText,
                    s.translatedText ?: "",
                ),
            )
            assertTrue(s.startTimeMs >= startUs / 1000 - 200 && s.endTimeMs <= endUs / 1000 + 500)
        }
        return finals
    }

    @Test
    fun pipelineEnglishTranslatesToPersian() {
        assumeAvailable()
        val finals = runPipeline(
            "en_long.wav",
            speed = 2.0,
        )
        assertTrue(finals.size >= 6)
        assertTrue(
            finals.count {
                it.language == CaptionLanguage.ENGLISH &&
                    !it.translatedText.isNullOrBlank()
            } >=
                finals.size / 2,
        )
    }

    /**
     * Real audio → tinyasr → Marian → what the Persian-only overlay shows, at real-time playback:
     * a Persian line must be on screen while the clip plays (jfk.wav: tinyasr commits nothing
     * before the end of the audio, so this needs the draft translation of partial words).
     */
    @Test
    fun persianIsOnScreenWhileRealEnglishAudioPlays() {
        assumeAvailable()
        val file = File(
            audioDir,
            "jfk.wav",
        )
        assumeTrue(file.isFile)
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            NativeEngineFactory(
                models,
                LiveCaptionsConfig(translatorBackend = TranslatorBackend.MARIAN_ONNX_CPU),
            ),
            subtitles,
            perf = { println("perf: $it") },
        )
        engine.start()
        val loadDeadline = System.currentTimeMillis() + 60_000
        while (!engine.isReady && System.currentTimeMillis() < loadDeadline) Thread.sleep(20)
        assertTrue(
            "models did not load",
            engine.isReady,
        )
        val pcm = to16kMono(file)
        val step = 1_600 // 100 ms
        val started = System.nanoTime()
        var shownSteps = 0
        var firstPersian: String? = null
        var i = 0
        while (i < pcm.size) {
            val n = minOf(
                step,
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
            val position = i * 1_000L / 16_000 - 200
            CaptionTimeline.persianAt(
                subtitles.current(),
                position,
            )?.let {
                shownSteps++
                if (firstPersian == null) firstPersian = "${position}ms: ${it.translatedText}"
            }
            val sleep = (i / 16_000.0 * 1e9).toLong() - (System.nanoTime() - started)
            if (sleep > 0) Thread.sleep(sleep / 1_000_000)
        }
        engine.close()
        println(
            "first Persian line $firstPersian; on screen ${shownSteps * 100}ms of ${pcm.size / 16}ms",
        )
        assertTrue(
            "no Persian line while jfk.wav played",
            firstPersian != null,
        )
    }

    @Test
    fun pipelineEnglishWithBackgroundMusic() {
        assumeAvailable()
        val finals = runPipeline(
            "en_music.wav",
            speed = 2.0,
        )
        assertTrue(finals.size >= 6)
    }

    @Test
    fun pipeline44kStereoThroughTheResampler() {
        assumeAvailable()
        val finals = runPipeline(
            "en_long_44k_stereo.wav",
            speed = 2.0,
        )
        assertTrue(finals.size >= 6)
    }

    /** Real-time delivery, as during playback at 1x: how long after a sentence ends it is final. */
    @Test
    fun latencyAtRealTime() {
        assumeAvailable()
        assumeTrue(System.getProperty("livecaptions.realtime") == "true")
        val finals = runPipeline(
            "en_long.wav",
            speed = 1.0,
        )
        val lags = finals.map { it.availableAtMs - it.endTimeMs }.sorted()
        println(
            "LATENCY final+translated after sentence end: median=${lags[lags.size / 2]} ms, max=${lags.last()} ms (n=${lags.size})",
        )
    }
}
