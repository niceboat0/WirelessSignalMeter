package com.craxiom.networksurvey.db

import android.content.Context
import com.craxiom.networksurvey.ui.rootdiag.redactDiagnostic
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Public decoded records, not the private PDU/tree held by the signaling inspector. */
internal object TaskDiagnosticArchive {
    private val lifecycleLock = Any()
    @Volatile private var writer: TaskArchiveWriter? = null
    private val finishing = java.util.concurrent.ConcurrentHashMap<String, TaskArchiveWriter>()

    fun directory(context: Context, taskId: String): File {
        require(taskId.matches(Regex("[A-Za-z0-9_-]{1,100}")))
        return File(context.applicationContext.noBackupFilesDir, "task-data/$taskId")
    }

    fun start(context: Context, task: JSONObject) = synchronized(lifecycleLock) {
        val id = task.getString("task_id")
        if (writer?.taskId == id) return@synchronized
        val previous = writer
        writer = null
        previous?.finish()
        val directory = directory(context, id)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Unable to create task archive")
        atomicDatasetText(File(directory, "task.json"), task.toString())
        writer = TaskArchiveWriter(id, directory, taskMetadata = task).also { it.start() }
    }

    fun append(taskId: String?, value: JSONObject) {
        val current = writer?.takeIf { it.taskId == taskId } ?: return
        // Collector snapshots can be reused by the next observation; queue immutable text.
        current.append(value.toString())
    }

    fun finish(context: Context, taskId: String, metadata: JSONObject) = synchronized(lifecycleLock) {
        val current = writer?.takeIf { it.taskId == taskId }
        if (current != null) {
            writer = null
            finishing[taskId] = current
            try { current.finish(metadata = metadata) }
            finally { if (current.isFinished) finishing.remove(taskId, current) }
        }
        atomicDatasetText(File(directory(context, taskId), "task.json"), metadata.toString())
    }

    fun isWriting(taskId: String): Boolean = writer?.takeIf { it.taskId == taskId }?.isFinished == false ||
        finishing[taskId]?.isFinished == false
}

/** Admission never waits on disk; stop is out-of-band and cannot be trapped behind a full queue. */
internal class TaskArchiveWriter(
    val taskId: String,
    private val directory: File,
    private val capacity: Int = 64,
    private val maxRowBytes: Int = 1_200_000,
    taskMetadata: JSONObject? = null,
) {
    private data class Entry(val sequence: Long, val text: String, val budget: Long)
    private val queue = ArrayBlockingQueue<Entry>(capacity)
    private val done = CountDownLatch(1)
    private val admission = Any()
    private val id = UUID.randomUUID().toString()
    private var sequence = 0L
    private var dropped = 0L
    private var queuedBytes = 0L
    private var accepted = 0L
    private var written = 0L
    @Volatile private var stopping = false
    @Volatile private var failure: Throwable? = null
    private val initialMetadata = taskMetadata?.toString()
    @Volatile private var finalMetadata: String? = null
    val file = File(directory, "diagnostics-$id.jsonl")
    val healthFile = File(directory, "archive-$id.json")
    private val thread = Thread(::run, "task-dataset").apply { isDaemon = true }
    val isFinished: Boolean get() = done.count == 0L

    fun start() { thread.start() }

    fun append(text: String): Boolean = synchronized(admission) {
        if (stopping || done.count == 0L) return false
        val number = ++sequence
        val size = text.length.toLong() * 3
        if (size > maxRowBytes) {
            dropped++
            return false
        }
        if (queuedBytes + size > 8 * 1024 * 1024 || !queue.offer(Entry(number, text, size))) {
            dropped++
            return false
        }
        accepted++
        queuedBytes += size
        true
    }

    fun finish(timeoutMs: Long = 10_000, metadata: JSONObject? = null) {
        synchronized(admission) {
            if (!stopping) finalMetadata = metadata?.toString()
            stopping = true
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw IOException("Task archive flush timed out")
        failure?.let { throw IOException("Task archive write failed", it) }
    }

    private fun health(state: String) = synchronized(admission) {
        JSONObject().put("schema", 1).put("task_id", taskId).put("archive_session_id", id)
            .put("file", file.name).put("state", state).put("received_rows", sequence)
            .put("accepted_rows", accepted).put("written_rows", written)
            .put("dropped_rows", dropped).put("unwritten_rows", accepted - written)
            .put("error", failure?.javaClass?.simpleName ?: JSONObject.NULL)
            .put("privacy", "redacted; raw PDU/private decoded trees excluded")
    }

    private fun run() {
        try {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Unable to create archive directory")
            FileOutputStream(file).use { stream ->
                BufferedOutputStream(stream, 64 * 1024).use { output ->
                    var pending = 0
                    var lastSync = System.nanoTime()
                    atomicDatasetText(healthFile, health("recording").toString())
                    fun writeMetadata(phase: String, text: String?) {
                        if (text == null) return
                        output.write(JSONObject().put("type", "task_metadata").put("schema", 1)
                            .put("task_id", taskId).put("phase", phase)
                            .put("task", JSONObject(text)).toString().toByteArray(Charsets.UTF_8))
                        output.write('\n'.code)
                    }
                    writeMetadata("start", initialMetadata)
                    while (true) {
                        val row = queue.poll(100, TimeUnit.MILLISECONDS)
                        if (row != null) {
                            synchronized(admission) { queuedBytes -= row.budget }
                            val bytes = try {
                                val safe = redactDiagnostic(JSONObject(row.text))
                                val prefix = JSONObject().put("type", "diag_record").put("task_id", taskId)
                                    .put("archive_session_id", id).put("sequence", row.sequence)
                                val line = prefix.put("record", safe).toString()
                                (line + "\n").toByteArray(Charsets.UTF_8)
                            } catch (_: org.json.JSONException) { null }
                            if (bytes == null || bytes.size > maxRowBytes) synchronized(admission) { dropped++ }
                            else {
                                output.write(bytes)
                                synchronized(admission) { written++ }
                                pending++
                            }
                        }
                        if (pending >= 64 || System.nanoTime() - lastSync >= TimeUnit.SECONDS.toNanos(1)) {
                            output.flush()
                            stream.fd.sync()
                            atomicDatasetText(healthFile, health("recording").toString())
                            pending = 0
                            lastSync = System.nanoTime()
                        }
                        if (stopping && queue.isEmpty()) break
                    }
                    writeMetadata("end", finalMetadata)
                    output.write(JSONObject().put("type", "task_archive_end").put("task_id", taskId)
                        .put("archive_session_id", id).put("received_rows", sequence)
                        .put("accepted_rows", accepted).put("written_rows", written).put("dropped_rows", dropped)
                        .put("time_ms", System.currentTimeMillis()).toString().toByteArray(Charsets.UTF_8))
                    output.write('\n'.code)
                    output.flush()
                    stream.fd.sync()
                }
            }
            atomicDatasetText(healthFile, health("closed").toString())
        } catch (error: Exception) {
            failure = error
            synchronized(admission) { stopping = true }
            runCatching { atomicDatasetText(healthFile, health("error").toString()) }
            Timber.w(error, "Task diagnostic archive writer failed")
        } finally { done.countDown() }
    }
}

internal fun atomicDatasetText(file: File, text: String) {
    val temporary = File(file.parentFile, "${file.name}.tmp")
    FileOutputStream(temporary).use { stream ->
        stream.write(text.toByteArray(Charsets.UTF_8))
        stream.write('\n'.code)
        stream.fd.sync()
    }
    try {
        java.nio.file.Files.move(temporary.toPath(), file.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
        java.nio.file.Files.move(temporary.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}
