package dev.anilbeesetti.nextplayer.core.livecaptions.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrEventParserTest {
    @Test
    fun parsesEveryEventType() {
        val events = AsrEventParser.parse(
            """[{"type":"commit","words":[{"text":"Hello,","start":0.52,"end":0.9},{"text":"world","start":1.0,"end":1.3,"join":true}]},
               {"type":"partial","open":[{"text":"how","start":1.5,"end":1.7}],"tail":[{"text":"are...","start":1.8,"end":2.0}]},
               {"type":"language","lang":"fa"},{"type":"eou","at":3.1,"p":0.93},{"type":"future"}]""",
        )
        assertEquals(
            4,
            events.size,
        )
        val commit = events[0] as AsrEvent.Commit
        assertEquals(
            AsrWord(
                "Hello,",
                0.52,
                0.9,
            ),
            commit.words[0],
        )
        assertTrue(commit.words[1].join)
        assertEquals(
            listOf(
                "how",
                "are...",
            ),
            (events[1] as AsrEvent.Partial).words.map { it.text },
        )
        assertEquals(
            "fa",
            (events[2] as AsrEvent.Language).lang,
        )
        assertEquals(
            0.93,
            (events[3] as AsrEvent.EndOfTurn).p,
            1e-9,
        )
    }

    @Test
    fun emptyInputIsNoEvents() {
        assertEquals(
            0,
            AsrEventParser.parse("[]").size,
        )
        assertEquals(
            0,
            AsrEventParser.parse(ByteArray(0)).size,
        )
    }

    @Test
    fun decodesPersianUtf8() {
        val json = """[{"type":"commit","words":[{"text":"سلام","start":0.1,"end":0.4}]}]"""
        val bytes = json.toByteArray(Charsets.UTF_8)
        assertEquals(
            "سلام",
            (AsrEventParser.parse(bytes)[0] as AsrEvent.Commit).words[0].text,
        )
    }

    @Test
    fun malformedOutputNeverThrows() {
        assertTrue(AsrEventParser.parse("[{\"type\":\"commit\",").isEmpty())
        assertTrue(AsrEventParser.parse("not json").isEmpty())
        assertTrue(AsrEventParser.parse("{}").isEmpty())
        // a bad event is dropped, the good one next to it is kept
        val events = AsrEventParser.parse(
            """[{"type":"language","lang":{"x":1}},{"type":"eou","at":1.0,"p":0.9}]""",
        )
        assertEquals(
            1,
            events.size,
        )
        assertTrue(events.single() is AsrEvent.EndOfTurn)
    }
}
