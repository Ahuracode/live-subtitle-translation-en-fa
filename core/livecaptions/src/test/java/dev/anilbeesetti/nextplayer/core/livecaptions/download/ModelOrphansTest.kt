package dev.anilbeesetti.nextplayer.core.livecaptions.download

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelOrphansTest {
    @Test
    fun filesOfRemovedModelsAreDeletedAndCatalogFilesKept() {
        val root = Files.createTempDirectory("models").toFile()
        try {
            val manager = ModelManager(root)
            val dir = manager.modelsDir.apply { mkdirs() }
            val lid = File(
                dir,
                "tinylid.bin",
            ).apply { writeText("x") }
            val lidMarker = File(
                dir,
                "tinylid.bin.verified",
            ).apply { writeText("y") }
            val asr = manager.file(ModelCatalog.ASR).apply { writeText("partial asr") }
            val asrPart = File(asr.path + ".part").apply { writeText("p") }
            val marian = manager.file(ModelCatalog.MARIAN_FILES.first()).apply {
                parentFile!!.mkdirs()
                writeText("m")
            }
            val deleted = manager.deleteOrphans()
            assertEquals(
                setOf(
                    "tinylid.bin",
                    "tinylid.bin.verified",
                ),
                deleted.toSet(),
            )
            assertFalse(lid.exists() || lidMarker.exists())
            assertTrue(asr.exists() && asrPart.exists() && marian.exists())
            assertTrue(manager.describe().first().contains("wrong size"))
        } finally {
            root.deleteRecursively()
        }
    }
}
