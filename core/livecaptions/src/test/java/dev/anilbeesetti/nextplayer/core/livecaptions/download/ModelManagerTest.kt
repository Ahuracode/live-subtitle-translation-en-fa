package dev.anilbeesetti.nextplayer.core.livecaptions.download

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ModelManagerTest {
    private fun sha(b: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private val raw = "tiny model".toByteArray()
    private val gz = ByteArrayOutputStream().also { o ->
        GZIPOutputStream(o).use { it.write(raw) }
    }.toByteArray()
    private val compressed = ModelFile(
        group = ModelGroup.SPEECH,
        url = "https://upstream.example/models/m.bin.gz",
        fileName = "m.bin",
        downloadBytes = gz.size.toLong(),
        downloadSha256 = sha(gz),
        gzip = true,
        installedBytes = raw.size.toLong(),
        installedSha256 = sha(raw),
    )
    private val plain = ModelFile(
        group = ModelGroup.TRANSLATION,
        url = "https://upstream.example/marian/t.json",
        fileName = "marian-en-fa/t.json",
        downloadBytes = raw.size.toLong(),
        downloadSha256 = sha(raw),
        gzip = false,
        installedBytes = raw.size.toLong(),
        installedSha256 = sha(raw),
    )

    private fun dir(): File = Files.createTempDirectory("models").toFile()

    @Test
    fun mirrorKeepsTheModelsLayout() {
        val m = ModelManager(
            dir(),
            listOf(
                compressed,
                plain,
            ),
        )
        assertEquals(
            compressed.url,
            m.urlFor(compressed),
        )
        m.mirrorBaseUrl = "https://mirror.example/lc/ "
        assertEquals(
            "https://mirror.example/lc/m.bin.gz",
            m.urlFor(compressed),
        )
        assertEquals(
            "https://mirror.example/lc/marian-en-fa/t.json",
            m.urlFor(plain),
        )
    }

    @Test
    fun downloadsFromTheMirrorAndVerifies() {
        val requested = ArrayList<String>()
        val m = ModelManager(
            dir(),
            listOf(compressed),
            openConnection = { url ->
                requested += url.toString()
                object : HttpURLConnection(url) {
                    override fun getResponseCode() = HTTP_OK
                    override fun getInputStream() = ByteArrayInputStream(gz)
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                }
            },
        )
        m.mirrorBaseUrl = "https://mirror.example"
        m.downloadMissing({ _, _ -> })
        assertEquals(
            listOf("https://mirror.example/m.bin.gz"),
            requested,
        )
        assertTrue(m.isInstalled(compressed))
        assertFalse(File(m.file(compressed).path + ".part").exists())
    }

    @Test
    fun refusesToStartWithoutEnoughStorage() {
        val m = ModelManager(
            dir(),
            listOf(compressed),
            openConnection = {
                fail("must not download")
                throw IOException()
            },
            usableSpace = { 10L },
        )
        try {
            m.downloadMissing({ _, _ -> })
            fail("expected InsufficientSpaceException")
        } catch (e: ModelManager.InsufficientSpaceException) {
            assertTrue(e.neededBytes > e.availableBytes)
        }
    }

    @Test
    fun importsMatchingFilesAndRejectsOthers() {
        val m = ModelManager(
            dir(),
            listOf(
                compressed,
                plain,
            ),
        )
        val result = m.import(
            listOf(
                ModelManager.ImportCandidate("m.bin.gz") { ByteArrayInputStream(gz) },
                ModelManager.ImportCandidate("t.json") {
                    ByteArrayInputStream("tampered".toByteArray())
                },
                ModelManager.ImportCandidate("unrelated.txt") { ByteArrayInputStream(raw) },
            ),
        )
        assertEquals(
            listOf("m.bin.gz"),
            result.imported,
        )
        assertEquals(
            listOf("t.json"),
            result.failed,
        )
        assertEquals(
            1,
            result.stillMissing,
        )
        assertTrue(m.isInstalled(compressed))
        assertFalse(m.isInstalled(plain))
        assertFalse(File(m.file(plain).path + ".import").exists())
        // the uncompressed form is accepted too
        val again = m.import(
            listOf(
                ModelManager.ImportCandidate("t.json") {
                    ByteArrayInputStream(raw)
                },
            ),
        )
        assertEquals(
            0,
            again.stillMissing,
        )
    }

    /**
     * A connection that delivers [first] bytes and then blocks in read() until it is
     * disconnected, like a stalled network. Records the Range header of each request.
     */
    private class StallingConnection(
        url: URL,
        private val body: ByteArray,
        private val first: Int,
    ) : HttpURLConnection(url) {
        val readBlocked = java.util.concurrent.CountDownLatch(1)
        private val disconnected = java.util.concurrent.CountDownLatch(1)

        override fun getResponseCode() = HTTP_OK
        override fun connect() {}
        override fun disconnect() = disconnected.countDown()
        override fun usingProxy() = false
        override fun getInputStream() = object : java.io.InputStream() {
            var pos = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos < first) {
                    val n = minOf(
                        len,
                        first - pos,
                    )
                    System.arraycopy(
                        body,
                        pos,
                        b,
                        off,
                        n,
                    )
                    pos += n
                    return n
                }
                readBlocked.countDown()
                // a real socket read returns with an error once the connection is closed
                if (!disconnected.await(
                        20,
                        java.util.concurrent.TimeUnit.SECONDS,
                    )
                ) {
                    return -1
                }
                throw java.net.SocketException("Socket closed")
            }
        }
    }

    @Test
    fun abortStopsABlockedReadAtOnceAndKeepsThePartialFile() {
        val connections = ArrayList<StallingConnection>()
        val m = ModelManager(
            dir(),
            listOf(compressed),
            openConnection = { url ->
                StallingConnection(
                    url,
                    gz,
                    first = 5,
                ).also {
                    connections +=
                        it
                }
            },
        )
        var thrown: Throwable? = null
        val worker = Thread {
            try {
                m.downloadMissing({ _, _ -> })
            } catch (t: Throwable) {
                thrown = t
            }
        }
        worker.start()
        while (connections.isEmpty()) Thread.sleep(5)
        assertTrue(
            connections[0].readBlocked.await(
                10,
                java.util.concurrent.TimeUnit.SECONDS,
            ),
        )
        val started = System.nanoTime()
        m.abortDownload()
        worker.join(5_000)
        assertFalse(
            "download thread still blocked after abort",
            worker.isAlive,
        )
        assertTrue(
            "abort took too long",
            (System.nanoTime() - started) / 1_000_000 < 2_000,
        )
        assertTrue(
            "expected a cancellation, got $thrown",
            thrown is InterruptedException,
        )
        assertFalse(m.isInstalled(compressed))
        assertEquals(
            5L,
            File(m.file(compressed).path + ".part").length(),
        )
    }

    @Test
    fun aDownloadAfterAnAbortRunsAgain() {
        val m = ModelManager(
            dir(),
            listOf(compressed),
            openConnection = { url ->
                object : HttpURLConnection(url) {
                    override fun getResponseCode() = HTTP_OK
                    override fun getInputStream() = ByteArrayInputStream(gz)
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                }
            },
        )
        m.abortDownload() // nothing running: must not poison the next download
        m.downloadMissing({ _, _ -> })
        assertTrue(m.isInstalled(compressed))
    }

    @Test
    fun cancellationBetweenBuffersStopsTheDownload() {
        val m = ModelManager(
            dir(),
            listOf(compressed),
            openConnection = { url ->
                StallingConnection(
                    url,
                    gz,
                    first = gz.size,
                )
            },
        )
        try {
            m.downloadMissing(
                { _, _ -> },
                isCancelled = { true },
            )
            fail("expected a cancellation")
        } catch (_: InterruptedException) {
        }
        assertFalse(m.isInstalled(compressed))
    }
}
