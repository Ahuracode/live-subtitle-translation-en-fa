package dev.anilbeesetti.nextplayer.core.livecaptions

import dev.anilbeesetti.nextplayer.core.livecaptions.model.SegmentStatus
import dev.anilbeesetti.nextplayer.core.livecaptions.model.SubtitleSegment
import dev.anilbeesetti.nextplayer.core.livecaptions.model.persianText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Keeps the captions of the current media item on the media timeline and publishes them to the
 * UI. Final segments stay valid after a seek (they are tied to media time, so seeking back shows
 * them again); results produced for an older [generation] are rejected, so nothing computed for
 * a previous position can appear at the new one.
 */
class SubtitleManager(private val maxSegments: Int = 400) {
    private val lock = Any()
    private val finals = ArrayList<SubtitleSegment>() // sorted by startTimeMs
    private var draft: SubtitleSegment? = null
    private var draftTranslation: DraftTranslation? = null

    /**
     * Speculative translation of the committed words of the draft that starts at [startMs].
     * [seq] grows with every request, so a late result never replaces a newer one.
     */
    data class DraftTranslation(
        val seq: Long,
        val generation: Int,
        val startMs: Long,
        val text: String,
    )

    @Volatile
    var generation: Int = 0
        private set

    private val _snapshot = MutableStateFlow(CaptionSnapshot())
    val snapshot: StateFlow<CaptionSnapshot> = _snapshot.asStateFlow()

    /** New playback stream after a seek: drop the draft and start rejecting stale results. */
    fun newGeneration(): Int = synchronized(lock) {
        generation++
        draft = null
        draftTranslation = null
        publish()
        generation
    }

    /** New media item: forget everything. */
    fun clear(): Int = synchronized(lock) {
        generation++
        finals.clear()
        draft = null
        draftTranslation = null
        publish()
        generation
    }

    /** Shows [segment] as the draft, with the speculative translation of its sentence, if any. */
    fun setDraft(segment: SubtitleSegment?) {
        synchronized(lock) {
            if (segment != null && segment.generation != generation) return
            val translation = draftTranslation
            draft = if (segment != null && translation != null &&
                sameStart(
                    translation.startMs,
                    segment.startTimeMs,
                )
            ) {
                segment.copy(translatedText = translation.text)
            } else {
                segment
            }
            publish()
        }
    }

    /**
     * Publishes a speculative translation of the draft's sentence. Rejected when it belongs to an
     * older generation, or a newer translation of the same sentence is already there. Returns
     * whether it was taken.
     */
    fun setDraftTranslation(translation: DraftTranslation): Boolean = synchronized(lock) {
        if (translation.generation != generation) return false
        val current = draftTranslation
        if (current != null && sameStart(
                current.startMs,
                translation.startMs,
            ) &&
            current.seq >= translation.seq
        ) {
            return false
        }
        draftTranslation = translation
        draft?.let { d ->
            if (sameStart(
                    d.startTimeMs,
                    translation.startMs,
                )
            ) {
                draft = d.copy(translatedText = translation.text)
                publish()
            }
        }
        true
    }

    /**
     * Replaces the final segment with [segment]'s id, only if it is still there (a late
     * translation or skip must not bring back a segment that a re-recognition, the size limit or
     * a reset removed). Returns whether it was replaced.
     */
    fun replaceIfPresent(segment: SubtitleSegment): Boolean = synchronized(lock) {
        if (segment.generation != generation) return false
        val i = finals.indexOfFirst { it.id == segment.id }
        if (i < 0) return false
        finals[i] = segment
        publish()
        true
    }

    /** Adds or replaces (same id) a final segment. Returns false when it was stale. */
    fun upsert(segment: SubtitleSegment): Boolean = synchronized(lock) {
        if (segment.generation != generation) return false
        val i = finals.indexOfFirst { it.id == segment.id }
        if (i >= 0) {
            finals[i] = segment
        } else {
            // a new final replaces anything it overlaps from an earlier pass over the same audio
            finals.removeAll {
                it.status != SegmentStatus.PARTIAL && overlapsMostly(
                    it,
                    segment,
                )
            }
            val pos = finals.indexOfFirst { it.startTimeMs > segment.startTimeMs }.let {
                if (it <
                    0
                ) {
                    finals.size
                } else {
                    it
                }
            }
            finals.add(
                pos,
                segment,
            )
            if (finals.size > maxSegments) finals.removeAt(0)
        }
        // the draft covered these words; it is replaced by the final
        draft?.let { d ->
            if (d.startTimeMs <= segment.endTimeMs &&
                d.endTimeMs <= segment.endTimeMs
            ) {
                draft = null
            }
        }
        publish()
        true
    }

    /**
     * Forgets all but the newest [keep] final captions (memory pressure); the draft and the
     * caption on screen (the newest) stay. Returns how many were removed.
     */
    fun trimHistory(keep: Int): Int = synchronized(lock) {
        val remove = finals.size - keep.coerceAtLeast(1)
        if (remove <= 0) return@synchronized 0
        finals.subList(0, remove).clear()
        publish()
        remove
    }

    fun current(): CaptionSnapshot = _snapshot.value

    companion object {
        /**
         * tinyasr re-times the first word of a sentence slightly between partial results (for
         * example 5.84 s, then 5.80 s): a draft and its translation start "together" within this.
         */
        const val START_TOLERANCE_MS = 300L

        fun sameStart(a: Long, b: Long): Boolean = kotlin.math.abs(a - b) <= START_TOLERANCE_MS
    }

    private fun publish() {
        _snapshot.value = CaptionSnapshot(
            finals.toList(),
            draft,
            generation,
        )
    }

    private fun overlapsMostly(a: SubtitleSegment, b: SubtitleSegment): Boolean {
        val overlap = minOf(
            a.endTimeMs,
            b.endTimeMs,
        ) - maxOf(
            a.startTimeMs,
            b.startTimeMs,
        )
        val shorter = minOf(
            a.endTimeMs - a.startTimeMs,
            b.endTimeMs - b.startTimeMs,
        ).coerceAtLeast(1)
        return overlap * 2 > shorter
    }
}

/** Immutable view of the captions for the UI. */
data class CaptionSnapshot(
    val finals: List<SubtitleSegment> = emptyList(),
    val draft: SubtitleSegment? = null,
    val generation: Int = 0,
)

/**
 * Timestamp synchronizer: which caption to show at a media position. Pure function of the
 * player's position (never the wall clock), so pause, seek and any playback speed just work.
 */
object CaptionTimeline {
    /** Show a caption slightly before its first word. */
    const val LEAD_MS = 150L

    /** Keep a caption readable at least this long (media time) after it ends or arrives. */
    const val HOLD_MS = 1_800L

    /**
     * The caption with Persian text to show at [positionMs]. Segments without Persian text yet
     * (English still being recognized or translated, or a failed translation) are ignored, so the
     * previous Persian line stays for its normal time instead of being replaced by English.
     */
    fun persianAt(snapshot: CaptionSnapshot, positionMs: Long): SubtitleSegment? = visibleAt(
        CaptionSnapshot(
            finals = snapshot.finals.filter { it.persianText != null },
            draft = snapshot.draft?.takeIf { it.persianText != null },
            generation = snapshot.generation,
        ),
        positionMs,
    )

    /**
     * Why nothing Persian is shown at [positionMs] (null when a line is shown), for the log:
     * the segment that would be shown in English and what it lacks.
     */
    fun hiddenReason(snapshot: CaptionSnapshot, positionMs: Long): String? {
        if (persianAt(
                snapshot,
                positionMs,
            ) != null
        ) {
            return null
        }
        val any = visibleAt(
            snapshot,
            positionMs,
        )
            ?: return if (snapshot.finals.isEmpty() && snapshot.draft == null) {
                "no captions yet"
            } else {
                "no caption at this position"
            }
        val kind = if (any.isFinal) "final" else "draft"
        return when {
            any.status == SegmentStatus.TRANSLATION_SKIPPED -> "$kind translation skipped/failed"
            any.translatedText.isNullOrBlank() && any.isFinal -> "$kind waiting for translation"
            any.translatedText.isNullOrBlank() -> "draft not translated yet"
            else -> "$kind hidden"
        }
    }

    /**
     * The captions around [positionMs] with their media times, for the log: enough to tell a
     * clock mismatch (captions far from the player's position) from captions that only lack
     * Persian text. Example: "pos 12.3s; 4 finals, newest #7 9.1-11.8s (until 13.6s) fa; draft
     * 12.0-13.4s (until 15.2s) no-fa".
     */
    fun describe(snapshot: CaptionSnapshot, positionMs: Long): String {
        fun s(ms: Long) = "${ms / 1000}.${(kotlin.math.abs(ms) % 1000) / 100}s"
        fun seg(x: SubtitleSegment) = "${s(x.startTimeMs)}-${s(x.endTimeMs)} " +
            "(until ${s(
                maxOf(
                    x.endTimeMs,
                    x.availableAtMs,
                ) + HOLD_MS,
            )}) " +
            if (x.persianText != null) "fa" else "no-fa ${x.status}"
        val sb = StringBuilder("pos ").append(s(positionMs)).append("; ")
        val newest = snapshot.finals.lastOrNull { it.startTimeMs - LEAD_MS <= positionMs }
            ?: snapshot.finals.firstOrNull()
        sb.append(snapshot.finals.size).append(" finals")
        if (newest !=
            null
        ) {
            sb.append(", nearest #").append(newest.id).append(' ').append(seg(newest))
        }
        val draft = snapshot.draft
        sb.append("; draft ").append(if (draft == null) "none" else seg(draft))
        return sb.toString()
    }

    fun visibleAt(snapshot: CaptionSnapshot, positionMs: Long): SubtitleSegment? {
        val draft = snapshot.draft
        // the newest final whose window contains the position
        var best: SubtitleSegment? = null
        for (s in snapshot.finals) {
            if (s.startTimeMs - LEAD_MS > positionMs) break
            val until = maxOf(
                s.endTimeMs,
                s.availableAtMs,
            ) + HOLD_MS
            if (positionMs <= until) best = s
        }
        if (draft != null && draft.startTimeMs - LEAD_MS <= positionMs &&
            positionMs <= maxOf(
                draft.endTimeMs,
                draft.availableAtMs,
            ) + HOLD_MS &&
            (best == null || draft.startTimeMs >= best.endTimeMs - LEAD_MS)
        ) {
            return draft
        }
        return best
    }
}
