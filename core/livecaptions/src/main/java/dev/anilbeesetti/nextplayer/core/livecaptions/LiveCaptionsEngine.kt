package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.SubtitleManager.DraftTranslation
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrEvent
import dev.anilbeesetti.nextplayer.core.livecaptions.asr.AsrWord
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.CaptionsAudioSink
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.PcmRingBuffer
import dev.anilbeesetti.nextplayer.core.livecaptions.audio.StreamingResampler.Companion.TARGET_SAMPLE_RATE
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger.Event
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger.Level
import dev.anilbeesetti.nextplayer.core.livecaptions.log.CaptionsLogger.Stage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord
import dev.anilbeesetti.nextplayer.core.livecaptions.model.LiveCaptionsStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment
import dev.anilbeesetti.nextplayer.core.livecaptions.model.TranslatorStatus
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
 * while it is still being spoken its words (committed ones plus tinyasr's "open" partial words,
 * which are settled but not committed yet) are translated speculatively and shown as a Persian
 * draft. tinyasr commits words late (often 5-15 s after they were spoken, at the end of a turn),
 * so translating committed words only would leave the Persian-only screen empty during speech. Speculative requests are versioned (a newer one replaces an older one that has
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
    /** Detailed log (file + logcat), see [CaptionsLogger]. */
    private val logger: CaptionsLogger = CaptionsLogger.NONE,
    /** Translator state, reported separately from [onStatus] (see [TranslatorStatus]). */
    private val onTranslatorStatus: (TranslatorStatus) -> Unit = {},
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

    /** Per-stage counters, logged every [LiveCaptionsConfig.statsIntervalMs] and shown by the debug line. */
    val stats = PipelineStats()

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
        // Media3 also flushes its audio processors without a seek: a playback speed change, an
        // audio timestamp gap it corrects, re-applying parameters after a drain. When the new
        // stream starts where the current one ends, it is the same audio: keep the recognizer
        // session, the sentence in progress and the pending translations (a new generation
        // would drop all of them, and frequent flushes would leave the screen without Persian).
        if (hasStream && positionUs >= 0 &&
            abs(positionUs / 1000 - newestAudioMs()) <= RESYNC_THRESHOLD_MS
        ) {
            stats.continuedStreams.incrementAndGet()
            endedEpoch.set(-1)
            logger.d(Stage.AUDIO) {
                "stream continues at ${positionUs / 1000}ms (newest ${newestAudioMs()}ms)"
            }
            return
        }
        hasStream = true
        stats.streams.incrementAndGet()
        // C.TIME_UNSET is Long.MIN_VALUE + 1: unknown start, assume 0
        streamStartMs = if (positionUs < 0) 0 else positionUs / 1000
        val e = epoch.incrementAndGet()
        ring.clear()
        val generation = subtitles.newGeneration()
        ring.wakeUp()
        logger.epoch = e
        logger.positionMs = streamStartMs
        logger.d(Stage.AUDIO) {
            "stream start at ${streamStartMs}ms (epoch $e, generation $generation)"
        }
    }

    @Volatile private var hasStream = false

    override fun onPcm(samples: FloatArray, count: Int, positionUs: Long) {
        if (!running) return
        // Started mid-stream (captions turned on during playback) or a jump the sink did not
        // flush for: begin a new stream at the reported position.
        if (!hasStream || abs(positionUs / 1000 - newestAudioMs()) > RESYNC_THRESHOLD_MS) {
            if (hasStream) {
                stats.resyncs.incrementAndGet()
                logger.w(
                    Stage.AUDIO,
                    "audio at ${positionUs / 1000}ms does not continue the stream " +
                        "(expected ${newestAudioMs()}ms): new stream",
                )
            }
            onStreamStart(positionUs)
        }
        stats.onPcm(
            samples,
            count,
        )
        ring.write(
            samples,
            0,
            count,
        )
    }

    override fun onStreamEnd() {
        logger.d(Stage.AUDIO) { "stream end" }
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
            priority = ASR_THREAD_PRIORITY
            start()
        }
        translationThread = Thread(
            ::translationLoop,
            "LiveCaptions-MT",
        ).apply {
            priority = TRANSLATION_THREAD_PRIORITY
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

    /** The "open" part of [partialWords]: settled words tinyasr has not committed yet. */
    private var partialStable: List<CaptionWord> = emptyList()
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
            val started = System.nanoTime()
            factory.createRecognizer().also {
                it.prepareCurrentThread()
                logger.event(
                    Level.INFO,
                    Event.ASR_INITIALIZED,
                    "recognizer loaded in ${ageMs(
                        started,
                    )}ms, chunk ${it.chunkMs}ms, language $SOURCE_LANGUAGE, engine ${it.label}",
                )
            }
        } catch (t: Throwable) {
            log(
                "recognizer load failed",
                t,
            )
            logger.event(
                Level.ERROR,
                Event.ASR_FAILED,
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
        val maxLagSamples = maxOf(
            config.maxRecognitionLagMs,
            config.overlapMs + 2 * chunkMs,
        ).coerceAtMost(Long.MAX_VALUE / TARGET_SAMPLE_RATE) * TARGET_SAMPLE_RATE / 1000
        val buffer = FloatArray(chunkSamples)
        var readIndex = 0L
        var skipStartBacklog = true
        try {
            while (running) {
                asrReadIndex = readIndex
                logStageStats()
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
                val lagSamples = ring.writeIndex - readIndex
                if (!ended && lagSamples > maxLagSamples) {
                    // slower than real time: catch up instead of drifting ever later
                    val skipTo = ring.writeIndex - overlapSamples
                    stats.asrCatchUps.incrementAndGet()
                    stats.asrSkippedSamples.addAndGet(skipTo - readIndex)
                    logger.w(
                        Stage.ASR,
                        "recognizer ${lagSamples * 1000 / TARGET_SAMPLE_RATE}ms behind the " +
                            "audio (slower than real time): skipping " +
                            "${(skipTo - readIndex) * 1000 / TARGET_SAMPLE_RATE}ms to catch up",
                    )
                    if (session != null) {
                        closeSession(finish = true)
                        flushSentence()
                    }
                    if (!isCurrentStream()) continue
                    readIndex = skipTo
                    continue
                }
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
                    logger.w(
                        Stage.ASR,
                        "recognizer behind real time, skipped ${(r.startIndex - readIndex) / 16} ms",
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
                logger.positionMs = epochStartMs + readIndex * 1000 / TARGET_SAMPLE_RATE
                closeSentenceAfterSilence(readIndex)
                val uncommittedMs = (readIndex - lastCommitIndex) * 1000 / TARGET_SAMPLE_RATE
                if (session != null && partialWords.isNotEmpty() &&
                    uncommittedMs > config.maxUncommittedMs
                ) {
                    // words keep coming but none is final: make the recognizer finish them
                    // (a session finish commits everything it heard) and go on just before here
                    stats.asrForcedFinals.incrementAndGet()
                    logger.w(
                        Stage.ASR,
                        "no final for ${uncommittedMs}ms while ${partialWords.size} words are " +
                            "pending: forcing a final (session restart)",
                    )
                    closeSession(finish = true)
                    flushSentence()
                    if (!isCurrentStream()) continue
                    readIndex = maxOf(
                        readIndex - overlapSamples,
                        0L,
                    )
                    lastCommitIndex = readIndex + overlapSamples
                }
            }
        } catch (_: InterruptedException) {
            // close(): stopping, not an error
        } catch (t: Throwable) {
            if (!running) return // failed while being closed: nobody needs the error
            log(
                "recognition failed",
                t,
            )
            logger.event(
                Level.ERROR,
                Event.ASR_FAILED,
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

    /**
     * Memory pressure (onTrimMemory): forgets old captions. Thread-safe. Returns how many
     * caption entries were released.
     */
    fun releaseCaches(critical: Boolean): Int {
        val removed = subtitles.trimHistory(keepFinals(critical))
        logger.w(
            Stage.APP,
            "memory ${if (critical) "critical" else "low"}: kept the newest ${keepFinals(critical)} " +
                "captions, released $removed",
        )
        return removed
    }

    /** A new stream (seek, new item): drop everything that belonged to the old one. */
    private fun startStream() {
        closeSession(finish = false)
        stabilizer.reset()
        deduplicator.reset()
        committedTail.clear()
        partialWords = emptyList()
        partialStable = emptyList()
        isDrained = false
        lastSpeculativeText = null
        lastCommitIndex = 0L
    }

    /**
     * Pushes audio and handles its events, unless a seek made them stale meanwhile (a push can
     * take long): then they are dropped and false is returned.
     */
    private fun pushChecked(buffer: FloatArray, count: Int): Boolean {
        pushEndIndex = sessionReadEnd + count
        sessionReadEnd = pushEndIndex
        val pushStarted = System.nanoTime()
        val events = session!!.push(
            buffer,
            0,
            count,
        )
        stats.asrBusyNs.addAndGet(System.nanoTime() - pushStarted)
        stats.asrSamples.addAndGet(count.toLong())
        if (events.isNotEmpty()) asrSilentSamples = 0 else asrSilentSamples += count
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
        sessionReadEnd = originIndex
        lastCommitIndex = maxOf(
            lastCommitIndex,
            originIndex,
        )
        stats.sessions.incrementAndGet()
        logger.session = ++sessionCount
        logger.d(Stage.ASR) { "session opened at ring index $originIndex" }
    }

    private var sessionCount = 0

    /** Ring index of the end of the audio pushed to the current session. */
    private var sessionReadEnd = 0L
    private var pushEndIndex = 0L

    /** Ring index of the audio heard when the last word was committed (or a session began). */
    private var lastCommitIndex = 0L

    /** The recognition thread's read position in the ring, for the lag in the stage log. */
    @Volatile private var asrReadIndex = 0L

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
        partialStable = emptyList()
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
            partialStable = emptyList()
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
                    if (event.words.isNotEmpty()) lastCommitIndex = pushEndIndex
                    stats.asrCommitWords.addAndGet(event.words.size)
                    if (stats.asrCommitWords.get() == event.words.size &&
                        event.words.isNotEmpty()
                    ) {
                        logger.event(
                            Level.INFO,
                            Event.ASR_FINAL,
                            "first committed words after ${stats.asrSamples.get() / 16}ms of audio",
                        )
                    }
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
                    partialStable = partialStable.filter { it.startMs >= words.last().endMs }
                    logger.eventV(Event.ASR_FINAL) {
                        "commit ${words.size} words " +
                            "${words.first().startMs}-${words.last().endMs}ms " +
                            logger.text(words.joinToCaptionText())
                    }
                    stabilizer.onCommitted(words).forEach(::finalizeSentence)
                }

                // only with the paragraph model, which is not used
                is AsrEvent.Replace -> Unit

                is AsrEvent.Partial -> {
                    if (stats.asrPartials.incrementAndGet() == 1) {
                        logger.event(
                            Level.INFO,
                            Event.ASR_PARTIAL,
                            "first partial (${event.words.size} words) after " +
                                "${stats.asrSamples.get() / 16}ms of audio",
                        )
                    }
                    // words the committed text already covers are dropped. (Long.MIN_VALUE - 50
                    // overflowed to a huge number before: with nothing committed yet in a session,
                    // every partial word was dropped, so nothing showed until the first commit.)
                    val tail = committedTail.lastOrNull()?.endMs
                    val open = event.open.map(::toCaptionWord).toSet()
                    partialWords = deduplicator.onPartial(
                        committedTail,
                        event.words.map(::toCaptionWord).filter {
                            tail == null ||
                                it.endMs > tail - 50
                        },
                    )
                    partialStable = partialWords.filter { it in open }
                    logger.v(Stage.ASR) {
                        "${Event.ASR_PARTIAL.name} ${partialStable.size} settled + " +
                            "${partialWords.size - partialStable.size} changing words"
                    }
                }

                // the source language is fixed: nothing to decide
                is AsrEvent.Language -> Unit

                is AsrEvent.EndOfTurn -> {
                    stats.asrEndOfTurns.incrementAndGet()
                    if (event.p > 0.5) {
                        logger.v(Stage.STABILIZER) { "end of turn p=${event.p}" }
                        stabilizer.flush()?.let(::finalizeSentence)
                    }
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
        stats.drafts.incrementAndGet()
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
        // the next sentence starts a new speculative source, even when its words repeat
        lastSpeculativeText = null
        // The speculative translation of this sentence: the final one when the text is the same;
        // otherwise shown (pending) until the final translation replaces it. That covers both a
        // draft that covered only the start of the sentence and a draft that ran past its end
        // (the sentence was closed at a clause boundary or by a pause, or the draft included
        // partial words): without it the Persian-only screen would go blank until then.
        val speculative = lastSpeculativeResult?.takeIf {
            it.generation == generation && SubtitleManager.sameStart(
                it.startMs,
                startMs,
            ) &&
                (text.startsWith(it.source) || it.source.startsWith(text))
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
        metrics.finals.incrementAndGet()
        stats.finals.incrementAndGet()
        if (reused != null) metrics.finalsReusedDraft.incrementAndGet()
        logger.event(
            Level.INFO,
            Event.SUBTITLE_PUBLISHED,
            "final #${segment.id} ${segment.startTimeMs}-${segment.endTimeMs}ms " +
                "words=${words.size} " +
                "asr-lag=${segment.availableAtMs - segment.endTimeMs}ms " +
                (
                    if (reused !=
                        null
                    ) {
                        "reuses draft translation"
                    } else if (speculative !=
                        null
                    ) {
                        "draft translation shown meanwhile"
                    } else {
                        "no translation yet"
                    }
                    ) +
                " " + logger.text(text),
        )
        if (reused != null) {
            dropSpeculativeRequestUpTo(segment.startTimeMs)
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
        /**
         * When the oldest request this one replaced (none of them translated yet) was made: a
         * draft that keeps changing faster than the debounce is still translated after
         * [LiveCaptionsConfig.speculativeMaxWaitMs].
         */
        val firstRequestedAtNs: Long = requestedAtNs,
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

    /**
     * Asks for a translation of the sentence still being spoken: its committed words plus the
     * settled ("open") partial words, without the still-changing tail.
     */
    private fun requestSpeculativeTranslation(generation: Int) {
        if (!config.speculativeTranslation) return
        if (isBehind()) {
            // the recognizer or the translator cannot keep up: a draft would only delay finals
            if (!speculativePaused) {
                speculativePaused = true
                stats.speculativePauses.incrementAndGet()
                logger.d(Stage.TRANSLATOR) {
                    "draft translation paused: recognizer ${asrLagMs()}ms behind, " +
                        "${translationQueue.size} finals waiting"
                }
            }
            speculativeRequest.set(null)
            return
        }
        speculativePaused = false
        val words = stabilizer.pendingWords + partialStable
        if (words.size < config.speculativeMinWords) return
        // tinyasr marks a sentence it expects to continue with "..."
        val text = words.joinToCaptionText().trimEnd(
            '.',
            '…',
        ).ifEmpty { return }
        if (text == lastSpeculativeText) return
        lastSpeculativeText = text
        val now = System.nanoTime()
        speculativeRequest.set(
            SpeculativeRequest(
                seq = speculativeSeq.incrementAndGet(),
                generation = generation,
                startMs = words.first().startMs,
                text = text,
                words = words.size,
                requestedAtNs = now,
                // an untranslated request replaced by this one: keep its age for the max wait
                firstRequestedAtNs = speculativeRequest.get()?.firstRequestedAtNs ?: now,
            ),
        )
    }

    private var speculativePaused = false

    private fun asrLagMs(): Long =
        (ring.writeIndex - asrReadIndex).coerceAtLeast(0) * 1000 / TARGET_SAMPLE_RATE

    /** Drafts wait while the recognizer lags or finals wait for the translator. */
    private fun isBehind(): Boolean =
        asrLagMs() > config.speculativePauseLagMs || translationQueue.isNotEmpty()

    // ---- translation thread ----

    /** A speculative request for this sentence (or an older one) is obsolete once it is final. */
    private fun dropSpeculativeRequestUpTo(startMs: Long) {
        val request = speculativeRequest.get()
        if (request != null && request.startMs <= startMs + SubtitleManager.START_TOLERANCE_MS) {
            speculativeRequest.compareAndSet(
                request,
                null,
            )
        }
    }

    private fun enqueueTranslation(segment: SubtitleSegment) {
        dropSpeculativeRequestUpTo(segment.startTimeMs)
        while (translationQueue.size >= config.translationQueueCapacity) {
            val dropped = translationQueue.pollFirst() ?: break
            metrics.finalsDropped.incrementAndGet()
            markTranslationUnavailable(
                dropped.segment,
                Event.TRANSLATION_DROPPED,
                "reason=queue-full (capacity ${config.translationQueueCapacity})",
            )
        }
        translationQueue.offerLast(
            QueuedSentence(
                segment,
                System.nanoTime(),
            ),
        )
        logger.eventV(Event.TRANSLATION_QUEUED) {
            "final #${segment.id} queue=${translationQueue.size}"
        }
    }

    /** Counters of the translation pipeline, logged every [METRICS_INTERVAL_MS] and at close. */
    val metrics = TranslationMetrics()

    private var consecutiveFailures = 0

    private fun translationLoop() {
        onTranslatorStatus(TranslatorStatus.Loading)
        val loadStarted = System.nanoTime()
        runCatching { factory.prepareTranslationThread() }
            .onSuccess { note -> note?.let { logger.i(Stage.TRANSLATOR, it) } }
            .onFailure { log("translator thread affinity failed", it) }
        val translator = try {
            factory.createTranslator().also {
                perf("translator ${it.label}")
                logger.event(
                    Level.INFO,
                    Event.TRANSLATOR_INITIALIZED,
                    "translator ${it.label} loaded in ${ageMs(loadStarted)}ms",
                )
                onTranslatorStatus(TranslatorStatus.Ready(it.label))
            }
        } catch (t: Throwable) {
            logger.event(
                Level.ERROR,
                Event.TRANSLATOR_FAILED,
                "translator load failed: no Persian captions",
                t,
            )
            onTranslatorStatus(TranslatorStatus.LoadFailed(t.message ?: t.javaClass.simpleName))
            null
        }
        var metricsAt = System.nanoTime()
        try {
            while (running) {
                if (ageMs(metricsAt) >= METRICS_INTERVAL_MS) {
                    metricsAt = System.nanoTime()
                    if (metrics.hasActivity()) {
                        logger.event(
                            Level.INFO,
                            Event.METRICS,
                            metrics.summary(),
                        )
                    }
                }
                // final sentences first; a speculative request waits for its debounce
                val request = speculativeRequest.get()
                val waitMs = if (request == null) {
                    IDLE_POLL_MS
                } else {
                    minOf(
                        config.speculativeDebounceMs - ageMs(request.requestedAtNs),
                        config.speculativeMaxWaitMs - ageMs(request.firstRequestedAtNs),
                    ).coerceAtLeast(0)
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
                // Debounced, but never starved: while the speaker goes on, the settled words change
                // with nearly every recognizer step (faster than the debounce when the recognizer
                // catches up after a slow step), and without the max wait no draft was translated
                // until the next pause: the Persian-only screen stayed empty during speech.
                if (request == null ||
                    (
                        ageMs(request.requestedAtNs) < config.speculativeDebounceMs &&
                            ageMs(request.firstRequestedAtNs) < config.speculativeMaxWaitMs
                        )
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
            if (metrics.hasActivity()) {
                logger.event(
                    Level.INFO,
                    Event.METRICS,
                    "at stop: " + metrics.summary(),
                )
            }
            (translator as? Closeable)?.close()
        }
    }

    private fun translateFinal(translator: SentenceTranslator?, queued: QueuedSentence) {
        val segment = queued.segment
        if (segment.generation != subtitles.generation) {
            logger.eventV(Event.TRANSLATION_DROPPED) { "final #${segment.id} reason=seeked-away" }
            return
        }
        val speculative = lastSpeculativeResult
        if (speculative != null && speculative.generation == segment.generation &&
            SubtitleManager.sameStart(
                speculative.startMs,
                segment.startTimeMs,
            ) &&
            speculative.source == segment.originalText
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
            metrics.finalsReusedDraft.incrementAndGet()
            logger.event(
                Level.INFO,
                Event.TRANSLATION_COMPLETED,
                "final #${segment.id} reused its draft translation",
            )
            return
        }
        if (translator == null) {
            metrics.finalsDropped.incrementAndGet()
            markTranslationUnavailable(
                segment,
                Event.TRANSLATION_FAILED,
                "reason=translator-unavailable",
            )
            return
        }
        val behindMs = newestAudioMs() - segment.endTimeMs
        // the newest final of a burst (nothing newer waiting) is translated even when late: it
        // is shown for a moment and is closest to what is being said; older ones are skipped
        val newestOfBurst = config.translateNewestOfBurst && translationQueue.isEmpty() &&
            behindMs <= MAX_NEWEST_BEHIND_MS
        if (behindMs > config.translationStaleMs && newestOfBurst) {
            metrics.finalsLateTranslated.incrementAndGet()
            logger.event(
                Level.INFO,
                Event.TRANSLATION_STARTED,
                "final #${segment.id} is ${behindMs}ms behind the newest audio but the newest " +
                    "of its burst: translating it anyway",
            )
        } else if (behindMs > config.translationStaleMs) {
            metrics.finalsStale.incrementAndGet()
            markTranslationUnavailable(
                segment,
                Event.TRANSLATION_DROPPED,
                "reason=stale (${behindMs}ms behind the newest audio)",
            )
            return
        }
        val waitMs = ageMs(queued.queuedAtNs)
        val started = System.nanoTime()
        logger.eventV(Event.TRANSLATION_STARTED) { "final #${segment.id} waited ${waitMs}ms" }
        val translated = try {
            PersianText.normalize(translator.translate(segment.originalText))
        } catch (t: Throwable) {
            onTranslationFailure(
                "final #${segment.id}",
                t,
            )
            null
        }
        if (!translated.isNullOrBlank()) {
            onTranslationSuccess(translator)
            stats.persianTexts.incrementAndGet()
        }
        metrics.recordFinal(
            waitMs,
            ageMs(started),
            ok = !translated.isNullOrBlank(),
        )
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
        val ok = !translated.isNullOrBlank()
        logger.event(
            if (ok) Level.INFO else Level.WARN,
            if (ok) Event.TRANSLATION_COMPLETED else Event.TRANSLATION_FAILED,
            "final #${segment.id} ${if (ok) "translated" else "NOT translated"} " +
                "mt=${ageMs(started)}ms wait=${waitMs}ms in=${segment.originalText.length} " +
                "out=${translated?.length ?: 0} chars lag=${availableAtMs - segment.endTimeMs}ms " +
                "retainedDraft=${translated.isNullOrBlank() && !finalText.isNullOrBlank()} " +
                logger.text(translated),
        )
        perf(
            "final ${translator.label} mt=${ageMs(started)}ms wait=${waitMs}ms " +
                "words=${segment.words.size} chars=${segment.originalText.length} " +
                "lag=${availableAtMs - segment.endTimeMs}ms",
        )
    }

    private fun translateSpeculative(translator: SentenceTranslator?, request: SpeculativeRequest) {
        // no translator: its load failure was logged once and is shown as the translator status
        if (translator == null) return
        if (request.generation != subtitles.generation) return // seeked away
        metrics.speculativeStarted.incrementAndGet()
        val started = System.nanoTime()
        val translated = try {
            PersianText.normalize(translator.translate(request.text))
        } catch (t: Throwable) {
            onTranslationFailure(
                "draft #${request.seq}",
                t,
            )
            return
        }
        if (translated.isBlank()) return
        onTranslationSuccess(translator)
        metrics.speculativeCompleted.incrementAndGet()
        lastSpeculativeResult = SpeculativeResult(
            generation = request.generation,
            startMs = request.startMs,
            source = request.text,
            translation = translated,
        )
        val taken = subtitles.setDraftTranslation(
            DraftTranslation(
                seq = request.seq,
                generation = request.generation,
                startMs = request.startMs,
                text = translated,
            ),
        )
        if (taken) {
            stats.persianTexts.incrementAndGet()
            // once per sentence at INFO, so a default log shows Persian reached the overlay
            if (!SubtitleManager.sameStart(
                    lastLoggedDraftStartMs,
                    request.startMs,
                )
            ) {
                lastLoggedDraftStartMs = request.startMs
                logger.event(
                    Level.INFO,
                    Event.SUBTITLE_PUBLISHED,
                    "draft Persian for the sentence at ${request.startMs}ms " +
                        "(newest audio ${newestAudioMs()}ms) mt=${ageMs(started)}ms " +
                        "words=${request.words}",
                )
            }
        } else {
            logger.eventV(Event.TRANSLATION_DROPPED) {
                "draft #${request.seq} result not taken (seeked away or a newer one is shown)"
            }
        }
        perf(
            "speculative ${translator.label} mt=${ageMs(started)}ms " +
                "since-request=${ageMs(request.requestedAtNs)}ms words=${request.words}",
        )
        logger.eventV(Event.TRANSLATION_COMPLETED) {
            "draft #${request.seq} at ${request.startMs}ms mt=${ageMs(started)}ms " +
                "since-request=${ageMs(request.requestedAtNs)}ms words=${request.words} " +
                "in=${request.text.length} out=${translated.length} chars ${logger.text(
                    translated,
                )}"
        }
    }

    private fun onTranslationFailure(what: String, t: Throwable) {
        consecutiveFailures++
        logger.event(
            Level.ERROR,
            Event.TRANSLATION_FAILED,
            "$what threw ($consecutiveFailures in a row)",
            t,
        )
        if (consecutiveFailures == FAILURES_BEFORE_REPORTING) {
            onTranslatorStatus(TranslatorStatus.Failing(t.message ?: t.javaClass.simpleName))
        }
    }

    private fun onTranslationSuccess(translator: SentenceTranslator) {
        if (consecutiveFailures >= FAILURES_BEFORE_REPORTING) {
            logger.i(
                Stage.TRANSLATOR,
                "translation works again",
            )
            onTranslatorStatus(TranslatorStatus.Ready(translator.label))
        }
        consecutiveFailures = 0
    }

    /**
     * Marks an unavailable translation without discarding a speculative Persian result already
     * attached to the segment. The overlay hides TRANSLATION_SKIPPED segments, so a segment with
     * usable text must remain DONE.
     */
    private fun markTranslationUnavailable(
        segment: SubtitleSegment,
        event: Event,
        reason: String,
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
        logger.event(
            Level.WARN,
            event,
            "final #${segment.id} $reason retainedDraft=${retainedText != null}",
            cause,
        )
    }

    private fun ageMs(sinceNs: Long): Long = (System.nanoTime() - sinceNs) / 1_000_000

    @Volatile private var lastLoggedDraftStartMs = Long.MIN_VALUE / 2

    // ---- per-stage summary (recognition thread) ----

    /** Audio pushed to the recognizer since its last event (for the "hears nothing" warning). */
    private var asrSilentSamples = 0L
    private var silentWarned = false
    private var lastLevel: PipelineStats.Level? = null
    private var statsAt = System.nanoTime()
    private var lastStats = PipelineStats.Snapshot()

    /**
     * Every [LiveCaptionsConfig.statsIntervalMs] while audio flows: one line per stage with its counts, so a log
     * shows the first stage that stays at zero (no audio, a recognizer that hears nothing, no
     * Persian text...).
     */
    private fun logStageStats() {
        if (ageMs(statsAt) < config.statsIntervalMs) return
        statsAt = System.nanoTime()
        val now = stats.snapshot()
        val before = lastStats
        lastStats = now
        if (now == before) return // paused: nothing new
        val level = stats.takeLevel()?.also { lastLevel = it }
        logger.event(
            Level.INFO,
            Event.AUDIO_PCM_RECEIVED,
            "audio ${now.audioMs}ms (+${now.audioMs - before.audioMs}ms) " +
                "streams=${stats.streams.get()} continued=${stats.continuedStreams.get()} " +
                "resyncs=${stats.resyncs.get()} " +
                (
                    level?.let {
                        "level peak=${it.peakDb}dBFS rms=${it.rmsDb}dBFS"
                    } ?: "no new audio"
                    ),
        )
        logger.event(
            Level.INFO,
            Event.ASR_PARTIAL,
            "recognized ${now.recognizedMs}ms (+${now.recognizedMs - before.recognizedMs}ms) " +
                "sessions=${stats.sessions.get()} partials=${now.partials} " +
                "(+${now.partials - before.partials}) eou=${stats.asrEndOfTurns.get()} " +
                "rtf=${"%.2f".format(
                    java.util.Locale.ROOT,
                    stats.realTimeFactor(),
                )} " +
                "lag=${(ring.writeIndex - asrReadIndex).coerceAtLeast(
                    0,
                ) * 1000 / TARGET_SAMPLE_RATE}ms " +
                "catch-ups=${stats.asrCatchUps.get()} forced-finals=${stats.asrForcedFinals.get()} " +
                "draft-pauses=${stats.speculativePauses.get()} " +
                "skipped=${stats.asrSkippedSamples.get() * 1000 / TARGET_SAMPLE_RATE}ms",
        )
        logger.event(
            Level.INFO,
            Event.ASR_FINAL,
            "committed words=${now.committedWords} " +
                "(+${now.committedWords - before.committedWords}) " +
                "drafts=${now.drafts} finals=${now.finals} persian=${now.persian} " +
                "(+${now.persian - before.persian})",
        )
        if (asrSilentSamples >= SILENT_WARNING_SAMPLES && !silentWarned) {
            silentWarned = true
            logger.w(
                Stage.ASR,
                "the recognizer returned no event for ${asrSilentSamples / 16}ms of audio " +
                    "(level ${lastLevel?.let {
                        "peak ${it.peakDb}dBFS rms ${it.rmsDb}dBFS"
                    } ?: "unknown"}): " +
                    "no speech heard (quiet or music-only audio?)",
            )
        } else if (asrSilentSamples == 0L) {
            silentWarned = false
        }
    }

    companion object {
        /**
         * Java priorities map to Linux nice values on Android (libartpalette kNiceValues):
         * NORM_PRIORITY = nice 0, NORM_PRIORITY - 1 = nice 10 (ANDROID_PRIORITY_BACKGROUND), +1 = -2.
         * The translator ran at NORM_PRIORITY - 1, i.e. as a background thread: next to the
         * recognizer and video decoding at nice 0 it got about a tenth of a contended core
         * (CFS weight 110 vs 1024), and on Android < 12 it was also moved to the background
         * cgroup (little cores only). Its threads (and ONNX Runtime's workers, created from
         * it) now run at normal priority, the recognizer slightly above it: when both cannot
         * keep up, falling behind in recognition costs more than a later translation.
         */
        const val ASR_THREAD_PRIORITY = Thread.NORM_PRIORITY + 1
        const val TRANSLATION_THREAD_PRIORITY = Thread.NORM_PRIORITY

        const val DRAFT_ID = 0L

        /** Captions kept when memory runs low / critical (see [releaseCaches]). */
        fun keepFinals(critical: Boolean): Int = if (critical) 4 else 32

        /** The videos are always English: recognition runs in English only, no language ID. */
        const val SOURCE_LANGUAGE = "en"
        private const val RESYNC_THRESHOLD_MS = 300L
        private const val TAIL_WORDS = 16

        /** How often an idle translation thread looks for a new speculative request. */
        private const val IDLE_POLL_MS = 50L

        private const val METRICS_INTERVAL_MS = 30_000L

        /** Beyond this even the newest final of a burst is not translated anymore. */
        private const val MAX_NEWEST_BEHIND_MS = 90_000L

        /** Recognizer output missing for this much audio (20 s) is worth a warning. */
        private const val SILENT_WARNING_SAMPLES = 20L * TARGET_SAMPLE_RATE

        /** Failed translations in a row before the UI is told the translator is failing. */
        private const val FAILURES_BEFORE_REPORTING = 2
    }
}

/** Counters of the translation pipeline (thread-safe), for the log and tests. */
class TranslationMetrics {
    val finals = AtomicInteger()
    val finalsTranslated = AtomicInteger()
    val finalsFailed = AtomicInteger()
    val finalsDropped = AtomicInteger()
    val finalsStale = AtomicInteger()
    val finalsReusedDraft = AtomicInteger()

    /** Finals translated although stale, as the newest of a burst (counted in translated too). */
    val finalsLateTranslated = AtomicInteger()
    val speculativeStarted = AtomicInteger()
    val speculativeCompleted = AtomicInteger()
    private val queueWaitMs = AtomicLong()
    private val execMs = AtomicLong()
    private val execCount = AtomicInteger()

    fun recordFinal(waitMs: Long, mtMs: Long, ok: Boolean) {
        queueWaitMs.addAndGet(waitMs)
        execMs.addAndGet(mtMs)
        execCount.incrementAndGet()
        (if (ok) finalsTranslated else finalsFailed).incrementAndGet()
    }

    fun hasActivity() = finals.get() > 0 || speculativeStarted.get() > 0

    private fun pct(part: Int, whole: Int) = if (whole == 0) "-" else "${part * 100 / whole}%"

    fun summary(): String {
        val n = execCount.get()
        return "finals=${finals.get()} translated=${finalsTranslated.get()} " +
            "reused-draft=${finalsReusedDraft.get()} failed=${finalsFailed.get()} " +
            "dropped=${finalsDropped.get()} stale=${finalsStale.get()} " +
            "late-newest=${finalsLateTranslated.get()} " +
            "final-success=${pct(
                finalsTranslated.get() + finalsReusedDraft.get(),
                finals.get(),
            )} " +
            "avg-queue-wait=${if (n == 0) "-" else "${queueWaitMs.get() / n}ms"} " +
            "avg-mt=${if (n == 0) "-" else "${execMs.get() / n}ms"} " +
            "drafts=${speculativeStarted.get()} draft-success=${pct(
                speculativeCompleted.get(),
                speculativeStarted.get(),
            )}"
    }
}
