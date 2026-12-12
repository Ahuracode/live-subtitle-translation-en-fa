package dev.anilbeesetti.nextplayer.core.common.logs

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersistentLogWriterTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun entry(message: String, level: Char = 'I') = AppLog.Entry(
        timeMs = 0,
        level = level,
        tag = "T",
        message = message,
        thread = "test",
    )

    @Test
    fun linesAreAppendedToTheLogFile() {
        val dir = temp.newFolder()
        val writer = PersistentLogWriter(dir)
        writer.write(entry("first"))
        writer.write(entry("second"))
        assertTrue(writer.flush())

        val text = File(
            dir,
            "app-log.txt",
        ).readText()
        assertTrue(text.contains("T: first\n"))
        assertTrue(text.indexOf("first") < text.indexOf("second"))
    }

    @Test
    fun filesRotateAtTheSizeLimitAndKeepAtMostMaxFiles() {
        val dir = temp.newFolder()
        val writer = PersistentLogWriter(
            directory = dir,
            maxFileBytes = 300,
            maxFiles = 3,
        )
        repeat(100) { index -> writer.write(entry("line %03d".format(index))) }
        assertTrue(writer.flush())

        val files = writer.files()
        assertEquals(
            listOf(
                "app-log.2.txt",
                "app-log.1.txt",
                "app-log.txt",
            ),
            files.map { it.name },
        )
        files.forEach { file -> assertTrue(file.length() <= 300) }
        assertFalse(
            File(
                dir,
                "app-log.3.txt",
            ).exists(),
        )

        // oldest first: the files read in time order, ending with the newest line
        val all = files.joinToString("") { it.readText() }
        val numbers = Regex("line (\\d{3})").findAll(all).map { it.groupValues[1].toInt() }.toList()
        assertEquals(
            numbers.sorted(),
            numbers,
        )
        assertEquals(
            99,
            numbers.last(),
        )
    }

    @Test
    fun aNewWriterAppendsToTheFileOfAnEarlierRun() {
        val dir = temp.newFolder()
        PersistentLogWriter(dir).apply {
            write(entry("before restart"))
            assertTrue(flush())
        }
        PersistentLogWriter(dir).apply {
            write(entry("after restart"))
            assertTrue(flush())
        }
        val text = File(
            dir,
            "app-log.txt",
        ).readText()
        assertTrue(text.contains("before restart"))
        assertTrue(text.contains("after restart"))
    }

    @Test
    fun clearDeletesEveryFile() {
        val dir = temp.newFolder()
        val writer = PersistentLogWriter(
            dir,
            maxFileBytes = 200,
            maxFiles = 3,
        )
        repeat(50) { writer.write(entry("line $it")) }
        assertTrue(writer.clear())
        assertTrue(writer.files().isEmpty())
        writer.write(entry("after clear"))
        assertTrue(writer.flush())
        assertEquals(
            1,
            writer.files().size,
        )
    }

    @Test
    fun writeDoesNotBlockTheCallerWhileTheDiskIsSlow() {
        val dir = temp.newFolder()
        val release = CountDownLatch(1)
        val writer = PersistentLogWriter(
            directory = dir,
            queueCapacity = 16,
            beforeWrite = {
                release.await(
                    10,
                    TimeUnit.SECONDS,
                )
            },
        )
        val start = System.nanoTime()
        val accepted = (0 until 1000).count { writer.write(entry("line $it")) }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        release.countDown()

        assertTrue(
            "write() took $elapsedMs ms",
            elapsedMs < 1000,
        )
        // the queue is bounded: the overflow is dropped, not waited for
        assertTrue(accepted in 1..17)
        assertTrue(writer.flush())
        val text = File(
            dir,
            "app-log.txt",
        ).readText()
        assertTrue(text.contains("log lines dropped (log queue full)"))
    }
}
