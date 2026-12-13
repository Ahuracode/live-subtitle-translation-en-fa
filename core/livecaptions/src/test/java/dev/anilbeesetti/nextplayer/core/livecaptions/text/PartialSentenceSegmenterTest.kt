package dev.anilbeesetti.nextplayer.core.livecaptions.text

import dev.anilbeesetti.nextplayer.core.livecaptions.model.CaptionWord
import dev.anilbeesetti.nextplayer.core.livecaptions.text.PartialSentenceSegmenter.Companion.joinToText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PartialSentenceSegmenterTest {
    /** Words "w<i>" every [stepMs] (300 ms long) from [fromMs]; [punct] marks some of them. */
    private fun words(n: Int, fromMs: Long = 0, stepMs: Long = 350, first: Int = 0, punct: Map<Int, String> = emptyMap()) =
        (0 until n).map { k ->
            val i = first + k
            CaptionWord("w$i${punct[i] ?: ""}", fromMs + k * stepMs, fromMs + k * stepMs + 300)
        }

    private fun allWords(s: PartialSentenceSegmenter) = s.segments.flatMap { it.words }

    @Test
    fun aShortUtteranceWaitsForAPauseThenFlushes() {
        val s = PartialSentenceSegmenter()
        val w = words(4)
        assertTrue("4 words and no pause yet: no segment", s.update(w, processedMs = w.last().endMs + 100).isEmpty())
        val out = s.update(w, processedMs = w.last().endMs + 600)
        assertEquals(1, out.size)
        assertEquals("w0 w1 w2 w3", out[0].text)
    }

    @Test
    fun longContinuousSpeechIsCutIntoSegmentsOfAtMostMaxWords() {
        val s = PartialSentenceSegmenter(maxWords = 14)
        val w = words(40, stepMs = 300)
        val out = s.update(w)
        assertTrue(out.isNotEmpty())
        assertTrue(out.all { it.words.size in 1..14 })
        // whole segments only: every word once, in order, nothing duplicated or lost
        val covered = allWords(s)
        assertEquals(w.subList(0, covered.size), covered)
    }

    @Test
    fun theWindowClosesASegmentInSlowSpeech() {
        val s = PartialSentenceSegmenter(windowMs = 4_500, maxWords = 14)
        // 1 word every 450 ms (gaps 150 ms, under the pause): 4.5 s after 10 words
        val out = s.update(words(11, stepMs = 450))
        assertEquals(1, out.size)
        assertTrue(out[0].endMs - out[0].startMs <= 4_800)
    }

    @Test
    fun punctuationFlushesEarly() {
        val s = PartialSentenceSegmenter()
        val out = s.update(words(6, punct = mapOf(2 to ".")))
        assertEquals(listOf("w0 w1 w2."), out.map { it.text })
    }

    @Test
    fun aClauseMarkFlushesOnceTheSegmentIsLongEnough() {
        val s = PartialSentenceSegmenter(minWords = 8)
        assertTrue(s.update(words(6, punct = mapOf(3 to ","))).isEmpty())
        val out = s.update(words(12, punct = mapOf(3 to ",", 8 to ",")))
        assertEquals("w0 w1 w2 w3, w4 w5 w6 w7 w8,", out.single().text)
    }

    @Test
    fun aPauseBetweenWordsFlushes() {
        val s = PartialSentenceSegmenter(pauseMs = 500)
        val w = words(4) + words(3, fromMs = 4 * 350 + 800, first = 4)
        val out = s.update(w)
        assertEquals("w0 w1 w2 w3", out.first().text)
    }

    @Test
    fun theMaximumIsConfigurable() {
        for (max in listOf(5, 10, 14)) {
            val s = PartialSentenceSegmenter(minWords = minOf(8, max), targetWords = max, maxWords = max)
            s.update(words(50, stepMs = 300))
            assertTrue("max $max", s.segments.all { it.words.size <= max })
        }
    }

    @Test
    fun emptyAndRepeatedPartialsChangeNothing() {
        val s = PartialSentenceSegmenter()
        assertTrue(s.update(emptyList()).isEmpty())
        val w = words(5, punct = mapOf(4 to "."))
        assertEquals(1, s.update(w).size)
        assertTrue("the same words again: nothing new", s.update(w).isEmpty())
        assertTrue(s.update(w + w).isEmpty())
        assertEquals(1, s.segments.size)
    }

    @Test
    fun outOfOrderAndDuplicatedWordsAreSortedAndDeduplicated() {
        val s = PartialSentenceSegmenter()
        val w = words(5, punct = mapOf(4 to "."))
        val out = s.update(w.reversed() + w[2])
        assertEquals("w0 w1 w2 w3 w4.", out.single().text)
        assertTrue(s.duplicatesDropped >= 1)
    }

    @Test
    fun aRevisedSegmentIsEmittedAgainWithAHigherVersion() {
        val s = PartialSentenceSegmenter()
        val w = words(5, punct = mapOf(4 to "."))
        val first = s.update(w).single()
        val revised = w.toMutableList().also { it[1] = it[1].copy(text = "wx") }
        val again = s.update(revised).single()
        assertEquals(first.id, again.id)
        assertEquals(2, again.version)
        assertEquals("w0 wx w2 w3 w4.", again.text)
        assertEquals(1, s.revisions)
    }

    @Test
    fun aFinalCoveringASegmentReplacesIt() {
        val s = PartialSentenceSegmenter()
        val w = words(5, punct = mapOf(4 to "."))
        s.update(w)
        val rec = s.reconcile(w)
        assertEquals(1, rec.covered.size)
        assertTrue("same words: its translation can be reused", rec.exact)
        assertTrue(s.segments.isEmpty())
    }

    @Test
    fun aCorrectedFinalIsNotExact() {
        val s = PartialSentenceSegmenter()
        val w = words(5, punct = mapOf(4 to "."))
        s.update(w)
        val corrected = w.toMutableList().also { it[0] = it[0].copy(text = "And") }
        val rec = s.reconcile(corrected)
        assertEquals(1, rec.covered.size)
        assertEquals(false, rec.exact)
    }

    @Test
    fun noWordIsLostOrDuplicatedAcrossPartialsAndFinals() {
        val s = PartialSentenceSegmenter(minWords = 4, targetWords = 6, maxWords = 6)
        val all = words(30, stepMs = 300, punct = mapOf(9 to ".", 19 to "."))
        // the recognizer's stable words grow, finals take the first sentence away
        val emitted = ArrayList<String>()
        var finalFrom = 0
        for (n in 1..30) {
            if (n == 12) {
                val fin = all.subList(0, 10)
                s.reconcile(fin)
                finalFrom = 10
            }
            s.update(all.subList(finalFrom, n))
        }
        for (seg in s.segments) emitted += seg.words.map { it.text }
        // segments are in order, never overlap, and only hold words after the final
        val starts = s.segments.flatMap { it.words }.map { it.startMs }
        assertEquals(starts.sorted(), starts)
        assertEquals(starts.distinct(), starts)
        assertTrue(s.segments.flatMap { it.words }.all { it.startMs >= all[10].startMs })
        assertEquals(
            all.subList(10, 10 + emitted.size).map { it.text },
            emitted,
        )
    }

    @Test
    fun joinedWordsKeepTheirSpacing() {
        val w = listOf(CaptionWord("don", 0, 100), CaptionWord("'t", 100, 200, join = true), CaptionWord("go", 300, 400))
        assertEquals("don't go", w.joinToText())
    }
}
