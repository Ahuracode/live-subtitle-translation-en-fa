package dev.anilbeesetti.nextplayer.core.livecaptions.lid

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanguageGateTest {
    private val en = mapOf(
        "en" to 0.9f,
        "fa" to 0.05f,
        "de" to 0.05f,
    )
    private val fa = mapOf(
        "en" to 0.1f,
        "fa" to 0.85f,
        "ar" to 0.05f,
    )

    @Test
    fun ignoresShortWindows() {
        val gate = LanguageGate()
        gate.onWindow(
            en,
            speechMs = 500,
        )
        assertNull(gate.current)
    }

    @Test
    fun needsConfirmationToSwitch() {
        val gate = LanguageGate()
        gate.onWindow(
            en,
            3_000,
        )
        assertEquals(
            CaptionLanguage.ENGLISH,
            gate.current,
        )
        gate.onWindow(
            fa,
            3_000,
        )
        assertEquals(
            CaptionLanguage.ENGLISH,
            gate.current,
        ) // one window is not enough
        gate.onWindow(
            fa,
            3_000,
        )
        assertEquals(
            CaptionLanguage.PERSIAN,
            gate.current,
        )
    }

    @Test
    fun interruptedEvidenceResetsTheSwitch() {
        val gate = LanguageGate()
        gate.onWindow(
            en,
            3_000,
        )
        gate.onWindow(
            fa,
            3_000,
        )
        gate.onWindow(
            en,
            3_000,
        )
        gate.onWindow(
            fa,
            3_000,
        )
        assertEquals(
            CaptionLanguage.ENGLISH,
            gate.current,
        )
    }

    @Test
    fun veryConfidentWindowSwitchesAtOnce() {
        val gate = LanguageGate()
        gate.onWindow(
            en,
            3_000,
        )
        gate.onWindow(
            mapOf(
                "fa" to 0.97f,
                "en" to 0.03f,
            ),
            3_000,
        )
        assertEquals(
            CaptionLanguage.PERSIAN,
            gate.current,
        )
    }

    @Test
    fun otherLanguagesAddUpToUnknown() {
        val (lang, p) = LanguageGate.classify(
            mapOf(
                "de" to 0.4f,
                "nl" to 0.35f,
                "en" to 0.25f,
            ),
        )
        assertEquals(
            CaptionLanguage.UNKNOWN,
            lang,
        )
        assertEquals(
            0.75f,
            p,
            1e-6f,
        )
    }

    @Test
    fun noSpeechIsRemovedAndTheRestRenormalized() {
        val (language, p) = LanguageGate.classify(
            mapOf(
                "nospeech" to 0.5f,
                "en" to 0.4f,
                "fa" to 0.1f,
            ),
        )
        assertEquals(
            CaptionLanguage.ENGLISH,
            language,
        )
        assertEquals(
            0.8f,
            p,
            1e-5f,
        )
    }

    @Test
    fun mostlySilentWindowIsNoEvidence() {
        val probs = mapOf(
            "nospeech" to 0.9f,
            "es" to 0.1f,
        )
        assertEquals(
            CaptionLanguage.UNKNOWN to 0f,
            LanguageGate.classify(probs),
        )
        val gate = LanguageGate()
        gate.onWindow(
            probs,
            3_000,
        )
        assertNull(gate.current)
    }
}
