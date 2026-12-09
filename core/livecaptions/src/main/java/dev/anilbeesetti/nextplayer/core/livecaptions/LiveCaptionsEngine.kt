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
import dev.anilbeesetti.nextplayer.core.livecaptions.text.OverlapDeduplicator
import dev.anilbeesetti.nextplayer.core.livecaptions.text.PersianText
import dev.anilbeesetti.nextplayer.core.livecaptions.text.SentenceStabilizer
import dev.anilbeesetti.nextplayer.core.livecaptions.text.joinToCaptionText
import java.io.Closeable
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt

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
 * dropped and every result computed from the old stream is discarded: see [isCurrentStream]), and
 * the stream end flushes the last sentence.
 */
class LiveCaptionsEngine(
    private val factory: EngineFactory,
    val subtitles: SubtitleManager,
    private val config: LiveCaptionsConfig = LiveCaptionsConfig(),
    private val onStatus: (LiveCaptionsStatus) -> Unit = {},
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : CaptionsAudioSink,
    Closeable {

    private val ring = PcmRingBuffer(config.ringSeconds * TARGET_SAMPLE_RATE)
    private val epoch = AtomicInteger(0)
    private val endedEpoch = AtomicInteger(-1)

    @Volatile private var streamStartMs: Long = 0

    @Volatile private var running = false

    @Volatile private var ready = false

    /** The models are loaded and recognition runs. */
    val isReady: Boolean get() = ready
    private val nextId = AtomicLong(1)

    private var asrThread: Thread? = null
    private var translationThread: Thread? = null
    private val translationQueue = LinkedBlockingDeque<SubtitleSegment>()

    // ---- audio thread side (CaptionsAudioSink) ----

    override val isCapturing: Boolean get() = running

    /**
     * Order matters for the recognition thread, which reads in the opposite order: the stream
     * start before the epoch (its snapshot of the start belongs to the epoch it saw), the epoch
     * before clearing the ring (a read of the cleared ring is caught by its clear count), and the
     * generation last (a result stamped with the new generation always sees the new epoch).
     */
    override fun onStreamStart(positionUs: Long) {
        hasStream = true
        // C.TIME_UNSET is Long.MIN_VALUE + 1: unknown start, assume 0
        streamStartMs = if (positionUs < 0) 0 else positionUs / 1000
        epoch.incrementAndGet()
        ring.clear()
        subtitles.newGeneration()
        ring.wakeUp()
    }

    @Volatile private var hasStream = false

    override fun onPcm(samples: FloatArray, count: Int, positionUs: Long) {
        if (!running) return
        // Started mid-stream (captions turned on during playback) or a jump the sink did not
        // flush for: begin a new stream at the reported position.
        if (!hasStream || abs(positionUs / 1000 - newestAudioMs()) > RESYNC_THRESHOLD_MS) {
            onStreamStart(positionUs)
        }
        ring.write(
            samples,
            0,
            count,
        )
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

    /** Set by [close]; a closed engine never starts again (its models may be gone already). */
    private var closed = false

    @Synchronized
    fun start() {
        if (running || closed) return
        running = true
        asrThread = Thread(
            ::recognitionLoop,
            "LiveCaptions-ASR",
        ).apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
        translationThread = Thread(
            ::translationLoop,
            "LiveCaptions-MT",
        ).apply {
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    /**
     * Stops both threads and returns only once they ended and released their models (also when
     * recognition already stopped on an error, or the translator is still loading), so a new
     * engine never holds a second copy of the models.
     */
    @Synchronized
    override fun close() {
        closed = true
        running = false
        ring.wakeUp()
        // wake both threads from any wait; a native call in progress finishes first (it cannot be
        // interrupted) and the joins below wait for it, so the models are always released here
        asrThread?.interrupt()
        translationThread?.interrupt()
        joinUninterruptibly(asrThread)
        joinUninterruptibly(translationThread)
        asrThread = null
        translationThread = null
        translationQueue.clear()
    }

    private fun joinUninterruptibly(thread: Thread?) {
        thread ?: return
        var interrupted = false
        while (thread.isAlive) {
            try {
                thread.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    /** Forget captions and language state (new media item). */
    fun resetForNewItem() {
        subtitles.clear()
        languageResetRequest.incrementAndGet()
    }

    /**
     * Counts language resets requested by [resetForNewItem]; the recognition thread applies each
     * one as soon as it sees it, whatever stream it is on, so a late request never lingers.
     */
    private val languageResetRequest = AtomicInteger(0)
    private var languageResetApplied = 0

    // ---- recognition thread ----

    private val gate = LanguageGate()
    private val stabilizer = SentenceStabilizer()
    private val deduplicator = OverlapDeduplicator()
    private val committedTail = ArrayList<CaptionWord>()
    private var partialWords: List<CaptionWord> = emptyList()
    private var session: RecognizerSession? = null
    private var sessionLanguages: String? = null
    private var sessionOriginIndex = 0L
    private var sessionAsrLanguage: String? = null

    /** The stream the recognition thread works on: its epoch, ring clear count and start. */
    private var workEpoch = -1
    private var workClear = -1
    private var epochStartMs = 0L

    /** Whether results computed now still belong to the stream the recognition thread works on. */
    private fun isCurrentStream(): Boolean =
        epoch.get() == workEpoch && ring.clearCount == workClear

    /** Recognition paused because the speech is in an unsupported language. */
    private var pausedUnsupported = false
    private var unknownAudioMs = 0L
    private var pausedAudioMs = 0L

    private fun recognitionLoop() {
        val recognizer = try {
            onStatus(LiveCaptionsStatus.Loading)
            factory.createRecognizer().also { it.prepareCurrentThread() }
        } catch (t: Throwable) {
            log(
                "recognizer load failed",
                t,
            )
            onStatus(
                LiveCaptionsStatus.Error(
                    LiveCaptionsStatus.Reason.MODEL_LOAD_FAILED,
                    t.message,
                ),
            )
            running = false
            return
        }
        val lid = try {
            factory.createLanguageIdentifier()
        } catch (t: Throwable) {
            log(
                "language identification unavailable",
                t,
            )
            null
        }
        ready = true
        onStatus(LiveCaptionsStatus.Listening)

        val chunkSamples = recognizer.chunkMs.coerceIn(
            100,
            1_000,
        ) * TARGET_SAMPLE_RATE / 1000
        val overlapSamples = config.overlapMs * TARGET_SAMPLE_RATE / 1000
        val buffer = FloatArray(
            maxOf(
                chunkSamples,
                overlapSamples.toInt(),
            ),
        )
        var readIndex = 0L
        var skipStartBacklog = true
        try {
            while (running) {
                applyLanguageReset()
                if (epoch.get() != workEpoch || ring.clearCount != workClear) {
                    // epoch first: see onStreamStart
                    workEpoch = epoch.get()
                    workClear = ring.clearCount
                    epochStartMs = streamStartMs
                    startStream()
                    readIndex = 0
                    if (skipStartBacklog) {
                        // audio that arrived while the models loaded: start near "now"
                        val backlog = ring.writeIndex
                        if (backlog * 1000 / TARGET_SAMPLE_RATE > config.maxStartBacklogMs) {
                            readIndex = backlog - overlapSamples
                        }
                    }
                }
                skipStartBacklog = false
                val e = workEpoch
                val ended = endedEpoch.get() == e
                if (ended && ring.writeIndex <= readIndex) {
                    // end of the media item: finish the session to get its last words
                    if (session != null) {
                        closeSession(
                            finish = true,
                            lid = lid,
                        )
                        flushSentence(lid)
                    }
                    isDrained = true
                    ring.awaitData(
                        readIndex,
                        200,
                    )
                    continue
                }
                if (!ended && !ring.awaitData(
                        readIndex + chunkSamples - 1,
                        100,
                    )
                ) {
                    // paused or starved: nothing to do; a partial stays as it is
                    continue
                }
                if (pausedUnsupported) {
                    readIndex = whilePaused(
                        readIndex,
                        lid,
                    )
                    continue
                }
                val r = ring.read(
                    readIndex,
                    buffer,
                    chunkSamples,
                )
                if (r.clearCount != workClear || !isCurrentStream()) continue // seek while reading
                if (r.count == 0) continue
                if (r.startIndex > readIndex && session != null) {
                    // fell behind and audio was overwritten: the session cannot continue across a gap
                    log(
                        "recognizer behind real time, skipped ${(r.startIndex - readIndex) / 16} ms",
                        null,
                    )
                    closeSession(
                        finish = true,
                        lid = lid,
                    )
                    flushSentence(lid)
                }
                if (session == null) {
                    openSession(
                        recognizer,
                        r.startIndex,
                    )
                }
                if (!pushChecked(
                        buffer,
                        r.count,
                        lid,
                    )
                ) {
                    continue
                }
                readIndex = r.startIndex + r.count
                trackUnsupportedLanguage(r.count)
                if (pausedUnsupported) continue
                checkUnrecognizedSpeech(
                    buffer,
                    r.count,
                    readIndex,
                    lid,
                )
                maybeSwitchLanguage(
                    recognizer,
                    readIndex,
                    buffer,
                    lid,
                )
            }
        } catch (_: InterruptedException) {
            // close(): stopping, not an error
        } catch (t: Throwable) {
            if (!running) return // failed while being closed: nobody needs the error
            log(
                "recognition failed",
                t,
            )
            onStatus(
                LiveCaptionsStatus.Error(
                    LiveCaptionsStatus.Reason.RUNTIME_FAILED,
                    t.message,
                ),
            )
        } finally {
            // the engine cannot capture anymore: stop feeding it and let the translator end too
            running = false
            ready = false
            closeSession(finish = false)
            (lid as? Closeable)?.close()
            recognizer.close()
        }
    }

    /** A new stream (seek, new item): drop everything that belonged to the old one. */
    private fun startStream() {
        closeSession(finish = false)
        stabilizer.reset()
        deduplicator.reset()
        committedTail.clear()
        partialWords = emptyList()
        reRecognizeFrom = -1
        dualUntilConfirmed = false
        isDrained = false
        voicedSinceWordsMs = 0
        voicedStartIndex = -1
        pausedAudioMs = 0
    }

    private fun applyLanguageReset() {
        val requested = languageResetRequest.get()
        if (requested == languageResetApplied) return
        languageResetApplied = requested
        gate.reset()
        dualUntilConfirmed = false
        unknownAudioMs = 0
        if (pausedUnsupported) {
            pausedUnsupported = false
            onStatus(LiveCaptionsStatus.Listening)
        }
    }

    /**
     * Pushes audio and handles its events, unless a seek made them stale meanwhile (a push can
     * take long): then they are dropped and false is returned.
     */
    private fun pushChecked(buffer: FloatArray, count: Int, lid: LanguageIdentifier?): Boolean {
        val events = session!!.push(
            buffer,
            0,
            count,
        )
        if (!isCurrentStream()) return false
        handle(
            events,
            lid,
        )
        return true
    }

    /**
     * Counts how long the language gate has judged the speech unsupported; past
     * [LiveCaptionsConfig.unsupportedPauseMs] recognition pauses (it would only produce garbage
     * and cost CPU), and the language is checked again periodically by [whilePaused].
     */
    private fun trackUnsupportedLanguage(count: Int) {
        if (gate.current != CaptionLanguage.UNKNOWN) {
            unknownAudioMs = 0
            return
        }
        unknownAudioMs += count * 1000L / TARGET_SAMPLE_RATE
        if (unknownAudioMs < config.unsupportedPauseMs) return
        log(
            "speech is in an unsupported language: recognition paused",
            null,
        )
        pausedUnsupported = true
        pausedAudioMs = 0
        closeSession(finish = false)
        stabilizer.reset()
        deduplicator.reset()
        partialWords = emptyList()
        if (isCurrentStream()) subtitles.setDraft(null)
        onStatus(LiveCaptionsStatus.UnsupportedLanguage)
    }

    /**
     * Skips the audio while paused for an unsupported language and runs language ID on the
     * latest audio every [LiveCaptionsConfig.unsupportedRecheckMs]; English or Persian speech
     * resumes recognition, primed with [LiveCaptionsConfig.overlapMs] of audio. Returns the new
     * read index.
     */
    private fun whilePaused(readIndex: Long, lid: LanguageIdentifier?): Long {
        val newest = ring.writeIndex
        pausedAudioMs += (newest - readIndex).coerceAtLeast(0) * 1000 / TARGET_SAMPLE_RATE
        if (lid == null || pausedAudioMs < config.unsupportedRecheckMs) return newest
        pausedAudioMs = 0
        val window = config.lidWindowMs * TARGET_SAMPLE_RATE / 1000
        val from = (newest - window).coerceAtLeast(0)
        val n = (newest - from).toInt()
        if (lidBuffer.size < n) lidBuffer = FloatArray(n)
        val r = ring.read(
            from,
            lidBuffer,
            n,
        )
        if (r.clearCount != workClear || r.count < MIN_LID_SAMPLES) return newest
        val probabilities = runCatching {
            lid.predict(
                lidBuffer,
                0,
                r.count,
            )
        }
            .onFailure {
                log(
                    "language identification failed",
                    it,
                )
            }
            .getOrNull() ?: return newest
        if (!isCurrentStream()) return newest
        gate.onWindow(
            probabilities,
            r.count * 1000L / TARGET_SAMPLE_RATE,
        )
        val current = gate.current
        if (current == CaptionLanguage.ENGLISH || current == CaptionLanguage.PERSIAN) {
            log(
                "speech is ${current.code} again: recognition resumed",
                null,
            )
            pausedUnsupported = false
            unknownAudioMs = 0
            onStatus(LiveCaptionsStatus.Listening)
            return (newest - config.overlapMs * TARGET_SAMPLE_RATE / 1000).coerceAtLeast(0)
        }
        return newest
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
        session = recognizer.newSession(
            sessionLanguages,
            sessionLanguages?.substringBefore(','),
        )
        sessionOriginIndex = originIndex
        sessionAsrLanguage = null
    }

    private fun closeSession(finish: Boolean, lid: LanguageIdentifier? = null) {
        val s = session ?: return
        if (finish) {
            runCatching {
                val events = s.finish()
                if (isCurrentStream()) {
                    handle(
                        events,
                        lid,
                    )
                }
            }.onFailure {
                log(
                    "finish failed",
                    it,
                )
            }
        }
        runCatching { s.close() }.onFailure {
            log(
                "session close failed",
                it,
            )
        }
        session = null
        partialWords = emptyList()
    }

    /**
     * Restarts the session in the newly decided language at a sentence boundary, priming it with
     * [LiveCaptionsConfig.overlapMs] of earlier audio; words of the overlap seen twice are removed
     * by [OverlapDeduplicator].
     */
    private fun maybeSwitchLanguage(
        recognizer: SpeechRecognizer,
        readIndex: Long,
        buffer: FloatArray,
        lid: LanguageIdentifier?,
    ) {
        if (session == null || sessionLanguages == desiredLanguages()) return
        if (stabilizer.pendingWords.isNotEmpty() || partialWords.isNotEmpty()) return
        closeSession(
            finish = true,
            lid = lid,
        )
        flushSentence(lid)
        val overlap = config.overlapMs * TARGET_SAMPLE_RATE / 1000
        var from = maxOf(
            0,
            readIndex - overlap,
        )
        if (reRecognizeFrom in 0 until from) {
            // the last sentence was recognized in the wrong language: run it again (its new
            // segment replaces the old one in SubtitleManager); forget its words for de-duplication
            from = maxOf(
                reRecognizeFrom,
                readIndex - MAX_RERECOGNIZE_MS * TARGET_SAMPLE_RATE / 1000,
            )
            val fromMs = epochStartMs + from * 1000 / TARGET_SAMPLE_RATE
            committedTail.removeAll { it.endMs > fromMs }
        }
        reRecognizeFrom = -1
        openSession(
            recognizer,
            from,
        )
        deduplicator.arm(epochStartMs + readIndex * 1000 / TARGET_SAMPLE_RATE)
        var index = from
        while (index < readIndex) {
            val r = ring.read(
                index,
                buffer,
                minOf(
                    buffer.size.toLong(),
                    readIndex - index,
                ).toInt(),
            )
            if (r.count == 0 || r.clearCount != workClear) break
            if (r.startIndex != index && index == from) sessionOriginIndex = r.startIndex
            if (!pushChecked(
                    buffer,
                    r.count,
                    lid,
                )
            ) {
                break
            }
            index = r.startIndex + r.count
        }
    }

    private fun toCaptionWord(w: AsrWord): CaptionWord {
        val origin = epochStartMs + sessionOriginIndex * 1000 / TARGET_SAMPLE_RATE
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
                    val words = deduplicator.onCommit(
                        committedTail,
                        event.words.map(::toCaptionWord),
                    )
                    if (words.isEmpty()) continue
                    committedTail += words
                    if (committedTail.size > TAIL_WORDS) {
                        committedTail.subList(
                            0,
                            committedTail.size - TAIL_WORDS,
                        ).clear()
                    }
                    partialWords = partialWords.filter { it.startMs >= words.last().endMs }
                    stabilizer.onCommitted(words).forEach {
                        finalizeSentence(
                            it,
                            lid,
                        )
                    }
                }

                // only with the paragraph model, which is not used
                is AsrEvent.Replace -> Unit

                is AsrEvent.Partial -> {
                    val tail = committedTail.lastOrNull()?.endMs ?: Long.MIN_VALUE
                    partialWords = deduplicator.onPartial(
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
        stabilizer.flush()?.let {
            finalizeSentence(
                it,
                lid,
            )
        }
        publishDraft()
    }

    /** The generation to stamp results with, or null when a seek made them stale already. */
    private fun currentGenerationOrNull(): Int? {
        // generation first, then the stream: see onStreamStart
        val generation = subtitles.generation
        return if (isCurrentStream()) generation else null
    }

    private fun publishDraft() {
        val generation = currentGenerationOrNull() ?: return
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
                generation = generation,
            ),
        )
    }

    private fun finalizeSentence(words: List<CaptionWord>, lid: LanguageIdentifier?) {
        if (words.isEmpty()) return
        if (!isCurrentStream()) return // seeked away: this sentence belongs to the old stream
        val window = identifyLanguage(
            words,
            lid,
        )
        val text = words.joinToCaptionText()
        var language = languageOf(text)
        val single = sessionLanguages?.contains(',') == false
        if (window != null && single && window.second >= DISAGREE_THRESHOLD &&
            window.first != CaptionLanguage.UNKNOWN && window.first.code != sessionLanguages
        ) {
            // Spoken in the other language than the session recognizes: its text is unreliable.
            // Show it untranslated for now and recognize it again in both languages.
            dualUntilConfirmed = true
            reRecognizeFrom = (words.first().startMs - epochStartMs) * TARGET_SAMPLE_RATE / 1000
            language = CaptionLanguage.UNKNOWN
        } else if (dualUntilConfirmed && window != null && window.first == gate.current &&
            window.second >= DISAGREE_THRESHOLD
        ) {
            dualUntilConfirmed = false
        }
        val generation = currentGenerationOrNull() ?: return
        val segment = SubtitleSegment(
            id = nextId.getAndIncrement(),
            originalText = text,
            translatedText = null,
            startTimeMs = words.first().startMs,
            endTimeMs = words.last().endMs,
            language = language,
            confidence = gate.confidence,
            status = if (language ==
                CaptionLanguage.ENGLISH
            ) {
                SegmentStatus.TRANSLATING
            } else {
                SegmentStatus.DONE
            },
            words = words,
            isFinal = true,
            availableAtMs = newestAudioMs(),
            generation = generation,
        )
        if (subtitles.upsert(segment) &&
            language == CaptionLanguage.ENGLISH
        ) {
            enqueueTranslation(segment)
        }
    }

    /**
     * Persian script is never translated (the recognizer wrote it in Persian); otherwise the
     * language gate decides between English (translated) and an unknown language (shown as is).
     */
    private fun languageOf(text: String): CaptionLanguage = when {
        PersianText.isMostlyPersian(text) -> CaptionLanguage.PERSIAN

        gate.current == CaptionLanguage.UNKNOWN -> CaptionLanguage.UNKNOWN

        gate.current == null && sessionAsrLanguage != null -> CaptionLanguage.fromCode(
            sessionAsrLanguage,
        )

        else -> CaptionLanguage.ENGLISH
    }

    private var lidBuffer = FloatArray(0)

    /** Runs language ID on the sentence's audio; returns its (language, probability). */
    private fun identifyLanguage(
        words: List<CaptionWord>,
        lid: LanguageIdentifier?,
    ): Pair<CaptionLanguage, Float>? {
        lid ?: return null
        val startMs = words.first().startMs
        val endMs = minOf(
            words.last().endMs,
            startMs + config.lidWindowMs,
        )
        val speechMs = endMs - startMs
        if (speechMs < 1_000) return null
        val from = (startMs - epochStartMs) * TARGET_SAMPLE_RATE / 1000
        val n = (speechMs * TARGET_SAMPLE_RATE / 1000).toInt()
        if (lidBuffer.size < n) lidBuffer = FloatArray(n)
        val r = ring.read(
            from,
            lidBuffer,
            n,
        )
        // the ring was cleared by a seek (same indices, other audio) or the audio is gone
        if (r.clearCount != workClear || r.startIndex != from || r.count < n / 2) return null
        val probabilities = runCatching {
            lid.predict(
                lidBuffer,
                0,
                r.count,
            )
        }
            .onFailure {
                log(
                    "language identification failed",
                    it,
                )
            }
            .getOrNull() ?: return null
        if (!isCurrentStream()) return null
        val speech = r.count * 1000L / TARGET_SAMPLE_RATE
        gate.onWindow(
            probabilities,
            speech,
        )
        return if (speech >= 1_500) LanguageGate.classify(probabilities) else null
    }

    // Speech the session turns into no words at all (e.g. English audio in a Persian-only
    // session) never reaches the sentence-level language check, so loud audio without words is
    // checked by language ID on its own.
    private var noiseFloor = 0.003f
    private var voicedSinceWordsMs = 0L
    private var voicedStartIndex = -1L
    private var silentSinceVoiceMs = 0L

    private fun checkUnrecognizedSpeech(
        buffer: FloatArray,
        count: Int,
        endIndex: Long,
        lid: LanguageIdentifier?,
    ) {
        if (lid == null || sessionLanguages?.contains(',') != false) return
        var sum = 0.0
        for (i in 0 until count) sum += buffer[i] * buffer[i]
        val rms = sqrt(sum / count.coerceAtLeast(1)).toFloat()
        noiseFloor = if (rms < noiseFloor) {
            0.9f * noiseFloor + 0.1f * rms
        } else {
            0.999f * noiseFloor + 0.001f * rms
        }
        val voiced = rms > maxOf(
            0.01f,
            noiseFloor * 3,
        )
        if (stabilizer.pendingWords.isNotEmpty() || partialWords.isNotEmpty()) {
            voicedSinceWordsMs = 0
            voicedStartIndex = -1
            return
        }
        if (!voiced) {
            // a pause ends the stretch of voice: speech after it starts a new one
            silentSinceVoiceMs += count * 1000L / TARGET_SAMPLE_RATE
            if (silentSinceVoiceMs >= VOICE_GAP_MS) {
                voicedSinceWordsMs = 0
                voicedStartIndex = -1
            }
            return
        }
        silentSinceVoiceMs = 0
        if (voicedStartIndex < 0) voicedStartIndex = endIndex - count
        voicedSinceWordsMs += count * 1000L / TARGET_SAMPLE_RATE
        if (voicedSinceWordsMs < UNRECOGNIZED_SPEECH_MS) return
        val from = maxOf(
            voicedStartIndex,
            endIndex - config.lidWindowMs * TARGET_SAMPLE_RATE / 1000,
        )
        val n = (endIndex - from).toInt()
        if (lidBuffer.size < n) lidBuffer = FloatArray(n)
        val r = ring.read(
            from,
            lidBuffer,
            n,
        )
        voicedSinceWordsMs = 0
        voicedStartIndex = -1
        // the voiced audio must still be in the ring, from the same stream, mostly complete
        if (r.clearCount != workClear || r.startIndex > from + n / 2 || r.count < n / 2) return
        val probabilities = runCatching {
            lid.predict(
                lidBuffer,
                0,
                r.count,
            )
        }.getOrNull() ?: return
        if (!isCurrentStream()) return
        val (language, p) = LanguageGate.classify(probabilities)
        if (language != CaptionLanguage.UNKNOWN && language.code != sessionLanguages &&
            p >= DISAGREE_THRESHOLD
        ) {
            log(
                "speech without words looks like ${language.code} (p=$p): recognizing in both languages",
                null,
            )
            gate.onWindow(
                probabilities,
                r.count * 1000L / TARGET_SAMPLE_RATE,
            )
            dualUntilConfirmed = true
            reRecognizeFrom = r.startIndex
        }
    }

    // ---- translation thread ----

    private fun enqueueTranslation(segment: SubtitleSegment) {
        while (translationQueue.size >= config.translationQueueCapacity) {
            val dropped = translationQueue.pollFirst() ?: break
            subtitles.replaceIfPresent(dropped.copy(status = SegmentStatus.TRANSLATION_SKIPPED))
        }
        translationQueue.offerLast(segment)
    }

    private fun translationLoop() {
        val translator = try {
            factory.createTranslator()
        } catch (t: Throwable) {
            log(
                "translator load failed",
                t,
            )
            null
        }
        try {
            while (running) {
                val segment = try {
                    translationQueue.pollFirst(
                        200,
                        TimeUnit.MILLISECONDS,
                    )
                } catch (_: InterruptedException) {
                    null
                } ?: continue
                if (segment.generation != subtitles.generation) continue // seeked away
                if (translator == null ||
                    newestAudioMs() - segment.endTimeMs > config.translationStaleMs
                ) {
                    subtitles.replaceIfPresent(
                        segment.copy(status = SegmentStatus.TRANSLATION_SKIPPED),
                    )
                    continue
                }
                val translated = try {
                    PersianText.normalize(translator.translate(segment.originalText))
                } catch (t: Throwable) {
                    log(
                        "translation failed",
                        t,
                    )
                    null
                }
                // only if the sentence is still shown: a re-recognition may have replaced it
                subtitles.replaceIfPresent(
                    segment.copy(
                        translatedText = translated,
                        status = if (translated.isNullOrBlank()) {
                            SegmentStatus.TRANSLATION_SKIPPED
                        } else {
                            SegmentStatus.DONE
                        },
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
        private const val VOICE_GAP_MS = 800L
        private const val TAIL_WORDS = 16
        private const val MIN_LID_SAMPLES = 2 * TARGET_SAMPLE_RATE
    }
}
