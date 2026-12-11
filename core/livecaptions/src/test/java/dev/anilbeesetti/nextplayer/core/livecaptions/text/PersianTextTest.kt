package dev.anilbeesetti.nextplayer.core.livecaptions.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersianTextTest {
    @Test
    fun replacesArabicLettersAndFixesSpacedTimes() {
        assertEquals(
            "فردا ساعت 7:30 توی ایستگاه",
            PersianText.normalize("فردا ساعت 7: 30 توي ايستگاه"),
        )
        assertEquals(
            "کلیدا",
            PersianText.normalize("كليدا"),
        )
    }

    @Test
    fun isolatesLeftToRightRuns() {
        val shown = PersianText.forDisplay("ما با PyTorch مدل را ساختیم.")
        assertEquals(
            "ما با \u2066PyTorch\u2069 مدل را ساختیم.",
            shown,
        )
        // a number with its separator stays one isolated run, trailing period stays outside
        assertEquals(
            "ساعت \u20667:30\u2069.",
            PersianText.forDisplay("ساعت 7:30."),
        )
        assertEquals(
            "قیمت \u206615%\u2069 بیشتر شد",
            PersianText.forDisplay("قیمت 15% بیشتر شد"),
        )
    }

    @Test
    fun detectsPersianScript() {
        assertTrue(PersianText.isMostlyPersian("سلام، امروز چطوری؟"))
        assertFalse(PersianText.isMostlyPersian("Hello there"))
    }
}
