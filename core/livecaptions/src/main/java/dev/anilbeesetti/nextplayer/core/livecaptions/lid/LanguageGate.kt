package dev.anilbeesetti.nextplayer.core.livecaptions.lid

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage

/**
 * Turns per-window language probabilities into a stable language decision.
 *
 * - Windows shorter than [minSpeechMs] are ignored: a few short words are not reliable evidence.
 * - The first decision needs [initialThreshold].
 * - Switching away from the current language needs [switchThreshold] in [confirmations]
 *   consecutive windows (or [instantSwitchThreshold] once), so mixed or noisy speech does not
 *   flip captions back and forth.
 *
 * Pure logic, no threading; owned by the recognition thread.
 */
class LanguageGate(
    private val minSpeechMs: Long = 1_500,
    private val initialThreshold: Float = 0.55f,
    private val switchThreshold: Float = 0.70f,
    private val instantSwitchThreshold: Float = 0.92f,
    private val confirmations: Int = 2,
) {
    var current: CaptionLanguage? = null
        private set

    /** Smoothed confidence of [current]. */
    var confidence: Float = 0f
        private set

    private var pending: CaptionLanguage? = null
    private var pendingCount = 0

    fun reset() {
        current = null
        confidence = 0f
        pending = null
        pendingCount = 0
    }

    /**
     * Feeds one window's probabilities (language code to probability, as from tinylid).
     * Returns true when [current] changed.
     */
    fun onWindow(probabilities: Map<String, Float>, speechMs: Long): Boolean {
        if (speechMs < minSpeechMs || probabilities.isEmpty()) return false
        val (candidate, p) = classify(probabilities)
        val previous = current
        when {
            previous == null -> if (p >= initialThreshold) adopt(candidate, p)
            candidate == previous -> {
                confidence = 0.7f * confidence + 0.3f * p
                pending = null
                pendingCount = 0
            }
            p >= instantSwitchThreshold -> adopt(candidate, p)
            p >= switchThreshold -> {
                if (pending == candidate) pendingCount++ else {
                    pending = candidate
                    pendingCount = 1
                }
                if (pendingCount >= confirmations) adopt(candidate, p)
            }
            else -> {
                pending = null
                pendingCount = 0
            }
        }
        return current != previous
    }

    private fun adopt(language: CaptionLanguage, p: Float) {
        current = language
        confidence = p
        pending = null
        pendingCount = 0
    }

    companion object {
        /** English, Persian, or UNKNOWN with the summed probability of every other language. */
        fun classify(probabilities: Map<String, Float>): Pair<CaptionLanguage, Float> {
            var en = 0f
            var fa = 0f
            var other = 0f
            for ((code, p) in probabilities) {
                when (CaptionLanguage.fromCode(code)) {
                    CaptionLanguage.ENGLISH -> en += p
                    CaptionLanguage.PERSIAN -> fa += p
                    CaptionLanguage.UNKNOWN -> if (code != "nospeech") other += p
                }
            }
            return when {
                en >= fa && en >= other -> CaptionLanguage.ENGLISH to en
                fa >= other -> CaptionLanguage.PERSIAN to fa
                else -> CaptionLanguage.UNKNOWN to other
            }
        }
    }
}
