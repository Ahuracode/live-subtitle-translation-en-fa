package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrBackend
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEngineChoice
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.DeviceProfile
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.VoxNexusMnn
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.SherpaAsrEngine
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelCatalog
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelManager
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.persianText
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 7 (Galaxy A31 field log): finals forced after a stall, the newest final of a burst
 * translated instead of dropped, drafts paused while behind, memory trimming, and the choice of
 * recognizer.
 */
class Round7PipelineTest {

    /**
     * A recognizer that stalls like tinyasr did on the A31: one word every 0.4 s, all of them
     * partial ("open"), nothing committed while pushing; only finishing the session commits.
     */
    private class StallingRecognizer : SpeechRecognizer {
        val sessions = java.util.concurrent.atomic.AtomicInteger()
        override val chunkMs = 100
        override fun newSession(languages: String?, startLanguage: String?): RecognizerSession {
            sessions.incrementAndGet()
            return object : RecognizerSession {
                var samples = 0L
                fun heard(): List<AsrWord> {
                    val t = samples / 16_000.0
                    return (0 until (t / 0.4).toInt()).map { i -> AsrWord("w$i", i * 0.4, i * 0.4 + 0.3) }
                }
                override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                    samples += count
                    val h = heard()
                    return if (h.isEmpty()) emptyList() else listOf(AsrEvent.Partial(h, emptyList()))
                }
                override fun finish(): List<AsrEvent> = listOf(AsrEvent.Commit(heard()))
                override val language: String? = "en"
                override fun close() {}
            }
        }
        override fun close() {}
    }

    /**
     * Commits [sentences] sentences of 4 words (timed from 0 s on) all at once when [burstAtSec]
     * of audio was heard, like tinyasr's catch-up burst on the A31.
     */
    private class BurstRecognizer(private val burstAtSec: Double, private val sentences: Int) : SpeechRecognizer {
        override val chunkMs = 100
        override fun newSession(languages: String?, startLanguage: String?) = object : RecognizerSession {
            var samples = 0L
            var done = false
            override fun push(pcm: FloatArray, offset: Int, count: Int): List<AsrEvent> {
                samples += count
                if (done || samples / 16_000.0 < burstAtSec) return emptyList()
                done = true
                val words = (0 until sentences * 4).map { i ->
                    val text = if (i % 4 == 3) "w$i." else "w$i"
                    AsrWord(text, i * 0.5, i * 0.5 + 0.4)
                }
                return listOf(AsrEvent.Commit(words))
            }
            override fun finish() = emptyList<AsrEvent>()
            override val language: String? = "en"
            override fun close() {}
        }
        override fun close() {}
    }

    private class Factory(
        private val recognizer: () -> SpeechRecognizer,
        private val translator: () -> SentenceTranslator,
    ) : EngineFactory {
        override fun createRecognizer() = recognizer()
        override fun createTranslator() = translator()
    }

    private fun feed(engine: LiveCaptionsEngine, fromSec: Double, toSec: Double) {
        val chunk = FloatArray(1_600)
        var t = fromSec
        while (t < toSec - 1e-9) {
            engine.onPcm(chunk, chunk.size, (t * 1_000_000).toLong())
            t += 0.1
        }
    }

    private fun waitFor(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout")
            Thread.sleep(10)
        }
    }

    private val base = LiveCaptionsConfig(
        speculativeDebounceMs = 0,
        maxStartBacklogMs = Long.MAX_VALUE,
        maxRecognitionLagMs = Long.MAX_VALUE / 1_000_000,
    )

    @Test
    fun aRecognizerThatNeverCommitsIsForcedToGiveAFinal() {
        val subtitles = SubtitleManager()
        val recognizer = StallingRecognizer()
        val engine = LiveCaptionsEngine(
            Factory({ recognizer }, { SentenceTranslator { "fa:$it" } }),
            subtitles,
            base.copy(
                maxUncommittedMs = 3_000,
                speculativeTranslation = false,
                // long sentences, so only the forced final can close one
                sentenceMaxGapMs = 60_000,
                sentenceMaxMs = 60_000,
                sentenceMaxWords = 1_000,
            ),
        )
        engine.start()
        waitFor { engine.isReady }
        feed(engine, 0.0, 4.0)
        waitFor { engine.stats.asrForcedFinals.get() >= 1 }
        waitFor { subtitles.current().finals.any { it.persianText != null } }
        assertTrue("a new session continues after the forced final", recognizer.sessions.get() >= 2)
        engine.close()
    }

    @Test
    fun aRecognizerThatCommitsIsNotForced() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            Factory({ BurstRecognizer(1.0, 2) }, { SentenceTranslator { "fa:$it" } }),
            subtitles,
            base.copy(maxUncommittedMs = 3_000),
        )
        engine.start()
        waitFor { engine.isReady }
        feed(engine, 0.0, 6.0)
        waitFor { subtitles.current().finals.size == 2 }
        Thread.sleep(200)
        assertEquals(0, engine.stats.asrForcedFinals.get())
        engine.close()
    }

    @Test
    fun theNewestFinalOfALateBurstIsTranslatedTheOlderOnesSkipped() {
        val subtitles = SubtitleManager()
        val gate = java.util.concurrent.CountDownLatch(1)
        val engine = LiveCaptionsEngine(
            Factory(
                { BurstRecognizer(burstAtSec = 30.0, sentences = 4) },
                {
                    SentenceTranslator {
                        gate.await()
                        "fa:$it"
                    }
                },
            ),
            subtitles,
            base.copy(
                speculativeTranslation = false,
                translationStaleMs = 5_000,
                translationQueueCapacity = 10,
            ),
        )
        engine.start()
        waitFor { engine.isReady }
        feed(engine, 0.0, 30.5)
        waitFor { subtitles.current().finals.size == 4 }
        gate.countDown()
        waitFor { subtitles.current().finals.last().status == SegmentStatus.DONE }
        val finals = subtitles.current().finals
        assertTrue("the newest final is shown in Persian", finals.last().persianText != null)
        // each final is either skipped as stale or (the newest when it was polled) translated
        waitFor {
            engine.metrics.finalsStale.get() + engine.metrics.finalsLateTranslated.get() == 4
        }
        assertTrue(engine.metrics.finalsLateTranslated.get() >= 1)
        assertTrue("older finals of the burst are skipped", engine.metrics.finalsStale.get() >= 2)
        engine.close()
    }

    @Test
    fun withTheBurstRuleOffEveryLateFinalIsStale() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            Factory({ BurstRecognizer(30.0, 3) }, { SentenceTranslator { "fa:$it" } }),
            subtitles,
            base.copy(
                speculativeTranslation = false,
                translationStaleMs = 5_000,
                translateNewestOfBurst = false,
            ),
        )
        engine.start()
        waitFor { engine.isReady }
        feed(engine, 0.0, 30.5)
        waitFor { engine.metrics.finalsStale.get() == 3 }
        assertEquals(0, engine.metrics.finalsLateTranslated.get())
        engine.close()
    }

    @Test
    fun draftsArePausedWhileThePipelineIsBehind() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            Factory({ StallingRecognizer() }, { SentenceTranslator { "fa:$it" } }),
            subtitles,
            // any lag counts as behind
            base.copy(speculativePauseLagMs = -1, maxUncommittedMs = 60_000),
        )
        engine.start()
        waitFor { engine.isReady }
        feed(engine, 0.0, 3.0)
        waitFor { engine.stats.speculativePauses.get() >= 1 }
        Thread.sleep(300)
        assertEquals("no draft translated while behind", 0, engine.metrics.speculativeStarted.get())
        engine.close()
    }

    @Test
    fun draftsAreTranslatedWhenNotBehind() {
        val subtitles = SubtitleManager()
        val engine = LiveCaptionsEngine(
            Factory({ StallingRecognizer() }, { SentenceTranslator { "fa:$it" } }),
            subtitles,
            base.copy(speculativePauseLagMs = 60_000, maxUncommittedMs = 60_000),
        )
        engine.start()
        waitFor { engine.isReady }
        // continuous speech: the 4.5 s window closes the first draft segment
        feed(engine, 0.0, 6.0)
        waitFor { engine.metrics.speculativeStarted.get() >= 1 }
        engine.close()
    }

    @Test
    fun trimHistoryKeepsTheNewestCaptions() {
        val subtitles = SubtitleManager()
        repeat(10) { i ->
            subtitles.upsert(
                dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment(
                    id = i + 1L,
                    originalText = "s$i",
                    translatedText = "fa$i",
                    startTimeMs = i * 1_000L,
                    endTimeMs = i * 1_000L + 900,
                    language = dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage.ENGLISH,
                    confidence = 1f,
                    status = SegmentStatus.DONE,
                    words = emptyList(),
                    isFinal = true,
                    availableAtMs = i * 1_000L + 900,
                    generation = subtitles.generation,
                ),
            )
        }
        assertEquals(6, subtitles.trimHistory(LiveCaptionsEngine.keepFinals(critical = true)))
        assertEquals(listOf("s6", "s7", "s8", "s9"), subtitles.current().finals.map { it.originalText })
        assertEquals(0, subtitles.trimHistory(32))
    }

    // ---- choice of recognizer ----

    private val a31 = DeviceProfile(bigCores = 2, totalCores = 8, ramMb = 3_666)
    private val flagship = DeviceProfile(bigCores = 4, totalCores = 8, ramMb = 12_000)

    @Test
    fun bigCoresComeFromCpuCapacity() {
        // Helio P65: 2x A75 + 6x A55
        assertEquals(2, DeviceProfile.bigCoreCount(listOf(380, 380, 380, 380, 380, 380, 1024, 1024)))
        // 1 prime + 3 big + 4 little: the prime alone is joined by the next cluster
        assertEquals(4, DeviceProfile.bigCoreCount(listOf(300, 300, 300, 300, 800, 800, 800, 1024)))
        assertEquals(8, DeviceProfile.bigCoreCount(List(8) { 0 }))
        assertTrue(a31.isWeak)
        assertFalse(flagship.isWeak)
    }

    @Test
    fun autoPrefersVoxNexusThenZipformerThenTinyasr() {
        val both = AsrEngineChoice.Availability(voxNexus = true, zipformer = true)
        val zipOnly = AsrEngineChoice.Availability(voxNexus = false, zipformer = true)
        val none = AsrEngineChoice.Availability(voxNexus = false, zipformer = false)
        assertEquals(AsrBackend.VOXNEXUS_MNN, AsrEngineChoice.choose(AsrBackend.AUTO, a31, both, 2).backend)
        assertEquals(AsrBackend.SHERPA_ZIPFORMER, AsrEngineChoice.choose(AsrBackend.AUTO, a31, zipOnly, 2).backend)
        assertEquals(AsrBackend.TINYASR, AsrEngineChoice.choose(AsrBackend.AUTO, a31, none, 2).backend)
        // manual override in Settings
        assertEquals(AsrBackend.TINYASR, AsrEngineChoice.choose(AsrBackend.TINYASR, a31, both, 2).backend)
        assertEquals(
            AsrBackend.SHERPA_ZIPFORMER,
            AsrEngineChoice.choose(AsrBackend.SHERPA_ZIPFORMER, a31, both, 2).backend,
        )
        assertEquals(
            AsrBackend.SHERPA_ZIPFORMER,
            AsrEngineChoice.choose(AsrBackend.VOXNEXUS_MNN, a31, zipOnly, 2).backend,
        )
    }

    @Test
    fun threadsFollowTheBigCores() {
        // the owner's choice: 2 threads on A31-class phones, more with more big cores
        assertEquals(2, AsrEngineChoice.voxThreads(a31))
        assertEquals(4, AsrEngineChoice.voxThreads(flagship))
        assertEquals(2, AsrEngineChoice.voxThreads(DeviceProfile(1, 4, 2_000)))
        assertEquals(1, AsrEngineChoice.sherpaThreads(a31))
        assertEquals(2, AsrEngineChoice.sherpaThreads(flagship))
        assertTrue(AsrEngineChoice.benchmarkCandidates(AsrBackend.VOXNEXUS_MNN, a31).isEmpty())
        assertEquals(listOf(2, 4), AsrEngineChoice.benchmarkCandidates(AsrBackend.VOXNEXUS_MNN, flagship))
    }

    @Test
    fun translatorMovesToLittleCoresOnlyWhenTheRecognizerNeedsBothBigCores() {
        assertTrue(AsrEngineChoice.translatorOnLittleCores(AsrBackend.TINYASR, a31))
        assertTrue(AsrEngineChoice.translatorOnLittleCores(AsrBackend.VOXNEXUS_MNN, a31))
        assertFalse(AsrEngineChoice.translatorOnLittleCores(AsrBackend.SHERPA_ZIPFORMER, a31))
        assertFalse(AsrEngineChoice.translatorOnLittleCores(AsrBackend.VOXNEXUS_MNN, flagship))
    }

    // ---- transducer helpers ----

    @Test
    fun mnnResultsAreParsed() {
        val (tokens, times) = VoxNexusMnn.parseResult("\u2581Hello\n,\n\u2581world\t0.12 0.30 0.56")
        assertArrayEquals(arrayOf("\u2581Hello", ",", "\u2581world"), tokens)
        assertArrayEquals(floatArrayOf(0.12f, 0.30f, 0.56f), times, 1e-6f)
        val (none, noTimes) = VoxNexusMnn.parseResult("\t")
        assertEquals(0, none.size)
        assertEquals(0, noTimes.size)
        assertEquals(0, VoxNexusMnn.parseResult("").first.size)
    }

    @Test
    fun lowercaseWordsGetACapitalI() {
        assertEquals("I", SherpaAsrEngine.simpleCase("i"))
        assertEquals("I'm", SherpaAsrEngine.simpleCase("i'm"))
        assertEquals("it", SherpaAsrEngine.simpleCase("it"))
    }

    // ---- VoxNexus model files ----

    @Test
    fun voxNexusComesFromTheProjectReleaseOrHuggingFaceWithAToken() {
        // round 7 decision: VoxNexus is the default recognizer and a required download, from the
        // project's GitHub release (copied there by CI with LICENSE and NOTICE)
        assertTrue(ModelCatalog.VOXNEXUS_FILES.all { it in ModelCatalog.ALL })
        assertTrue(ModelCatalog.VOXNEXUS_FILES.all { it.url.startsWith(ModelCatalog.VOXNEXUS_RELEASE + "/") })
        assertTrue(ModelCatalog.VOXNEXUS_FILES.any { it.fileName.endsWith("/LICENSE") })
        assertTrue(ModelCatalog.VOXNEXUS_FILES.any { it.fileName.endsWith("/NOTICE") })
        // Marian and the Zipformer are no longer downloaded
        assertTrue(ModelCatalog.ALL.none { it in ModelCatalog.MARIAN_FILES || it in ModelCatalog.SHERPA_FILES })
        val dir = Files.createTempDirectory("vox").toFile()
        try {
            val manager = ModelManager(dir)
            val encoder = ModelCatalog.VOXNEXUS_FILES.first()
            assertEquals(encoder.url, manager.urlFor(encoder))
            manager.huggingFaceToken = "hf_test"
            assertTrue(manager.urlFor(encoder).startsWith(ModelCatalog.VOXNEXUS_REPO + "/resolve/"))
            // files without a Hugging Face URL keep their own
            assertEquals(ModelCatalog.ASR.url, manager.urlFor(ModelCatalog.ASR))
            manager.mirrorBaseUrl = "https://mirror.example/m"
            assertEquals("https://mirror.example/m/${encoder.fileName}", manager.urlFor(encoder))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun voxNexusIsNotDownloadedWithoutPinnedHashes() {
        if (ModelCatalog.VOXNEXUS_PINNED) return
        val dir = Files.createTempDirectory("vox").toFile()
        try {
            val manager = ModelManager(dir)
            val e = runCatching { manager.downloadVoxNexus({ _, _ -> }) }.exceptionOrNull()
            assertTrue(e is ModelManager.IntegrityException)
            assertFalse(File(manager.modelsDir, ModelCatalog.VOXNEXUS_DIR).exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
