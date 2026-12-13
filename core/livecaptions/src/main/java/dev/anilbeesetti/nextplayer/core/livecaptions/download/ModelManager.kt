package dev.anilbeesetti.nextplayer.core.livecaptions.download

import dev.anilbeesetti.nextplayer.core.livecaptions.ModelFiles
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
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
 * Models can come from the upstream hosts, from a mirror ([mirrorBaseUrl], for networks where
 * those hosts are blocked) or from files the user copied to the device ([import]). Every source
 * is checked against the same pinned SHA-256, so a mirror or a local file cannot change what is
 * loaded.
 *
 * Blocking API: call from a background thread / Dispatchers.IO.
 */
class ModelManager(
    private val root: File,
    private val catalog: List<ModelFile> = ModelCatalog.ALL,
    /** Files that are kept and importable but not required (see [ModelCatalog.OPTIONAL]). */
    private val optional: List<ModelFile> = if (catalog === ModelCatalog.ALL) ModelCatalog.OPTIONAL else emptyList(),
    private val openConnection: (
        URL,
    ) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val usableSpace: (File) -> Long = { it.usableSpace },
) {
    val modelsDir: File = File(
        root,
        "v${ModelCatalog.VERSION}",
    )

    /**
     * Base URL of a mirror that serves the files at [ModelFile.mirrorPath] (for example
     * `https://example.org/models` → `https://example.org/models/en-fa.tzf.gz`). Null or blank:
     * the upstream URLs of [ModelCatalog].
     */
    @Volatile
    var mirrorBaseUrl: String? = null

    /**
     * Hugging Face access token (read scope) of an account that was granted access to a gated
     * model ([ModelFile.requiresAuth]); sent only to huggingface.co. Null: anonymous.
     */
    @Volatile
    var huggingFaceToken: String? = null

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    @Volatile
    private var aborted = false

    /**
     * Stops a download in progress from another thread: disconnects the connection, so a read
     * blocked on the network returns at once instead of after the read timeout. Safe to call
     * from the main thread. The partial file is kept and the next download resumes it (HTTP
     * Range).
     */
    fun abortDownload() {
        aborted = true
        // closing a TLS connection may write to the network: never on the caller's (UI) thread
        val connection = activeConnection ?: return
        Thread(
            { connection.disconnect() },
            "livecaptions-download-abort",
        ).start()
    }

    fun modelFiles() = ModelFiles(
        asrModel = file(ModelCatalog.ASR),
        vadModel = file(ModelCatalog.VAD),
        marianDir = File(
            modelsDir,
            "marian-en-fa",
        ),
        sherpaDir = File(
            modelsDir,
            ModelCatalog.SHERPA_DIR,
        ),
        voxNexusDir = File(
            modelsDir,
            ModelCatalog.VOXNEXUS_DIR,
        ),
    )

    fun file(model: ModelFile) = File(
        modelsDir,
        model.fileName,
    )

    /**
     * Where [model] is downloaded from: the mirror when one is set ([mirrorBaseUrl]); else its
     * Hugging Face URL when a token is set and it has one ([ModelFile.authUrl], the gated
     * VoxNexus repository); else its default URL (for VoxNexus the project's GitHub release).
     */
    fun urlFor(model: ModelFile): String {
        val mirror = mirrorBaseUrl?.trim()?.trimEnd('/')
        if (!mirror.isNullOrEmpty()) return "$mirror/${model.mirrorPath}"
        val token = huggingFaceToken?.trim()
        if (!token.isNullOrEmpty() && model.authUrl != null) return model.authUrl
        return model.url
    }

    private fun marker(model: ModelFile) = File(
        modelsDir,
        model.fileName + ".verified",
    )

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
     * Free storage the missing models need: what is still to download, every installed file,
     * and room for one compressed download next to its decompressed copy (the .part is deleted
     * right after decompressing).
     */
    fun requiredBytes(todo: List<ModelFile> = missing()): Long {
        val toDownload = todo.sumOf { m ->
            val part = partFile(m)
            m.downloadBytes - (if (part.isFile) part.length().coerceAtMost(m.downloadBytes) else 0L)
        }
        val installed = todo.filter { it.gzip }.sumOf { it.installedBytes }
        return toDownload + installed + SPACE_MARGIN_BYTES
    }

    /**
     * Downloads every missing model. [onProgress] gets (downloaded, total) bytes over all missing
     * models. [isCancelled] is polled between buffers. Throws [InsufficientSpaceException] before
     * downloading when the storage is too full, [IntegrityException] when a hash does not match
     * (the bad file is deleted), [IOException] on network errors (the partial file is kept for
     * resuming).
     */
    /** VoxNexus files not installed yet (empty when it is complete). */
    fun missingVoxNexus(): List<ModelFile> = ModelCatalog.VOXNEXUS_FILES.filterNot(::isInstalled)

    /**
     * Downloads the optional VoxNexus model (see [ModelCatalog.VOXNEXUS_FILES]) with
     * [huggingFaceToken] or from the mirror. Refuses while its hashes are not pinned: nothing
     * unverified is installed. Throws [GatedModelException] when the account has no access.
     */
    fun downloadVoxNexus(onProgress: (Long, Long) -> Unit, isCancelled: () -> Boolean = { false }) {
        if (!ModelCatalog.VOXNEXUS_PINNED) {
            throw IntegrityException(
                "VoxNexus model hashes are not pinned in this build (see tools/pin-voxnexus.sh)",
            )
        }
        aborted = false
        modelsDir.mkdirs()
        val todo = missingVoxNexus()
        val total = todo.sumOf { it.downloadBytes }
        var done = 0L
        for (model in todo) {
            if (aborted || isCancelled()) throw InterruptedException("cancelled")
            val base = done
            install(model, { n -> onProgress(base + n, total) }, { aborted || isCancelled() })
            done += model.downloadBytes
            onProgress(done, total)
        }
    }

    /** [onItem] is called before each file is downloaded (for "downloading X" in the UI). */
    fun downloadMissing(
        onProgress: (Long, Long) -> Unit,
        isCancelled: () -> Boolean = { false },
        onItem: (ModelFile) -> Unit = {},
    ) {
        aborted = false
        downloadMissingInternal(onProgress, onItem) { aborted || isCancelled() }
    }

    private fun downloadMissingInternal(
        onProgress: (Long, Long) -> Unit,
        onItem: (ModelFile) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        deleteOldVersions()
        modelsDir.mkdirs()
        val todo = missing()
        if (todo.isEmpty()) return
        val needed = requiredBytes(todo)
        val available = usableSpace(modelsDir)
        if (available in 0 until needed) {
            throw InsufficientSpaceException(
                needed,
                available,
            )
        }
        val total = todo.sumOf { it.downloadBytes }
        var done = 0L
        for (model in todo) {
            if (isCancelled()) throw InterruptedException("cancelled")
            onItem(model)
            val base = done
            install(
                model,
                { n ->
                    onProgress(
                        base + n,
                        total,
                    )
                },
                isCancelled,
            )
            done += model.downloadBytes
            onProgress(
                done,
                total,
            )
        }
    }

    private fun partFile(model: ModelFile) = File(file(model).path + ".part")

    private fun install(model: ModelFile, onBytes: (Long) -> Unit, isCancelled: () -> Boolean) {
        val target = file(model)
        target.parentFile?.mkdirs()
        val part = partFile(model)
        download(
            model,
            part,
            onBytes,
            isCancelled,
        )
        installFrom(
            model,
            part,
            compressed = model.gzip,
        )
    }

    /**
     * Verifies [source] (the download as published when [compressed], else the installed form),
     * decompresses it if needed and moves it into place. [source] is consumed (deleted or moved).
     */
    private fun installFrom(model: ModelFile, source: File, compressed: Boolean) {
        val target = file(model)
        target.parentFile?.mkdirs()
        val expected = if (compressed) model.downloadSha256 else model.installedSha256
        val got = sha256(source)
        if (got != expected) {
            source.delete()
            throw IntegrityException("${model.fileName}: SHA-256 $got, expected $expected")
        }
        val tmp = File(target.path + ".tmp")
        if (compressed && model.gzip) {
            try {
                GZIPInputStream(
                    FileInputStream(source),
                    BUFFER,
                ).use { input ->
                    tmp.outputStream().use {
                        input.copyTo(
                            it,
                            BUFFER,
                        )
                    }
                }
            } finally {
                // never keep both copies longer than needed
                source.delete()
            }
            val installed = sha256(tmp)
            if (installed != model.installedSha256 || tmp.length() != model.installedBytes) {
                tmp.delete()
                throw IntegrityException(
                    "${model.fileName}: decompressed SHA-256 $installed, expected ${model.installedSha256}",
                )
            }
        } else if (!source.renameTo(tmp)) {
            source.copyTo(
                tmp,
                overwrite = true,
            )
            source.delete()
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) throw IOException("rename failed: $target")
        marker(model).writeText(model.installedSha256)
    }

    private fun download(
        model: ModelFile,
        part: File,
        onBytes: (Long) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        var existing = if (part.isFile) part.length() else 0L
        if (existing > model.downloadBytes) {
            part.delete()
            existing = 0
        }
        if (existing == model.downloadBytes) return
        val url = urlFor(model)
        val connection = openConnection(URL(url)).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            if (existing > 0) {
                setRequestProperty(
                    "Range",
                    "bytes=$existing-",
                )
            }
            val token = huggingFaceToken?.trim()
            if (!token.isNullOrEmpty() && url.startsWith("https://huggingface.co/")) {
                setRequestProperty(
                    "Authorization",
                    "Bearer $token",
                )
            }
        }
        activeConnection = connection
        try {
            if (isCancelled()) throw InterruptedException("cancelled")
            val code = connection.responseCode
            val append = code == HttpURLConnection.HTTP_PARTIAL && existing > 0
            if ((code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN) &&
                (model.requiresAuth || url == model.authUrl)
            ) {
                throw GatedModelException(model.fileName, code)
            }
            if (code != HttpURLConnection.HTTP_OK &&
                !append
            ) {
                throw IOException("HTTP $code for $url")
            }
            if (!append) existing = 0
            onBytes(existing)
            connection.inputStream.use { input ->
                copy(
                    input,
                    part,
                    append,
                    existing,
                    onBytes,
                    isCancelled,
                )
            }
        } catch (e: IOException) {
            // a disconnect by abortDownload() surfaces as an IOException: it is a cancellation
            if (isCancelled()) throw InterruptedException("cancelled")
            throw e
        } finally {
            activeConnection = null
            connection.disconnect()
        }
    }

    private fun copy(
        input: InputStream,
        part: File,
        append: Boolean,
        start: Long,
        onBytes: (Long) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        FileOutputStream(
            part,
            append,
        ).use { out ->
            val buf = ByteArray(BUFFER)
            var total = start
            var lastReport = 0L
            while (true) {
                if (isCancelled()) throw InterruptedException("cancelled")
                val n = input.read(buf)
                if (n < 0) break
                out.write(
                    buf,
                    0,
                    n,
                )
                total += n
                if (total - lastReport >= 256 * 1024) {
                    onBytes(total)
                    lastReport = total
                }
            }
        }
    }

    /** A file the user picked on the device, for [import]. */
    class ImportCandidate(val name: String, val open: () -> InputStream)

    data class ImportResult(
        val imported: List<String>,
        val failed: List<String>,
        val stillMissing: Int,
    )

    /**
     * Installs models from files the user copied to the device (for example downloaded on
     * another network). A file is matched by name: the installed name (`en-fa.tzf`,
     * `encoder_model_quantized.onnx`, ...) or, for compressed models, the published `.gz` name.
     * Each one must match the pinned SHA-256; files that do not are reported in
     * [ImportResult.failed] and nothing of them is kept. Unknown files are ignored.
     */
    fun import(candidates: List<ImportCandidate>): ImportResult {
        deleteOldVersions()
        modelsDir.mkdirs()
        val imported = ArrayList<String>()
        val failed = ArrayList<String>()
        for (model in catalog + optional) {
            if (isInstalled(model)) continue
            val baseName = model.fileName.substringAfterLast('/')
            val match = candidates.firstOrNull { it.name == baseName }?.let { it to false }
                ?: candidates.takeIf { model.gzip }
                    ?.firstOrNull { it.name == "$baseName.gz" }?.let { it to true }
                ?: continue
            val (candidate, compressed) = match
            val staging = File(file(model).path + ".import")
            try {
                staging.parentFile?.mkdirs()
                candidate.open().use { input ->
                    staging.outputStream().use {
                        input.copyTo(
                            it,
                            BUFFER,
                        )
                    }
                }
                installFrom(
                    model,
                    staging,
                    compressed,
                )
                imported += candidate.name
            } catch (e: IOException) {
                staging.delete()
                failed += candidate.name
            }
        }
        return ImportResult(
            imported,
            failed,
            missing().size,
        )
    }

    /**
     * Deletes files in [modelsDir] that belong to no model of the catalog (with their .verified
     * marker and .part download), such as tinylid.bin from builds that still identified the
     * language. Returns the deleted files' names.
     */
    fun deleteOrphans(): List<String> {
        val keep = (catalog + optional).flatMap { m ->
            val f = file(m)
            listOf(
                f,
                File(f.path + ".verified"),
                File(f.path + ".part"),
            )
        }.map { it.canonicalPath }.toSet()
        val deleted = ArrayList<String>()
        modelsDir.walkBottomUp().filter { it.isFile }.forEach { f ->
            if (f.canonicalPath !in keep && f.delete()) {
                deleted += f.relativeTo(modelsDir).path
            }
        }
        return deleted
    }

    /** One line per model: installed or why not (missing, size, marker), for the log. */
    fun describe(): List<String> = catalog.map { m ->
        val f = file(m)
        val state = when {
            isInstalled(m) -> "ok (verified sha256 ${m.installedSha256.take(12)}…)"

            !f.isFile -> "missing"

            f.length() != m.installedBytes ->
                "wrong size ${f.length()} (expected ${m.installedBytes})"

            else -> "not verified (no matching .verified marker)"
        }
        "${m.fileName}: $state, ${m.installedBytes} bytes expected"
    }

    /** Removes downloaded models (all versions). */
    fun deleteAll() {
        root.deleteRecursively()
    }

    private fun deleteOldVersions() {
        root.listFiles()?.filter {
            it.isDirectory && it.name != modelsDir.name
        }?.forEach { it.deleteRecursively() }
    }

    open class IntegrityException(message: String) : IOException(message)

    /**
     * A gated model (HTTP 401/403): the Hugging Face account of [ModelManager.huggingFaceToken]
     * has not been granted access, or no token was set. Request access on the model page.
     */
    class GatedModelException(val fileName: String, val httpCode: Int) :
        IOException(
            "$fileName: HTTP $httpCode, the model is gated: an access token of a Hugging Face " +
                "account that was granted access is needed (or a mirror)",
        )

    class InsufficientSpaceException(val neededBytes: Long, val availableBytes: Long) :
        IOException("not enough storage: need $neededBytes bytes, $availableBytes available")

    companion object {
        private const val BUFFER = 1 shl 16
        private const val SPACE_MARGIN_BYTES = 32L * 1024 * 1024

        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(BUFFER)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(
                        buf,
                        0,
                        n,
                    )
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
