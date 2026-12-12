package dev.anilbeesetti.nextplayer.core.common.logs

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Appends log entries to rotating text files from one background thread.
 *
 * Callers only put the entry on a bounded queue ([write] never blocks and never touches the
 * disk); when the queue is full the entry is dropped and the next written line says how many
 * were lost. The newest file is `<baseName>.txt`; when it would grow past [maxFileBytes] it
 * becomes `<baseName>.1.txt`, the older ones shift up, and the oldest beyond [maxFiles] is
 * deleted. Files are kept across process restarts, so the log of a crashed run is still there.
 */
class PersistentLogWriter(
    private val directory: File,
    private val baseName: String = DEFAULT_BASE_NAME,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val format: LogLineFormat = LogLineFormat(),
    private val beforeWrite: () -> Unit = {},
) {
    private sealed interface Command {
        class Line(val entry: AppLog.Entry) : Command
        class Flush(val done: CountDownLatch) : Command
        class Clear(val done: CountDownLatch) : Command
    }

    private val queue = ArrayBlockingQueue<Command>(queueCapacity)
    private val dropped = AtomicInteger()
    private var stream: OutputStream? = null
    private var currentBytes = 0L

    private val thread = Thread(
        ::run,
        THREAD_NAME,
    ).apply {
        isDaemon = true
        start()
    }

    /** Queues [entry]; returns false (and counts it as dropped) when the queue is full. */
    fun write(entry: AppLog.Entry): Boolean {
        val queued = queue.offer(Command.Line(entry))
        if (!queued) dropped.incrementAndGet()
        return queued
    }

    /** Waits until everything queued so far is on disk; false on timeout. */
    fun flush(timeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean = await(
        Command.Flush(CountDownLatch(1)),
        timeoutMs,
    )

    /** Deletes every log file (after writing what is queued); false on timeout. */
    fun clear(timeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean = await(
        Command.Clear(CountDownLatch(1)),
        timeoutMs,
    )

    /** Log files, oldest first (the newest is `<baseName>.txt`). */
    fun files(): List<File> = (maxFiles - 1 downTo 0)
        .map(::fileAt)
        .filter(File::isFile)

    fun totalBytes(): Long = files().sumOf(File::length)

    private fun await(command: Command, timeoutMs: Long): Boolean {
        if (Thread.currentThread() === thread) return false
        val done = when (command) {
            is Command.Flush -> command.done
            is Command.Clear -> command.done
            is Command.Line -> return false
        }
        return runCatching {
            queue.offer(
                command,
                timeoutMs,
                TimeUnit.MILLISECONDS,
            ) &&
                done.await(
                    timeoutMs,
                    TimeUnit.MILLISECONDS,
                )
        }.getOrDefault(false)
    }

    private fun fileAt(index: Int): File = File(
        directory,
        if (index == 0) "$baseName.txt" else "$baseName.$index.txt",
    )

    private fun run() {
        while (true) {
            val first = try {
                queue.take()
            } catch (_: InterruptedException) {
                return
            }
            var command: Command? = first
            while (command != null) {
                handle(command)
                command = queue.poll()
            }
            runCatching { stream?.flush() }
        }
    }

    private fun handle(command: Command) {
        when (command) {
            is Command.Line -> {
                runCatching { beforeWrite() }
                val lost = dropped.getAndSet(0)
                if (lost > 0) {
                    append(
                        AppLog.Entry(
                            timeMs = command.entry.timeMs,
                            level = LogLevel.WARN,
                            tag = "AppLog",
                            message = "$lost log lines dropped (log queue full)",
                            thread = THREAD_NAME,
                        ),
                    )
                }
                append(command.entry)
            }

            is Command.Flush -> {
                runCatching { stream?.flush() }
                command.done.countDown()
            }

            is Command.Clear -> {
                runCatching { stream?.close() }
                stream = null
                currentBytes = 0
                (0 until maxFiles).forEach { fileAt(it).delete() }
                command.done.countDown()
            }
        }
    }

    private fun append(entry: AppLog.Entry) {
        runCatching {
            val bytes = (format.format(entry) + "\n").toByteArray(Charsets.UTF_8)
            val out = stream ?: open()
            if (currentBytes > 0 && currentBytes + bytes.size > maxFileBytes) {
                rotate()
            }
            (stream ?: out).write(bytes)
            currentBytes += bytes.size
        }.onFailure {
            // a broken stream (disk full, file deleted) is reopened on the next line
            runCatching { stream?.close() }
            stream = null
        }
    }

    private fun open(): OutputStream {
        directory.mkdirs()
        val file = fileAt(0)
        currentBytes = if (file.isFile) file.length() else 0
        return BufferedOutputStream(
            FileOutputStream(
                file,
                true,
            ),
            BUFFER_BYTES,
        ).also { stream = it }
    }

    private fun rotate() {
        runCatching { stream?.close() }
        stream = null
        fileAt(maxFiles - 1).delete()
        for (index in maxFiles - 2 downTo 0) {
            val from = fileAt(index)
            if (from.isFile) from.renameTo(fileAt(index + 1))
        }
        open()
    }

    companion object {
        const val DEFAULT_BASE_NAME = "app-log"
        const val DEFAULT_MAX_FILE_BYTES = 2L * 1024 * 1024
        const val DEFAULT_MAX_FILES = 5
        const val DEFAULT_QUEUE_CAPACITY = 8192
        const val DEFAULT_FLUSH_TIMEOUT_MS = 2_000L
        const val THREAD_NAME = "AppLog-writer"
        private const val BUFFER_BYTES = 16 * 1024
    }
}
