package dev.anilbeesetti.nextplayer.core.livecaptions.asr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A word from tinyasr, timed in seconds since the start of its session's audio. */
data class AsrWord(val text: String, val start: Double, val end: Double, val join: Boolean = false)

/** Events of tinyasr_session_push / tinyasr_session_finish (see tinyasr.h). */
sealed interface AsrEvent {
    /** Final words, appended to the session's committed text. */
    data class Commit(val words: List<AsrWord>) : AsrEvent

    /** At finish with tinypar: replaces all committed words (not used: no paragraph model). */
    data class Replace(val words: List<AsrWord>) : AsrEvent

    /** Not-yet-final words; each partial replaces the previous one. */
    data class Partial(val open: List<AsrWord>, val tail: List<AsrWord>) : AsrEvent {
        val words: List<AsrWord> get() = open + tail
    }

    /** With several languages: the recognizer switched to [lang]. */
    data class Language(val lang: String) : AsrEvent

    /** End-of-turn head at a pause: [p] > 0.5 means the sentence ended. */
    data class EndOfTurn(val at: Double, val p: Double) : AsrEvent
}

object AsrEventParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(bytes: ByteArray?): List<AsrEvent> =
        if (bytes == null || bytes.isEmpty()) emptyList() else parse(bytes.toString(Charsets.UTF_8))

    /**
     * Never throws: malformed JSON gives no events, a malformed event is dropped on its own, so a
     * bad result from the library cannot stop recognition.
     */
    fun parse(text: String): List<AsrEvent> {
        if (text.isBlank()) return emptyList()
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonArray
            ?: return emptyList()
        return root.mapNotNull { element -> runCatching { event(element) }.getOrNull() }
    }

    private fun event(element: kotlinx.serialization.json.JsonElement): AsrEvent? {
        val obj = element as? JsonObject ?: return null
        return when (obj["type"]?.jsonPrimitive?.content) {
            "commit" -> AsrEvent.Commit(words(obj["words"]))

            "replace" -> AsrEvent.Replace(words(obj["words"]))

            "partial" -> AsrEvent.Partial(
                words(obj["open"]),
                words(obj["tail"]),
            )

            "language" -> obj["lang"]?.jsonPrimitive?.content?.let { AsrEvent.Language(it) }

            "eou" -> AsrEvent.EndOfTurn(
                at = obj["at"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                p = obj["p"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            )

            else -> null
        }
    }

    private fun words(element: kotlinx.serialization.json.JsonElement?): List<AsrWord> {
        val array = element?.let { runCatching { it.jsonArray }.getOrNull() } ?: return emptyList()
        return array.mapNotNull { w ->
            val o = runCatching { w.jsonObject }.getOrNull() ?: return@mapNotNull null
            val text = o["text"]?.jsonPrimitive?.content ?: return@mapNotNull null
            AsrWord(
                text = text,
                start = o["start"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                end = o["end"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                join = o["join"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }
    }
}
