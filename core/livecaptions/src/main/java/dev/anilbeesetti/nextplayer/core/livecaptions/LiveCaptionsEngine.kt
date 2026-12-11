package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.SubtitleManager.DraftTranslation
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.CaptionsAudioSink
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.PcmRingBuffer
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.StreamingResampler.Companion.TARGET_SAMPLE_RATE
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * The live captions pipeline:
 *
 *   player audio (tap, 16 kHz mono) → ring buffer → [recognition thread] tinyasr streaming session
 *   (English only, built-in Silero VAD + end-of-turn) → word timestamps on the media clock →
 *   sentence stabilizer → [translation thread] en→fa [SentenceTranslator] → [SubtitleManager] →
 *   overlay.
 *
 * The source language is fixed to English: the videos this app captions are always English, so
 * there is no language identification (no tinylid), no language switching and every sentence is
 * translated.
 *
 * Latency: a sentence closes early (short pause, clause boundary, see [SentenceStabilizer]), and
 * while it is still being spoken its committed words are translated speculatively and shown as a
 * Persian draft. Speculative requests are versioned (a newer one replaces an older one that has
 * not started, and a result never overwrites a newer one: [SubtitleManager.setDraftTranslation]),
 * debounced, and run on the same single translation thread after any final sentence, so they
 * never translate concurrently and never delay a final translation by more than the one in
 * progress. A final sentence whose text equals the last speculative source reuses its result.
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
    /** Per-sentence latency lines, for benchmarking translators on a device. */
    private val perf: (String) -> Unit = {},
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
    private val translationQueue = LinkedBlockingDeque<QueuedSentence>()

    /** A final sentence waiting for translation, with when it was queued (for latency logs). */
    private class QueuedSentence(val segment: SubtitleSegment, val queuedAtNs: Long)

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

    /** Forget captions (new media item). */
    fun resetForNewItem() {
        subtitles.clear()
    }

    // ---- recognition thread ----

    private val stabilizer = SentenceStabilizer(
        maxGapMs = config.sentenceMaxGapMs,
        maxSentenceMs = config.sentenceMaxMs,
        maxWords = config.sentenceMaxWords,
        clauseCommitWords = config.sentenceClauseCommitWords,
    )
    private val deduplicator = OverlapDeduplicator()
    private val committedTail = ArrayList<CaptionWord>()
    private var partialWords: List<CaptionWord> = emptyList()
    private var session: RecognizerSession? = null
    private var sessionOriginIndex = 0L
    private var chunkMs = 0L

    /** The stream the recognition thread works on: its epoch, ring clear count and start. */
    private var workEpoch = -1
    private var workClear = -1
    private var epochStartMs = 0L

    /** Whether results computed now still belong to the stream the recognition thread works on. */
    private fun isCurrentStream(): Boolean =
        epoch.get() == workEpoch && ring.clearCount == workClear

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
        ready = true
        onStatus(LiveCaptionsStatus.Listening)

        chunkMs = recognizer.chunkMs.coerceIn(
            100,
            1_000,
        ).toLong()
        val chunkSamples = (chunkMs * TARGET_SAMPLE_RATE / 1000).toInt()
        val overlapSamples = config.overlapMs * TARGET_SAMPLE_RATE / 1000
        val buffer = FloatArray(chunkSamples)
        var readIndex = 0L
        var skipStartBacklog = true
        try {
            while (running) {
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
                        closeSession(finish = true)
                        flushSentence()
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
                    closeSession(finish = true)
                    flushSentence()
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
                    )
                ) {
                    continue
                }
                readIndex = r.startIndex + r.count
                closeSentenceAfterSilence(readIndex)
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
        isDrained = false
        lastSpeculativeText = null
    }

    /**
     * Pushes audio and handles its events, unless a seek made them stale meanwhile (a push can
     * take long): then they are dropped and false is returned.
     */
    private fun pushChecked(buffer: FloatArray, count: Int): Boolean {
        val events = session!!.push(
            buffer,
            0,
            count,
        )
        if (!isCurrentStream()) return false
        handle(events)
        return true
    }

    private fun openSession(recognizer: SpeechRecognizer, originIndex: Long) {
        session = recognizer.newSession(
            SOURCE_LANGUAGE,
            SOURCE_LANGUAGE,
        )
        sessionOriginIndex = originIndex
    }

    private fun closeSession(finish: Boolean) {
        val s = session ?: return
        if (finish) {
            runCatching {
                val events = s.finish()
                if (isCurrentStream()) handle(events)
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
     * Closes the pending sentence when the recognizer has heard nothing new for longer than the
     * sentence gap after its last word (no partial in progress), without waiting for the next
     * word or for the end-of-turn. One chunk of slack covers the recognizer's own delay.
     */
    private fun closeSentenceAfterSilence(readIndex: Long) {
        val processedMs = epochStartMs + readIndex * 1000 / TARGET_SAMPLE_RATE
        // ASR partials can remain cached after the speaker has stopped. Do not let a stale
        // partial block the silence timer forever; give it the normal sentence gap to settle.
        val latestPartialEndMs = partialWords.lastOrNull()?.endMs
        if (latestPartialEndMs != null) {
            if (processedMs - latestPartialEndMs < config.sentenceMaxGapMs) return
            partialWords = emptyList()
        }
        stabilizer.onSilence(processedMs - chunkMs)?.let {
            finalizeSentence(it)
            publishDraft()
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

    private fun handle(events: List<AsrEvent>) {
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
                    stabilizer.onCommitted(words).forEach(::finalizeSentence)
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

                // the source language is fixed: nothing to decide
                is AsrEvent.Language -> Unit

                is AsrEvent.EndOfTurn -> if (event.p >
                    0.5
                ) {
                    stabilizer.flush()?.let(::finalizeSentence)
                }
            }
        }
        publishDraft()
    }

    private fun flushSentence() {
        stabilizer.flush()?.let(::finalizeSentence)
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
                language = CaptionLanguage.ENGLISH,
                confidence = 1f,
                status = SegmentStatus.PARTIAL,
                words = words,
                isFinal = false,
                availableAtMs = newestAudioMs(),
                generation = generation,
            ),
        )
        requestSpeculativeTranslation(generation)
    }

    private fun finalizeSentence(words: List<CaptionWord>) {
        if (words.isEmpty()) return
        if (!isCurrentStream()) return // seeked away: this sentence belongs to the old stream
        val generation = currentGenerationOrNull() ?: return
        val text = words.joinToCaptionText()
        val startMs = words.first().startMs
        // the speculative translation of this sentence: the final one when the text is the same,
        // otherwise (a prefix) shown until the final translation replaces it
        val speculative = lastSpeculativeResult?.takeIf {
            it.generation == generation && it.startMs == startMs && text.startsWith(it.source)
        }
        val reused = speculative?.takeIf { it.source == text }
        val segment = SubtitleSegment(
            id = nextId.getAndIncrement(),
            originalText = text,
            translatedText = speculative?.translation,
            startTimeMs = startMs,
            endTimeMs = words.last().endMs,
            language = CaptionLanguage.ENGLISH,
            confidence = 1f,
            status = if (reused != null) SegmentStatus.DONE else SegmentStatus.TRANSLATING,
            words = words,
            isFinal = true,
            availableAtMs = newestAudioMs(),
            generation = generation,
        )
        if (!subtitles.upsert(segment)) return
        if (reused != null) {
            perf(
                "final reused-speculative words=${words.size} " +
                    "lag=${segment.availableAtMs - segment.endTimeMs}ms",
            )
        } else {
            enqueueTranslation(segment)
        }
    }

    // ---- speculative translation (recognition thread side) ----

    /** A speculative translation waiting for the translation thread; newer replaces older. */
    private class SpeculativeRequest(
        val seq: Long,
        val generation: Int,
        val startMs: Long,
        val text: String,
        val words: Int,
        val requestedAtNs: Long,
    )

    /** The newest finished speculative translation (from the translation thread). */
    private class SpeculativeResult(
        val generation: Int,
        val startMs: Long,
        val source: String,
        val translation: String,
    )

    private val speculativeRequest = AtomicReference<SpeculativeRequest?>(null)
    private val speculativeSeq = AtomicLong(0)

    @Volatile private var lastSpeculativeResult: SpeculativeResult? = null
    private var lastSpeculativeText: String? = null

    /** Asks for a translation of the committed words of the sentence still being spoken. */
    private fun requestSpeculativeTranslation(generation: Int) {
        if (!config.speculativeTranslation) return
        val words = stabilizer.pendingWords
        if (words.size < config.speculativeMinWords) return
        val text = words.joinToCaptionText()
        if (text == lastSpeculativeText) return
        lastSpeculativeText = text
        speculativeRequest.set(
            SpeculativeRequest(
                seq = speculativeSeq.incrementAndGet(),
                generation = generation,
                startMs = words.first().startMs,
                text = text,
                words = words.size,
                requestedAtNs = System.nanoTime(),
            ),
        )
    }

    // ---- translation thread ----

    private fun enqueueTranslation(segment: SubtitleSegment) {
        // a speculative request for this sentence (or an older one) is obsolete now
        val request = speculativeRequest.get()
        if (request != null && request.startMs <= segment.startTimeMs) {
            speculativeRequest.compareAndSet(
                request,
                null,
            )
        }
        while (translationQueue.size >= config.translationQueueCapacity) {
            val dropped = translationQueue.pollFirst() ?: break
            markTranslationUnavailable(
                dropped.segment,
                "TRANSLATION_DROPPED queue_capacity",
            )
        }
        translationQueue.offerLast(
            QueuedSentence(
                segment,
                System.nanoTime(),
            ),
        )
    }

    private fun translationLoop() {
        val translator = try {
            factory.createTranslator().also { perf("translator ${it.label}") }
        } catch (t: Throwable) {
            log(
                "TRANSLATOR_LOAD_FAILED",
                t,
            )
            null
        }
        try {
            while (running) {
                // final sentences first; a speculative request waits for its debounce
                val request = speculativeRequest.get()
                val waitMs = if (request == null) {
                    IDLE_POLL_MS
                } else {
                    (config.speculativeDebounceMs - ageMs(request.requestedAtNs)).coerceAtLeast(0)
                }
                val queued = try {
                    translationQueue.pollFirst(
                        waitMs,
                        TimeUnit.MILLISECONDS,
                    )
                } catch (_: InterruptedException) {
                    null
                }
                if (queued != null) {
                    translateFinal(
                        translator,
                        queued,
                    )
                    continue
                }
                if (request == null ||
                    ageMs(request.requestedAtNs) < config.speculativeDebounceMs
                ) {
                    continue
                }
                // a newer request replaced this one meanwhile: that one gets its own debounce
                if (!speculativeRequest.compareAndSet(
                        request,
                        null,
                    )
                ) {
                    continue
                }
                translateSpeculative(
                    translator,
                    request,
                )
            }
        } finally {
            (translator as? Closeable)?.close()
        }
    }

    private fun translateFinal(translator: SentenceTranslator?, queued: QueuedSentence) {
        val segment = queued.segment
        if (segment.generation != subtitles.generation) return // seeked away
        val speculative = lastSpeculativeResult
        if (speculative != null && speculative.generation == segment.generation &&
            speculative.startMs == segment.startTimeMs && speculative.source == segment.originalText
        ) {
            // translated speculatively while it was still a draft (finished after it was queued)
            subtitles.replaceIfPresent(
                segment.copy(
                    translatedText = speculative.translation,
                    status = SegmentStatus.DONE,
                    availableAtMs = newestAudioMs(),
                ),
            )
            perf(
                "final reused-speculative words=${segment.words.size} wait=${ageMs(
                    queued.queuedAtNs,
                )}ms",
            )
            return
        }
        if (translator == null) {
            markTranslationUnavailable(
                segment,
                "TRANSLATION_FAILED translator_unavailable",
            )
            return
        }
        if (newestAudioMs() - segment.endTimeMs > config.translationStaleMs) {
            markTranslationUnavailable(
                segment,
                "TRANSLATION_SKIPPED stale_sentence",
            )
            return
        }
        val waitMs = ageMs(queued.queuedAtNs)
        val started = System.nanoTime()
        val translated = try {
            PersianText.normalize(translator.translate(segment.originalText))
        } catch (t: Throwable) {
            log(
                "TRANSLATION_FAILED sentenceId=${segment.id}",
                t,
            )
            null
        }
        val availableAtMs = newestAudioMs()
        // A speculative Persian prefix may already be visible. A failed/blank final pass must
        // not erase that usable text or mark the segment as unrenderable.
        val finalText = translated?.takeIf { it.isNotBlank() }
            ?: segment.translatedText?.takeIf { it.isNotBlank() }
        val finalStatus = if (finalText.isNullOrBlank()) {
            SegmentStatus.TRANSLATION_SKIPPED
        } else {
            SegmentStatus.DONE
        }
        // only if the sentence is still shown: a re-recognition may have replaced it
        subtitles.replaceIfPresent(
            segment.copy(
                translatedText = finalText,
                status = finalStatus,
                availableAtMs = availableAtMs,
            ),
        )
        if (translated.isNullOrBlank() && !finalText.isNullOrBlank()) {
            log(
                "TRANSLATION_FALLBACK_PRESERVED sentenceId=${segment.id}",
                null,
            )
        }
        perf(
            "final ${translator.label} mt=${ageMs(started)}ms wait=${waitMs}ms " +
                "words=${segment.words.size} chars=${segment.originalText.length} " +
                "lag=${availableAtMs - segment.endTimeMs}ms",
        )
    }

    private fun translateSpeculative(translator: SentenceTranslator?, request: SpeculativeRequest) {
        if (translator == null) {
            log(
                "TRANSLATION_FAILED speculative translator_unavailable seq=${request.seq}",
                null,
            )
            return
        }
        if (request.generation != subtitles.generation) return // seeked away
        val started = System.nanoTime()
        val translated = try {
            PersianText.normalize(translator.translate(request.text))
        } catch (t: Throwable) {
            log(
                "TRANSLATION_FAILED speculative seq=${request.seq}",
                t,
            )
            return
        }
        if (translated.isBlank()) return
        lastSpeculativeResult = SpeculativeResult(
            generation = request.generation,
            startMs = request.startMs,
            source = request.text,
            translation = translated,
        )
        subtitles.setDraftTranslation(
            DraftTranslation(
                seq = request.seq,
                generation = request.generation,
                startMs = request.startMs,
                text = translated,
            ),
        )
        perf(
            "speculative ${translator.label} mt=${ageMs(started)}ms " +
                "since-request=${ageMs(request.requestedAtNs)}ms words=${request.words}",
        )
    }

    /**
     * Marks an unavailable translation without discarding a speculative Persian result already
     * attached to the segment. The overlay hides TRANSLATION_SKIPPED segments, so a segment with
     * usable text must remain DONE.
     */
    private fun markTranslationUnavailable(
        segment: SubtitleSegment,
        stage: String,
        cause: Throwable? = null,
    ) {
        val retainedText = segment.translatedText?.takeIf { it.isNotBlank() }
        val status = if (retainedText == null) {
            SegmentStatus.TRANSLATION_SKIPPED
        } else {
            SegmentStatus.DONE
        }
        subtitles.replaceIfPresent(
            segment.copy(
                translatedText = retainedText,
                status = status,
            ),
        )
        log(
            "$stage sentenceId=${segment.id} retainedSpeculative=${retainedText != null}",
            cause,
        )
    }

    private fun ageMs(sinceNs: Long): Long = (System.nanoTime() - sinceNs) / 1_000_000

    companion object {
        const val DRAFT_ID = 0L

        /** The videos are always English: recognition runs in English only, no language ID. */
        const val SOURCE_LANGUAGE = "en"
        private const val RESYNC_THRESHOLD_MS = 300L
        private const val TAIL_WORDS = 16

        /** How often an idle translation thread looks for a new speculative request. */
        private const val IDLE_POLL_MS = 50L
    }
}
