package dev.anilbeesetti.nextplayer.core.livecaptions.translate

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs the real Marian en-fa ONNX model when its files are available:
 *   -Dlivecaptions.marian.dir=/path/to/onnx-int8
 * and compares token ids with reference.jsonl produced by Hugging Face tokenizers +
 * ONNX Runtime in Python (core/livecaptions/tools/marian_reference.py).
 */
class MarianTranslatorIntegrationTest {
    private val dir = System.getProperty("livecaptions.marian.dir")?.let(::File)

    private fun references() = javaClass.getResource("/marian_reference.jsonl")!!.readText().lines()
        .filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }

    @Test
    fun tokenizerMatchesHuggingFace() {
        assumeTrue(dir?.isDirectory == true)
        val tokenizer = MarianTokenizer.load(
            File(
                dir,
                MarianTranslator.TOKENIZER,
            ),
        )
        for (ref in references()) {
            val en = ref["en"]!!.jsonPrimitive.content
            val expected = ref["src_ids"]!!.jsonArray.map { it.jsonPrimitive.int }.toIntArray()
            assertArrayEquals(
                en,
                expected,
                tokenizer.encode(en),
            )
        }
    }

    @Test
    fun greedyTranslationMatchesPythonReference() {
        assumeTrue(dir?.isDirectory == true)
        MarianTranslator.load(
            dir!!,
            threads = 2,
        ).use { t ->
            var matches = 0
            val refs = references()
            for (ref in refs) {
                val en = ref["en"]!!.jsonPrimitive.content
                val expected = ref["fa"]!!.jsonPrimitive.content
                val started = System.nanoTime()
                val got = t.translate(en)
                val ms = (System.nanoTime() - started) / 1e6
                println(
                    "MT %.1f ms | %s | %s".format(
                        ms,
                        en,
                        got,
                    ),
                )
                if (got == expected) matches++
            }
            assertEquals(
                "greedy output should equal the Python reference",
                refs.size,
                matches,
            )
        }
    }
}
