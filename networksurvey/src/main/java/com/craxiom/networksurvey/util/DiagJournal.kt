package com.craxiom.networksurvey.util

import android.content.Context
import com.google.gson.JsonParser
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors

/**
 * Crash-resistant journal of decoded DIAG records.
 *
 * The diagnostic export used to live only in memory, so a crash (or a native
 * collector crash) lost everything. Every exported record is appended here,
 * redacted, one JSON object per line, and survives process restarts. Writes
 * run on a single background thread with a bounded queue: capture never blocks
 * on flash, and a full queue drops the newest lines rather than stalling.
 * Bounded to two files so the newest history always fits in [MAX_BYTES] x 2.
 */
object DiagJournal {
    private const val DIR = "diag"
    private const val NAME = "journal.jsonl"
    private const val PREVIOUS = "journal.1.jsonl"
    private const val MAX_BYTES = 4L * 1024 * 1024
    private const val QUEUE_LIMIT = 4096

    private val lock = Any()
    private val writeLock = Any()
    private val queue = LinkedBlockingQueue<String>(QUEUE_LIMIT)
    private val scheduled = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "diag-journal").apply { isDaemon = true }
    }

    @Volatile
    private var directory: File? = null

    /** Lines dropped because the writer could not keep up (reported at export). */
    private val dropped = AtomicLong()
    private val writeFailures = AtomicLong()
    private val slowWrites = AtomicLong()
    private val maxWriteMs = AtomicLong()

    private fun dir(context: Context): File = synchronized(lock) {
        directory ?: File(context.filesDir, DIR).apply { mkdirs() }.also { directory = it }
    }

    /** Append one already-redacted JSON line. Failures never disturb capture. */
    fun append(context: Context, line: String) {
        if (line.isBlank()) return
        if (!queue.offer(line)) {
            dropped.incrementAndGet()
            return
        }
        if (scheduled.compareAndSet(false, true)) {
            runCatching { executor.execute { drain(context) } }.onFailure { scheduled.set(false) }
        }
    }

    fun append(context: Context, value: JSONObject) = append(context, value.toString())

    private fun drain(context: Context) {
        synchronized(writeLock) {
            val started = android.os.SystemClock.elapsedRealtime()
            runCatching {
                val d = dir(context)
                val file = File(d, NAME)
                if (file.length() > MAX_BYTES) {
                    val previous = File(d, PREVIOUS)
                    if (previous.exists() && !previous.delete()) error("failed_to_remove_rotated_journal")
                    if (file.exists() && !file.renameTo(previous)) error("failed_to_rotate_journal")
                }
                FileOutputStream(file, true).use { out ->
                    while (true) {
                        val line = queue.poll() ?: break
                        out.write(line.toByteArray(Charsets.UTF_8))
                        out.write('\n'.code)
                    }
                    out.flush()
                }
            }.onFailure { error ->
                val count = writeFailures.incrementAndGet()
                android.util.Log.e("DiagJournal", "Journal drain failed failure_count=$count queued=${queue.size}", error)
            }
            val duration = android.os.SystemClock.elapsedRealtime() - started
            val previousMax = maxWriteMs.getAndUpdate { maxOf(it, duration) }
            if (duration > 16) slowWrites.incrementAndGet()
            if (duration >= 1_000 || duration > previousMax) {
                android.util.Log.w("DiagJournal", "Journal drain duration_ms=$duration max_ms=${maxOf(previousMax, duration)} queued=${queue.size}")
            }
        }
        scheduled.set(false)
        if (queue.isNotEmpty() && scheduled.compareAndSet(false, true)) {
            runCatching { executor.execute { drain(context) } }.onFailure { scheduled.set(false) }
        }
    }

    /** Oldest file first; the caller writes the lines verbatim (already redacted). */
    fun read(context: Context): List<String> = synchronized(lock) {
        runCatching {
            val d = File(context.filesDir, DIR)
            if (!d.isDirectory) return emptyList()
            val lines = ArrayList<String>()
            for (name in listOf(PREVIOUS, NAME)) {
                val file = File(d, name)
                if (file.isFile) file.forEachLine { if (it.isNotBlank()) lines.add(it) }
            }
            lines
        }.getOrDefault(emptyList())
    }

    /**
     * Drop stale `status` and `ims_provider` heartbeat rows from earlier
     * process sessions (`clock_id != currentClockId`) so uptime_s and drop
     * counters stay monotonic for the active session, while keeping earlier
     * signaling/event records and session_start markers for post-crash triage.
     */
    /**
     * Drop stale `status` and `ims_provider` heartbeat rows from earlier
     * process sessions (`clock_id != currentClockId`) so uptime_s and drop
     * counters stay monotonic for the active session, while keeping earlier
     * signaling/event records and session_start markers for post-crash triage.
     *
     * SIP summaries are also folded into their captured counterpart here: the
     * journal is append-only (the list view rewrites its rows, the file cannot),
     * so a Samsung summary that arrived before the full record would otherwise
     * leave two entries in the export. A summary is dropped only when a packet
     * record with the same sip_key exists in the same run within three seconds
     * and the Call-ID evidence agrees; everything else is kept verbatim.
     */
    internal fun filterExportLines(
        lines: List<String>, currentClockId: String, taskIds: MutableSet<String>? = null,
    ): List<String> {
        var invalidCount = 0
        val kept = lines.mapNotNull { line ->
            val obj = runCatching { JsonParser.parseString(line) }
                .getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                ?: run {
                    invalidCount++
                    return@mapNotNull com.google.gson.JsonObject().apply {
                        addProperty("type", "journal_invalid_json")
                        addProperty("reason", "source_line_not_valid_json")
                        addProperty("source_line", line.take(16_384))
                        addProperty("source_line_truncated", line.length > 16_384)
                    }.toString()
                }
            val type = obj.get("type")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            if (type == "status" || type == "ims_provider" || type == "sim_measurement_status") {
                val clockId = obj.get("clock_id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                if (clockId != currentClockId) return@mapNotNull null
            }
            if (taskIds != null) obj.get("task_id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString?.takeIf { it.isNotBlank() }?.let(taskIds::add)
            line
        }
        if (invalidCount > 0) {
            System.err.println("DiagJournal export wrapped $invalidCount invalid source JSONL lines")
        }
        return dedupeSipSummaries(kept)
    }

    private class SipExportRow(val clock: String, val key: String, val callId: String, val timeMs: Long)

    private fun parseSipRow(line: String): Pair<String, SipExportRow>? = runCatching {
        val obj = JsonParser.parseString(line).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        if (obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "sip") return null
        val src = obj.get("src")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        val key = obj.get("sip_key")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        if (key.isBlank()) return null
        val clock = obj.get("clock_id")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        val callId = obj.get("call_id")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        val timeMs = obj.get("received_elapsed_ms")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        src to SipExportRow(clock, key, callId, timeMs)
    }.getOrNull()

    private fun dedupeSipSummaries(lines: List<String>): List<String> {
        val captured = HashMap<String, MutableList<SipExportRow>>()
        for (line in lines) {
            val parsed = parseSipRow(line) ?: continue
            if (parsed.first != "pcap") continue
            val row = parsed.second
            captured.getOrPut(row.clock + "|" + row.key) { ArrayList() }.add(row)
        }
        if (captured.isEmpty()) return lines
        return lines.filter { line ->
            val parsed = parseSipRow(line) ?: return@filter true
            if (parsed.first != "logcat") return@filter true
            val row = parsed.second
            val candidates = captured[row.clock + "|" + row.key] ?: return@filter true
            val merged = candidates.any { c ->
                kotlin.math.abs(c.timeMs - row.timeMs) <= 3_000L &&
                    (c.callId.isBlank() || row.callId.isBlank() || c.callId == row.callId)
            }
            !merged
        }
    }

    fun droppedLines(): Long = dropped.get()

    fun diagnostics(): JSONObject = JSONObject()
        .put("queued", queue.size)
        .put("queue_limit", QUEUE_LIMIT)
        .put("dropped_lines", dropped.get())
        .put("write_failures", writeFailures.get())
        .put("slow_writes_over_16ms", slowWrites.get())
        .put("max_drain_ms", maxWriteMs.get())

    /** Export path: write whatever is queued before the file is read. */
    fun flush(context: Context) {
        synchronized(writeLock) {
            runCatching {
                val d = dir(context)
                FileOutputStream(File(d, NAME), true).use { out ->
                    while (true) {
                        val line = queue.poll() ?: break
                        out.write(line.toByteArray(Charsets.UTF_8))
                        out.write('\n'.code)
                    }
                    out.flush()
                }
            }
        }
    }

    /** Used by the signaling "clear" action: the journal is user-visible history. */
    fun clear(context: Context) {
        queue.clear()
        synchronized(lock) {
            runCatching { File(context.filesDir, DIR).listFiles()?.forEach { it.delete() } }
        }
    }
}
