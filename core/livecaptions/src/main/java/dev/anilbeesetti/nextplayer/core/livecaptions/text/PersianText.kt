package dev.anilbeesetti.nextplayer.core.livecaptions.text

/**
 * Prepares Persian text for right-to-left display.
 *
 * - Arabic code points the translation model often emits are replaced by their Persian forms
 *   (ي→ی, ك→ک, ى→ی), so the system font shapes them as Persian readers expect.
 * - Spacing the tokenizer adds inside numbers and times ("7: 30", "3. 5") is removed.
 * - Every left-to-right run (Latin words, digits with their separators, e.g. "PyTorch",
 *   "7:30", "2019", "15%") is wrapped in Unicode directional isolates (LRI … PDI), so the bidi
 *   algorithm cannot move neighbouring Persian punctuation or reorder the run's parts.
 */
object PersianText {
    private const val LRI = '\u2066'
    private const val PDI = '\u2069'

    private val SPACED_NUMBER = Regex("""(\d)\s*([:.,/])\s+(\d)""")
    private val LTR_RUN = Regex(
        """[A-Za-z0-9][A-Za-z0-9_.:,/%+\-'&@#]*(?:\s+[A-Za-z0-9][A-Za-z0-9_.:,/%+\-'&@#]*)*""",
    )

    fun normalize(text: String): String {
        var s = text
            .replace(
                '\u064A',
                '\u06CC',
            ) // ARABIC LETTER YEH
            .replace(
                '\u0649',
                '\u06CC',
            ) // ARABIC LETTER ALEF MAKSURA
            .replace(
                '\u0643',
                '\u06A9',
            ) // ARABIC LETTER KAF
        s = SPACED_NUMBER.replace(s) { m -> m.groupValues[1] + m.groupValues[2] + m.groupValues[3] }
        return s.replace(
            Regex("""\s{2,}"""),
            " ",
        ).trim()
    }

    /** [normalize] plus directional isolation of left-to-right runs. */
    fun forDisplay(text: String): String {
        val s = normalize(text)
        if (s.none { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }) return s
        return LTR_RUN.replace(s) { m ->
            // keep trailing sentence punctuation outside the isolate: it belongs to the RTL sentence
            val run = m.value
            val core = run.trimEnd(
                '.',
                ',',
                ':',
                '-',
            )
            LRI + core + PDI + run.substring(core.length)
        }
    }

    /** True if the text is mostly in Arabic script (used to avoid re-translating Persian). */
    fun isMostlyPersian(text: String): Boolean {
        var rtl = 0
        var ltr = 0
        for (c in text) {
            when {
                c in '\u0600'..'\u06FF' ||
                    c in '\uFB50'..'\uFDFF' ||
                    c in '\uFE70'..'\uFEFF' -> rtl++

                c.isLetter() -> ltr++
            }
        }
        return rtl > ltr
    }
}
