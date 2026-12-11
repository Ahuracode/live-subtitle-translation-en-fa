package dev.anilbeesetti.nextplayer.core.livecaptions.translate

import java.io.File
import java.text.Normalizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Tokenizer of omid1989ahmadi/marian-en-fa (onnx-int8/tokenizer_source.json): a Hugging Face
 * "tokenizers" BPE model converted from SentencePiece, with
 *  - normalizer: SentencePiece nmt_nfkc charsmap (approximated here with Unicode NFKC plus the
 *    whitespace/control-character cleanup it performs), strip right, runs of 2+ spaces → "▁";
 *  - pre-tokenizer: Metaspace (replacement "▁", prepend always, split);
 *  - model: BPE with ranked merges, fused <unk>;
 *  - decoder: Metaspace.
 * Source and target share one vocabulary (vocab.json), so the same instance decodes output ids.
 */
class MarianTokenizer(
    private val vocab: Map<String, Int>,
    private val mergeRanks: Map<Long, Int>,
) {
    private val idToToken: Array<String> = Array(vocab.size) { "" }.also { arr ->
        vocab.forEach { (t, i) -> if (i in arr.indices) arr[i] = t }
    }
    private val cache = object : LinkedHashMap<String, IntArray>(
        1024,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IntArray>?) =
            size > 8192
    }

    /** Source ids for [text], truncated to [maxLength] including the closing </s>. */
    fun encode(text: String, maxLength: Int = MAX_LENGTH): IntArray {
        val out = ArrayList<Int>()
        for (word in preTokenize(normalize(text))) {
            val ids =
                synchronized(cache) { cache[word] }
                    ?: bpe(word).also { synchronized(cache) { cache[word] = it } }
            ids.forEach { out += it }
        }
        if (out.size > maxLength - 1) {
            out.subList(
                maxLength - 1,
                out.size,
            ).clear()
        }
        out += EOS_ID
        return out.toIntArray()
    }

    fun decode(ids: IntArray): String {
        val sb = StringBuilder()
        for (id in ids) {
            if (id == PAD_ID || id == EOS_ID || id == UNK_ID) continue
            sb.append(idToToken.getOrElse(id) { "" })
        }
        return sb.toString().replace(
            META,
            ' ',
        ).trim()
    }

    internal fun normalize(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in Normalizer.normalize(
            text,
            Normalizer.Form.NFKC,
        )) {
            when {
                c == '\t' || c == '\n' || c == '\r' || Character.isSpaceChar(c) -> sb.append(' ')
                Character.isISOControl(c) || c == '\u200B' || c == '\uFEFF' -> Unit
                else -> sb.append(c)
            }
        }
        return sb.toString().trimEnd().replace(
            MULTI_SPACE,
            META.toString(),
        )
    }

    internal fun preTokenize(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val replaced = META + text.replace(
            ' ',
            META,
        )
        val words = ArrayList<String>()
        var start = 0
        for (i in 1 until replaced.length) {
            if (replaced[i] == META) {
                words += replaced.substring(
                    start,
                    i,
                )
                start = i
            }
        }
        words += replaced.substring(start)
        return words
    }

    private fun bpe(word: String): IntArray {
        val symbols = ArrayList<String>()
        var i = 0
        while (i < word.length) {
            val cp = word.codePointAt(i)
            val n = Character.charCount(cp)
            symbols += word.substring(
                i,
                i + n,
            )
            i += n
        }
        while (symbols.size > 1) {
            var bestRank = Int.MAX_VALUE
            var bestIndex = -1
            for (k in 0 until symbols.size - 1) {
                val a = vocab[symbols[k]] ?: continue
                val b = vocab[symbols[k + 1]] ?: continue
                val rank = mergeRanks[
                    pairKey(
                        a,
                        b,
                    ),
                ] ?: continue
                if (rank < bestRank) {
                    bestRank = rank
                    bestIndex = k
                }
            }
            if (bestIndex < 0) break
            symbols[bestIndex] = symbols[bestIndex] + symbols[bestIndex + 1]
            symbols.removeAt(bestIndex + 1)
        }
        val ids = ArrayList<Int>(symbols.size)
        for (s in symbols) {
            val id = vocab[s]
            if (id != null) {
                ids += id
            } else if (ids.lastOrNull() != UNK_ID) { // fuse_unk
                ids += UNK_ID
            }
        }
        return ids.toIntArray()
    }

    companion object {
        const val PAD_ID = 0
        const val UNK_ID = 1
        const val EOS_ID = 2
        const val MAX_LENGTH = 128
        private const val META = '\u2581'
        private val MULTI_SPACE = Regex(" {2,}")

        private fun pairKey(a: Int, b: Int): Long =
            (a.toLong() shl 32) or (b.toLong() and 0xffffffffL)

        /** Loads tokenizer_source.json (vocab and merges). */
        fun load(tokenizerJson: File): MarianTokenizer {
            val root = Json.parseToJsonElement(tokenizerJson.readText()).jsonObject
            val model = root.getValue("model").jsonObject
            require(model["type"]?.jsonPrimitive?.content == "BPE") { "expected a BPE tokenizer" }
            val vocabJson = model.getValue("vocab") as JsonObject
            val vocab = HashMap<String, Int>(vocabJson.size * 2)
            vocabJson.forEach { (k, v) -> vocab[k] = v.jsonPrimitive.int }
            val merges = model.getValue("merges") as JsonArray
            val ranks = HashMap<Long, Int>(merges.size * 2)
            merges.forEachIndexed { rank, m ->
                val (a, b) = when {
                    m is JsonArray -> m[0].jsonPrimitive.content to m[1].jsonPrimitive.content

                    else -> m.jsonPrimitive.content.split(
                        ' ',
                        limit = 2,
                    ).let { it[0] to it[1] }
                }
                val ia = vocab[a]
                val ib = vocab[b]
                if (ia != null && ib != null) {
                    ranks.putIfAbsent(
                        pairKey(
                            ia,
                            ib,
                        ),
                        rank,
                    )
                }
            }
            return MarianTokenizer(
                vocab,
                ranks,
            )
        }
    }
}
