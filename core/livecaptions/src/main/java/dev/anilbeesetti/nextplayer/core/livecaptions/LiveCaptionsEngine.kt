package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.CaptionsAudioSink
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.PcmRingBuffer
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.StreamingResampler.Companion.TARGET_SAMPLE_RATE
import dev.anilbeesetti.nextplayer.core.livecaptions.lid.LanguageGate
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment
import dev.anilbeesetti.nextplayer.core.livecaptions.text.PersianText
import dev.anilbeesetti.nextplayer.core.livecaptions.text.SentenceStabilizer
import dev.anilbeesetti.nextplayer.core.livecaptions.text.WordDeduplicator
import dev.anilbeesetti.nextplayer.core.livecaptions.text.joinToCaptionText
import java.io.Closeable
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The live captions pipeline:
 *
 *   player audio (tap, 16 kHz mono) → ring buffer → [recognition thread] tinyasr streaming session
 *   (built-in Silero VAD + end-of-turn) → word timestamps on the media clock → sentence
 *   stabilizer → tinylid language gate → [translation thread] Marian en→fa for English sentences
 *   → [SubtitleManager] → overlay.
 *
 * Two threads in total (plus tinyasr's own helper threads): recognition and translation. Both are
 * bounded: the ring buffer overwrites audio the recognizer could not keep up with, and the
 * translation queue drops the oldest sentence when it is full.
 *
 * Playback state comes only from the audio stream: paused playback delivers no audio (nothing is
 * processed), a seek or new item starts a new stream at a known media position (the old session is
 * dropped and its pending results are rejected by generation), and the stream end flushes the last
 * sentence.
 */
class LiveCaptionsEngine(
    private val factory: EngineFactory,
    val subtitles: SubtitleManager,
    private val config: LiveCaptionsConfig = LiveCaptionsConfig(),
    private val onStatus: (LiveCaptionsStatus) -> Unit = {},
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : CaptionsAudioSink, Closeable {

    private val ring = PcmRingBuffer(config.ringSeconds * TARGET_SAMPLE_RATE)
    private val epoch = AtomicInteger(0)
    private val endedEpoch = AtomicInteger(-1)

    @Volatile private var streamStartMs: Long = 0

    @Volatile private var running = false

    @Volatile private var ready = false
    private val nextId = AtomicLong(1)

    private var asrThread: Thread? = null
    private var translationThread: Thread? = null
    private val translationQueue = LinkedBlockingDeque<SubtitleSegment>()

    // ---- audio thread side (CaptionsAudioSink) ----

    override val isCapturing: Boolean get() = running

    override fun onStreamStart(positionUs: Long) {
        // C.TIME_UNSET is Long.MIN_VALUE + 1: unknown start, assume 0
        streamStartMs = if (positionUs < 0) 0 else positionUs / 1000
        hasStream = true
        ring.clear()
        subtitles.newGeneration()
        epoch.incrementAndGet()
        ring.wakeUp()
    }

    @Volatile private var hasStream = false

    override fun onPcm(samples: FloatArray, count: Int, positionUs: Long) {
        if (!running) return
        // Started mid-stream (captions turned on during playback) or a jump the sink did not
        // flush for: begin a new stream at the reported position.
        if (!hasStream || kotlin.math.abs(positionUs / 1000 - newestAudioMs()) > RESYNC_THRESHOLD_MS) {
            onStreamStart(positionUs)
        }
        ring.write(samples, 0, count)
    }

    override fun onStreamEnd() {
        endedEpoch.set(epoch.get())
        ring.wakeUp()
    }

    /** True once the recognizer has processed everything up to the end of the current item. */
    @Volatile
    var isDrained: Boolean = false
        private set

    /** Media position of the newest audio received; "now" for the pipeline. */
    fun newestAudioMs(): Long = streamStartMs + ring.writeIndex * 1000 / TARGET_SAMPLE_RATE

    // ---- lifecycle ----

    @Synchronized
    fun start() {
        if (running) return
        running = true
        asrThread = Thread(::recognitionLoop, "LiveCaptions-ASR").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
        translationThread = Thread(::translationLoop, "LiveCaptions-MT").apply {
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    @Synchronized
    override fun close() {
        if (!running) return
        running = false
        ring.wakeUp()
        translationThread?.interrupt()
        asrThread?.join(5_000)
        translationThread?.join(5_000)
        asrThread = null
        translationThread = null
        translationQueue.clear()
    }

    /** Forget captions and language state (new media item). */
    fun resetForNewItem() {
        subtitles.clear()
        resetLanguage = true
    }

    @Volatile private var resetLanguage = false

    // ---- recognition thread ----

    private val gate = LanguageGate()
    private val stabilizer = SentenceStabilizer()
    private val committedTail = ArrayList<CaptionWord>()
    private var partialWords: List<CaptionWord> = emptyList()
    private var session: RecognizerSession? = null
    private var sessionLanguages: String? = null
    private var sessionOriginIndex = 0L
    private var sessionAsrLanguage: String? = null

    private fun recognitionLoop() {
        val recognizer = try {
            onStatus(LiveCaptionsStatus.Loading)
            factory.createRecognizer().also { it.prepareCurrentThread() }
        } catch (t: Throwable) {
            log("recognizer load failed", t)
            onStatus(LiveCaptionsStatus.Error(LiveCaptionsStatus.Reason.MODEL_LOAD_FAILED, t.message))
            running = false
            return
        }
        val lid = try {
            factory.createLanguageIdentifier()
        } catch (t: Throwable) {
            log("language identification unavailable", t)
            null
        }
        ready = true
        onStatus(LiveCaptionsStatus.Listening)

        val chunkSamples = (recognizer.chunkMs.coerceIn(100, 1_000) * TARGET_SAMPLE_RATE / 1000)
        val buffer = FloatArray(maxOf(chunkSamples, (config.overlapMs * TARGET_SAMPLE_RATE / 1000).toInt()))
        var seenEpoch = -1
        var readIndex = 0L
        try {
            while (running) {
                val e = epoch.get()
                if (e != seenEpoch) {
                    closeSession(finish = false)
                    stabilizer.reset()
                    committedTail.clear()
                    partialWords = emptyList()
                    if (resetLanguage) {
                        gate.reset()
                        resetLanguage = false
                    }
                    seenEpoch = e
                    readIndex = 0
                    reRecognizeFrom = -1
                    dualUntilConfirmed = false
                    isDrained = false
                    voicedSinceWordsMs = 0
                    voicedStartIndex = -1
                }
                val ended = endedEpoch.get() == e
                if (ended && ring.writeIndex <= readIndex) {
                    // end of the media item: finish the session to get its last words
                    if (session != null) {
                        closeSession(finish = true, lid = lid)
                        flushSentence(lid)
                    }
                    isDrained = true
                    ring.awaitData(readIndex, 200)
                    continue
                }
                if (!ended && !ring.awaitData(readIndex + chunkSamples - 1, 100)) {
                    // paused or starved: nothing to do; a partial stays as it is
                    continue
                }
                val r = ring.read(readIndex, buffer, chunkSamples)
                if (epoch.get() != e) continue // a seek happened while reading
                if (r.count == 0) continue
                if (r.startIndex > readIndex && session != null) {
                    // we fell behind and audio was overwritten: the session cannot continue across a gap
                    log("recognizer behind real time, skipped ${(r.startIndex - readIndex) / 16} ms", null)
                    closeSession(finish = true, lid = lid)
                    flushSentence(lid)
                }
                if (session == null) openSession(recognizer, r.startIndex)
                handle(session!!.push(buffer, 0, r.count), lid)
                readIndex = r.startIndex + r.count
                checkUnrecognizedSpeech(buffer, r.count, readIndex, lid)
                maybeSwitchLanguage(recognizer, readIndex, buffer, lid)
            }
        } catch (t: Throwable) {
            log("recognition failed", t)
            onStatus(LiveCaptionsStatus.Error(LiveCaptionsStatus.Reason.MODEL_LOAD_FAILED, t.message))
        } finally {
            closeSession(finish = false)
            (lid as? Closeable)?.close()
            recognizer.close()
            ready = false
        }
    }

    /**
     * One language while the gate is sure (cheapest); both while undecided, or after language ID
     * disagreed with the session's language until the gate confirms a decision again.
     */
    private fun desiredLanguages(): String = when {
        dualUntilConfirmed -> "en,fa"
        gate.current == CaptionLanguage.ENGLISH -> "en"
        gate.current == CaptionLanguage.PERSIAN -> "fa"
        else -> "en,fa"
    }

    /** Language ID disagreed with a single-language session: recognize in both languages. */
    private var dualUntilConfirmed = false

    /** Ring index of a sentence to recognize again after a language switch, or -1. */
    private var reRecognizeFrom = -1L

    private fun openSession(recognizer: SpeechRecognizer, originIndex: Long) {
        sessionLanguages = desiredLanguages()
        session = recognizer.newSession(sessionLanguages, sessionLanguages?.substringBefore(','))
        sessionOriginIndex = originIndex
        sessionAsrLanguage = null
    }

    private fun closeSession(finish: Boolean, lid: LanguageIdentifier? = null) {
        val s = session ?: return
        if (finish) runCatching { handle(s.finish(), lid) }.onFailure { log("finish failed", it) }
        s.close()
        session = null
        partialWords = emptyList()
    }

    /**
     * Restarts the session in the newly decided language at a sentence boundary, priming it with
     * [LiveCaptionsConfig.overlapMs] of earlier audio; words seen twice are removed by
     * [WordDeduplicator].
     */
    private fun maybeSwitchLanguage(recognizer: SpeechRecognizer, readIndex: Long, buffer: FloatArray, lid: LanguageIdentifier?) {
        if (session == null || sessionLanguages == desiredLanguages()) return
        if (stabilizer.pendingWords.isNotEmpty() || partialWords.isNotEmpty()) return
        closeSession(finish = true, lid = lid)
        flushSentence(lid)
        val overlap = config.overlapMs * TARGET_SAMPLE_RATE / 1000
        var from = maxOf(0, readIndex - overlap)
        if (reRecognizeFrom in 0 until from) {
            // the last sentence was recognized in the wrong language: run it again (its new
            // segment replaces the old one in SubtitleManager); forget its words for de-duplication
            from = maxOf(reRecognizeFrom, readIndex - MAX_RERECOGNIZE_MS * TARGET_SAMPLE_RATE / 1000)
            val fromMs = streamStartMs + from * 1000 / TARGET_SAMPLE_RATE
            committedTail.removeAll { it.endMs > fromMs }
        }
        reRecognizeFrom = -1
        openSession(recognizer, from)
        var index = from
        while (index < readIndex) {
            val r = ring.read(index, buffer, minOf(buffer.size.toLong(), readIndex - index).toInt())
            if (r.count == 0) break
            if (r.startIndex != index && index == from) sessionOriginIndex = r.startIndex
            handle(session!!.push(buffer, 0, r.count), lid)
            index = r.startIndex + r.count
        }
    }

    private fun toCaptionWord(w: AsrWord): CaptionWord {
        val origin = streamStartMs + sessionOriginIndex * 1000 / TARGET_SAMPLE_RATE
        return CaptionWord(
            text = w.text,
            startMs = origin + (w.start * 1000).toLong(),
            endMs = origin + (w.end * 1000).toLong(),
            join = w.join,
        )
    }

    private fun handle(events: List<AsrEvent>, lid: LanguageIdentifier?) {
        for (event in events) {
            when (event) {
                is AsrEvent.Commit -> {
                    val words = WordDeduplicator.dedupe(committedTail, event.words.map(::toCaptionWord))
                    if (words.isEmpty()) continue
                    committedTail += words
                    if (committedTail.size > 16) committedTail.subList(0, committedTail.size - 16).clear()
                    partialWords = partialWords.filter { it.startMs >= words.last().endMs }
                    stabilizer.onCommitted(words).forEach { finalizeSentence(it, lid) }
                }
                is AsrEvent.Replace -> Unit // only with the paragraph model, which is not used
                is AsrEvent.Partial -> {
                    val tail = committedTail.lastOrNull()?.endMs ?: Long.MIN_VALUE
                    partialWords = WordDeduplicator.dedupe(
                        committedTail,
                        event.words.map(::toCaptionWord).filter { it.endMs > tail - 50 },
                    )
                }
                is AsrEvent.Language -> sessionAsrLanguage = event.lang
                is AsrEvent.EndOfTurn -> if (event.p > 0.5) flushSentence(lid)
            }
        }
        publishDraft()
    }

    private fun flushSentence(lid: LanguageIdentifier?) {
        stabilizer.flush()?.let { finalizeSentence(it, lid) }
        publishDraft()
    }

    private fun publishDraft() {
        val words = stabilizer.pendingWords + partialWords
        if (words.isEmpty()) {
            subtitles.setDraft(null)
            return
        }
        val text = words.joinToCaptionText()
        subtitles.setDraft(
            SubtitleSegment(
                id = DRAFT_ID,
                originalText = text,
                translatedText = null,
                startTimeMs = words.first().startMs,
                endTimeMs = words.last().endMs,
                language = languageOf(text),
                confidence = gate.confidence,
                status = SegmentStatus.PARTIAL,
                words = words,
                isFinal = false,
                availableAtMs = newestAudioMs(),
                generation = subtitles.generation,
            ),
        )
    }

    private fun finalizeSentence(words: List<CaptionWord>, lid: LanguageIdentifier?) {
        if (words.isEmpty()) return
        val window = identifyLanguage(words, lid)
        val text = words.joinToCaptionText()
        var language = languageOf(text)
        val single = sessionLanguages?.contains(',') == false
        if (window != null && single && window.second >= DISAGREE_THRESHOLD &&
            window.first != CaptionLanguage.UNKNOWN && window.first.code != sessionLanguages
        ) {
            // Spoken in the other language than the session recognizes: its text is unreliable.
            // Show it untranslated for now and recognize it again in both languages.
            dualUntilConfirmed = true
            reRecognizeFrom = (words.first().startMs - streamStartMs) * TARGET_SAMPLE_RATE / 1000
            language = CaptionLanguage.UNKNOWN
        } else if (dualUntilConfirmed && window != null && window.first == gate.current && window.second >= DISAGREE_THRESHOLD) {
            dualUntilConfirmed = false
        }
        val segment = SubtitleSegment(
            id = nextId.getAndIncrement(),
            originalText = text,
            translatedText = null,
            startTimeMs = words.first().startMs,
            endTimeMs = words.last().endMs,
            language = language,
            confidence = gate.confidence,
            status = if (language == CaptionLanguage.ENGLISH) SegmentStatus.TRANSLATING else SegmentStatus.DONE,
            words = words,
            isFinal = true,
            availableAtMs = newestAudioMs(),
            generation = subtitles.generation,
        )
        if (subtitles.upsert(segment) && language == CaptionLanguage.ENGLISH) enqueueTranslation(segment)
    }

    /**
     * Persian script is never translated (the recognizer wrote it in Persian); otherwise the
     * language gate decides between English (translated) and an unknown language (shown as is).
     */
    private fun languageOf(text: String): CaptionLanguage = when {
        PersianText.isMostlyPersian(text) -> CaptionLanguage.PERSIAN
        gate.current == CaptionLanguage.UNKNOWN -> CaptionLanguage.UNKNOWN
        gate.current == null && sessionAsrLanguage != null -> CaptionLanguage.fromCode(sessionAsrLanguage)
        else -> CaptionLanguage.ENGLISH
    }

    private var lidBuffer = FloatArray(0)

    /** Runs language ID on the sentence's audio; returns its (language, probability). */
    private fun identifyLanguage(words: List<CaptionWord>, lid: LanguageIdentifier?): Pair<CaptionLanguage, Float>? {
        lid ?: return null
        val startMs = words.first().startMs
        val endMs = minOf(words.last().endMs, startMs + config.lidWindowMs)
        val speechMs = endMs - startMs
        if (speechMs < 1_000) return null
        val from = (startMs - streamStartMs) * TARGET_SAMPLE_RATE / 1000
        val n = (speechMs * TARGET_SAMPLE_RATE / 1000).toInt()
        if (lidBuffer.size < n) lidBuffer = FloatArray(n)
        val r = ring.read(from, lidBuffer, n)
        if (r.startIndex != from || r.count < n / 2) return null // audio no longer in the ring
        val probabilities = runCatching { lid.predict(lidBuffer, 0, r.count) }
            .onFailure { log("language identification failed", it) }
            .getOrNull() ?: return null
        val speech = r.count * 1000L / TARGET_SAMPLE_RATE
        gate.onWindow(probabilities, speech)
        return if (speech >= 1_500) LanguageGate.classify(probabilities) else null
    }

    // Speech the session turns into no words at all (e.g. English audio in a Persian-only
    // session) never reaches the sentence-level language check, so loud audio without words is
    // checked by language ID on its own.
    private var noiseFloor = 0.003f
    private var voicedSinceWordsMs = 0L
    private var voicedStartIndex = -1L
    private var lastWordActivityIndex = 0L

    private fun checkUnrecognizedSpeech(buffer: FloatArray, count: Int, endIndex: Long, lid: LanguageIdentifier?) {
        if (lid == null || sessionLanguages?.contains(',') != false) return
        var sum = 0.0
        for (i in 0 until count) sum += buffer[i] * buffer[i]
        val rms = kotlin.math.sqrt(sum / count.coerceAtLeast(1)).toFloat()
        noiseFloor = if (rms < noiseFloor) 0.9f * noiseFloor + 0.1f * rms else 0.999f * noiseFloor + 0.001f * rms
        val voiced = rms > maxOf(0.01f, noiseFloor * 3)
        if (stabilizer.pendingWords.isNotEmpty() || partialWords.isNotEmpty()) {
            voicedSinceWordsMs = 0
            voicedStartIndex = -1
            lastWordActivityIndex = endIndex
            return
        }
        if (!voiced) return
        if (voicedStartIndex < 0) voicedStartIndex = endIndex - count
        voicedSinceWordsMs += count * 1000L / TARGET_SAMPLE_RATE
        if (voicedSinceWordsMs < UNRECOGNIZED_SPEECH_MS) return
        val from = maxOf(voicedStartIndex, endIndex - config.lidWindowMs * TARGET_SAMPLE_RATE / 1000)
        val n = (endIndex - from).toInt()
        if (lidBuffer.size < n) lidBuffer = FloatArray(n)
        val r = ring.read(from, lidBuffer, n)
        voicedSinceWordsMs = 0
        voicedStartIndex = -1
        val probabilities = runCatching { lid.predict(lidBuffer, 0, r.count) }.getOrNull() ?: return
        val (language, p) = LanguageGate.classify(probabilities)
        if (language != CaptionLanguage.UNKNOWN && language.code != sessionLanguages && p >= DISAGREE_THRESHOLD) {
            log("speech without words looks like ${language.code} (p=$p): recognizing in both languages", null)
            gate.onWindow(probabilities, r.count * 1000L / TARGET_SAMPLE_RATE)
            dualUntilConfirmed = true
            reRecognizeFrom = r.startIndex
        }
    }

    // ---- translation thread ----

    private fun enqueueTranslation(segment: SubtitleSegment) {
        while (translationQueue.size >= config.translationQueueCapacity) {
            val dropped = translationQueue.pollFirst() ?: break
            subtitles.upsert(dropped.copy(status = SegmentStatus.TRANSLATION_SKIPPED))
        }
        translationQueue.offerLast(segment)
    }

    private fun translationLoop() {
        val translator = try {
            factory.createTranslator()
        } catch (t: Throwable) {
            log("translator load failed", t)
            null
        }
        try {
            while (running) {
                val segment = try {
                    translationQueue.pollFirst(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue
                if (segment.generation != subtitles.generation) continue // seeked away
                if (translator == null || newestAudioMs() - segment.endTimeMs > config.translationStaleMs) {
                    subtitles.upsert(segment.copy(status = SegmentStatus.TRANSLATION_SKIPPED))
                    continue
                }
                val translated = try {
                    PersianText.normalize(translator.translate(segment.originalText))
                } catch (t: Throwable) {
                    log("translation failed", t)
                    null
                }
                subtitles.upsert(
                    segment.copy(
                        translatedText = translated,
                        status = if (translated.isNullOrBlank()) SegmentStatus.TRANSLATION_SKIPPED else SegmentStatus.DONE,
                        availableAtMs = newestAudioMs(),
                    ),
                )
            }
        } finally {
            (translator as? Closeable)?.close()
        }
    }

    companion object {
        const val DRAFT_ID = 0L
        private const val RESYNC_THRESHOLD_MS = 300L
        private const val DISAGREE_THRESHOLD = 0.6f
        private const val MAX_RERECOGNIZE_MS = 12_000L
        private const val UNRECOGNIZED_SPEECH_MS = 2_500L
    }
}
