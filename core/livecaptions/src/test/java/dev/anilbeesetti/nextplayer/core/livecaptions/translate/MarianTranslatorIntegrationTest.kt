package dev.anilbeesetti.nextplayer.core.livecaptions.translate

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
                assertTrue(
                    "empty translation for: $en",
                    got.isNotBlank(),
                )
                assertTrue(
                    "no Persian script in: $got",
                    got.any { it in '\u0600'..'\u06FF' },
                )
                if (got == expected) matches++
            }
            // The reference was produced on aarch64. The int8 (dynamically quantized) Marian
            // model uses different integer kernels on x86 (AVX2/VNNI u8s8 saturation), so
            // greedy decoding legitimately diverges there. Require an exact match on aarch64
            // and a sanity floor elsewhere.
            val arch = System.getProperty("os.arch").orEmpty()
            if (arch == "aarch64" || arch == "arm64") {
                assertEquals(
                    "greedy output should equal the Python reference",
                    refs.size,
                    matches,
                )
            } else {
                println("MT exact matches on $arch: $matches/${refs.size}")
                assertTrue(
                    "too few exact matches on $arch: $matches/${refs.size}",
                    matches * 3 >= refs.size,
                )
            }
        }
    }
}
