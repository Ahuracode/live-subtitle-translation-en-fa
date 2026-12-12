package dev.anilbeesetti.nextplayer.core.livecaptions.asr

import dev.anilbeesetti.nextplayer.core.livecaptions.NativeLibraries
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Which cores the recognition thread is pinned to (tinyasr_jni.cpp), from cpu_capacity values. */
class RecognitionCoresTest {
    @Before
    fun native() {
        assumeTrue(
            System.getProperty("livecaptions.native.dir") != null && NativeLibraries.loadAsr(),
        )
    }

    private fun select(vararg capacities: Int) = TinyAsrEngine.selectRecognitionCores(capacities)

    @Test
    fun aBigClusterOfSeveralCoresIsUsedAlone() {
        // 4 little + 4 big (e.g. Snapdragon 865 class without a separate prime core)
        assertEquals(
            listOf(
                4,
                5,
                6,
                7,
            ),
            select(
                400,
                400,
                400,
                400,
                1024,
                1024,
                1024,
                1024,
            ),
        )
        // 2 + 6
        assertEquals(
            listOf(
                6,
                7,
            ),
            select(
                450,
                450,
                450,
                450,
                450,
                450,
                1024,
                1024,
            ),
        )
    }

    @Test
    fun aSinglePrimeCoreGetsTheNextClusterButNeverTheLittleCores() {
        // 1+3+4 (one prime core): alone it got one thread and no room to move off a busy core
        assertEquals(
            listOf(
                4,
                5,
                6,
                7,
            ),
            select(
                325,
                325,
                325,
                325,
                870,
                870,
                870,
                1024,
            ),
        )
        // 1+2+2+3 with two mid clusters
        assertEquals(
            listOf(
                3,
                4,
                5,
                6,
                7,
            ),
            select(
                400,
                400,
                400,
                700,
                700,
                800,
                800,
                1024,
            ),
        )
    }

    @Test
    fun unknownCapacitiesSelectNothing() {
        assertEquals(
            emptyList<Int>(),
            select(),
        )
        assertEquals(
            emptyList<Int>(),
            select(
                0,
                0,
            ),
        )
        assertEquals(
            listOf(
                0,
                1,
            ),
            select(
                1024,
                1024,
            ),
        )
    }
}
