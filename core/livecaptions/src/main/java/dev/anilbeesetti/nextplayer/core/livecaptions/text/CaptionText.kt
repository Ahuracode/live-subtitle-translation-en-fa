package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord

/** Joins recognized words into display text, honoring tinyasr's "join" flag. */
fun List<CaptionWord>.joinToCaptionText(): String {
    val sb = StringBuilder()
    for (w in this) {
        val t = w.text
        if (t == "\n" || t == "\n\n") {
            if (sb.isNotEmpty()) sb.append(' ')
            continue
        }
        if (sb.isNotEmpty() && !w.join && !sb.endsWith(' ')) sb.append(' ')
        sb.append(t)
    }
    return sb.toString().trim()
}

/** Lowercase, letters and digits only: for comparing words across overlapping chunks. */
internal fun normalizeWord(text: String): String =
    text.lowercase().filter { it.isLetterOrDigit() }
