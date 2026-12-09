package dev.anilbeesetti.nextplayer.core.livecaptions.download

import dev.anilbeesetti.nextplayer.core.livecaptions.ModelFiles
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Downloads, verifies and stores the live captions models under [root] (the app's no-backup
 * files directory in production), once. A model counts as installed when its file has the
 * expected size and a marker records that its SHA-256 was verified; the full hash is not
 * recomputed on every start. Downloads resume after interruption (HTTP Range).
 *
 * Blocking API: call from a background thread / Dispatchers.IO.
 */
class ModelManager(
    private val root: File,
    private val catalog: List<ModelFile> = ModelCatalog.ALL,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    val modelsDir: File = File(root, "v${ModelCatalog.VERSION}")

    fun modelFiles() = ModelFiles(
        asrModel = file(ModelCatalog.ASR),
        vadModel = file(ModelCatalog.VAD),
        lidModel = file(ModelCatalog.LID),
        marianDir = File(modelsDir, "marian-en-fa"),
    )

    fun file(model: ModelFile) = File(modelsDir, model.fileName)

    private fun marker(model: ModelFile) = File(modelsDir, model.fileName + ".verified")

    fun isInstalled(model: ModelFile): Boolean {
        val f = file(model)
        val m = marker(model)
        return f.isFile && f.length() == model.installedBytes && m.isFile &&
            runCatching { m.readText().trim() == model.installedSha256 }.getOrDefault(false)
    }

    fun missing(): List<ModelFile> = catalog.filterNot(::isInstalled)

    /** Bytes still to download, for the "download N MB?" prompt. */
    fun missingDownloadBytes(): Long = missing().sumOf { it.downloadBytes }

    val totalDownloadBytes: Long get() = catalog.sumOf { it.downloadBytes }

    /**
     * Downloads every missing model. [onProgress] gets (downloaded, total) bytes over all missing
     * models. [isCancelled] is polled between buffers. Throws [IntegrityException] when a hash
     * does not match (the bad file is deleted), [IOException] on network errors (the partial file
     * is kept for resuming).
     */
    fun downloadMissing(onProgress: (Long, Long) -> Unit, isCancelled: () -> Boolean = { false }) {
        deleteOldVersions()
        modelsDir.mkdirs()
        val todo = missing()
        val total = todo.sumOf { it.downloadBytes }
        var done = 0L
        for (model in todo) {
            if (isCancelled()) throw InterruptedException("cancelled")
            val base = done
            install(model, { n -> onProgress(base + n, total) }, isCancelled)
            done += model.downloadBytes
            onProgress(done, total)
        }
    }

    private fun install(model: ModelFile, onBytes: (Long) -> Unit, isCancelled: () -> Boolean) {
        val target = file(model)
        target.parentFile?.mkdirs()
        val part = File(target.path + ".part")
        download(model, part, onBytes, isCancelled)
        val got = sha256(part)
        if (got != model.downloadSha256) {
            part.delete()
            throw IntegrityException("${model.fileName}: SHA-256 $got, expected ${model.downloadSha256}")
        }
        val tmp = File(target.path + ".tmp")
        if (model.gzip) {
            GZIPInputStream(FileInputStream(part), 1 shl 16).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 16) } }
            part.delete()
            val installed = sha256(tmp)
            if (installed != model.installedSha256 || tmp.length() != model.installedBytes) {
                tmp.delete()
                throw IntegrityException("${model.fileName}: decompressed SHA-256 $installed, expected ${model.installedSha256}")
            }
        } else if (!part.renameTo(tmp)) {
            throw IOException("rename failed: $part")
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) throw IOException("rename failed: $target")
        marker(model).writeText(model.installedSha256)
    }

    private fun download(model: ModelFile, part: File, onBytes: (Long) -> Unit, isCancelled: () -> Boolean) {
        var existing = if (part.isFile) part.length() else 0L
        if (existing > model.downloadBytes) {
            part.delete()
            existing = 0
        }
        if (existing == model.downloadBytes) return
        val connection = openConnection(URL(model.url)).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
        }
        try {
            val code = connection.responseCode
            val append = code == HttpURLConnection.HTTP_PARTIAL && existing > 0
            if (code != HttpURLConnection.HTTP_OK && !append) throw IOException("HTTP $code for ${model.url}")
            if (!append) existing = 0
            onBytes(existing)
            connection.inputStream.use { input -> copy(input, part, append, existing, onBytes, isCancelled) }
        } finally {
            connection.disconnect()
        }
    }

    private fun copy(input: InputStream, part: File, append: Boolean, start: Long, onBytes: (Long) -> Unit, isCancelled: () -> Boolean) {
        java.io.FileOutputStream(part, append).use { out ->
            val buf = ByteArray(1 shl 16)
            var total = start
            var lastReport = 0L
            while (true) {
                if (isCancelled()) throw InterruptedException("cancelled")
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
                if (total - lastReport >= 256 * 1024) {
                    onBytes(total)
                    lastReport = total
                }
            }
        }
    }

    /** Removes downloaded models (all versions). */
    fun deleteAll() {
        root.deleteRecursively()
    }

    private fun deleteOldVersions() {
        root.listFiles()?.filter { it.isDirectory && it.name != modelsDir.name }?.forEach { it.deleteRecursively() }
    }

    class IntegrityException(message: String) : IOException(message)

    companion object {
        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
