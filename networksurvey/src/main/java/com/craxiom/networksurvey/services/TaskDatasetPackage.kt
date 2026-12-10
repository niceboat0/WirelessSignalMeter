package com.craxiom.networksurvey.services

import android.content.Context
import android.net.Uri
import com.craxiom.networksurvey.db.*
import com.craxiom.networksurvey.model.MapPointRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal class TaskDatasetSource(val directory: File, val files: Map<String, File>, val task: JSONObject) : Closeable {
    override fun close() { directory.deleteRecursively() }
}

/** The manifest describes uncompressed files; hashes are checked while copying, not trusted from ZIP headers. */
internal object TaskDatasetPackage {
    const val MAX_BYTES = 16L * 1024 * 1024 * 1024
    const val MAX_ENTRIES = 20_000

    fun prepare(context: Context, taskId: String, includeRaw: Boolean = true): TaskDatasetSource {
        val app = context.applicationContext
        val tasks = SurveyTaskStore.get(app)
        val task = tasks.taskMetadata(taskId)
        if (!task.has("name")) throw IOException("测试任务不存在")
        if (task.isNull("ended_at")) throw IOException("请先结束测试任务")
        if (tasks.active.value?.id == taskId || TaskDiagnosticArchive.isWriting(taskId) ||
            com.craxiom.networksurvey.ui.rootdiag.SignalCsvCapture.runningTaskId() == taskId) throw IOException("任务数据仍在收尾")
        requireRawStopped(app, taskId)
        val stage = kotlin.io.path.createTempDirectory(app.cacheDir.toPath(), "task-export-").toFile()
        try {
            val files = linkedMapOf<String, File>()
            fun text(name: String, value: String) {
                File(stage, name).also { it.writeText(value); files[name] = it }
            }
            task.put("location_mode", recallSurveyLocationMode(app, taskId)?.name ?: JSONObject.NULL)
                .put("recording_format", recallSurveyRecordingFormat(app, taskId) ?: JSONObject.NULL)
                .put("coordinate_system", "WGS84").put("archive_schema", 1)
                .put("privacy", "Decoded records are redacted. Raw recordings and location data may contain identifiers. Credentials excluded.")
            text("task.json", task.toString())
            val events = File(stage, "events.jsonl")
            val eventCount = events.bufferedWriter().use { tasks.writeEvents(taskId, it) }
            files[events.name] = events
            val map = File(stage, "map_samples.jsonl")
            var mapCount = 0L
            map.bufferedWriter().use { out ->
                var after = 0L
                while (true) {
                    val batch = MapPointDbHelper.getInstance(app).getTaskPage(taskId, after, 1000)
                    if (batch.isEmpty()) break
                    for (row in batch) { out.appendLine(row.toTaskJson().toString()); mapCount++ }
                    after = batch.last().id
                }
            }
            files[map.name] = map
            TestPlanStore.get(app).taskExport(taskId)?.let { text("execution.json", it.toString()) }
            val archive = TaskDiagnosticArchive.directory(app, taskId)
            var androidMapSamples = 0
            if (archive.isDirectory) {
                archive.walkTopDown().filter { it.name == com.craxiom.networksurvey.ui.rootdiag.RecordingLocationSidecar.ACTIVE_CQT_JOURNAL }
                    .forEach { file -> file.parentFile?.let { directory ->
                        com.craxiom.networksurvey.ui.rootdiag.recoverCqtJournal(directory)
                    } }
                androidMapSamples = archive.walkTopDown().filter {
                    it.isFile && it.name.startsWith("diagnostics") && it.extension == "jsonl"
                }.sumOf { countTypeLines(it, "android_map_sample") }
                addFiles(archive, "task-data/", files) { it.name != "task.json" }
            }
            val csvRoot = File(app.noBackupFilesDir, "qmdl")
            val csvName = Regex("${Regex.escape(taskId)}(?:-[0-9]+)?\\.csv")
            csvRoot.listFiles().orEmpty().filter { it.isFile && csvName.matches(it.name) }.forEach {
                files["captures/${it.name}"] = it
            }
            if (includeRaw) {
                val rawRoot = File(app.noBackupFilesDir, "qmdl")
                for (session in File(rawRoot, "sessions").listFiles().orEmpty().filter { it.isDirectory }) {
                    if (!session.name.matches(Regex("[a-f0-9]{32}"))) continue
                    val owner = File(session, "session.json")
                    if (JSONObject(owner.readText()).optString("task_id") != taskId) continue
                    addFiles(session, "raw/qmdl/sessions/${session.name}/", files)
                }
                // Legacy raw files and task CSV recordings share the `<task id>[-n].<ext>` naming.
                val name = Regex("${Regex.escape(taskId)}(?:-[0-9]+)?\\.(?:(qmdl|dlf)(?:\\.(gpx|cqt\\.json|cqt\\.jsonl|cqt-plan))?|csv)")
                rawRoot.listFiles().orEmpty().filter { it.isFile && it.extension != "csv" && name.matches(it.name) }.forEach {
                    files["raw/qmdl/${it.name}"] = it
                }
            }
            text("dataset.json", JSONObject().put("schema", 1).put("task_id", taskId)
                .put("events", eventCount).put("map_samples", mapCount + androidMapSamples)
                .put("foreground_map_samples", mapCount).put("android_map_samples", androidMapSamples)
                .put("events_limited", false).put("map_samples_limited", false)
                .put("raw_included", includeRaw).toString())
            return TaskDatasetSource(stage, files, task)
        } catch (error: Exception) { stage.deleteRecursively(); throw error }
    }

    suspend fun export(context: Context, taskId: String, destination: Uri) = withContext(Dispatchers.IO) {
        prepare(context, taskId).use { source ->
            val output = context.contentResolver.openOutputStream(destination, "wt")
                ?: throw IOException("无法创建任务包")
            output.use { writeZip(source, taskId, it) }
        }
    }

    /** Creates a shareable task archive in app-private storage. */
    suspend fun exportToFile(context: Context, taskId: String, destination: File) = withContext(Dispatchers.IO) {
        destination.parentFile?.mkdirs()
        prepare(context, taskId).use { source ->
            destination.outputStream().buffered().use { writeZip(source, taskId, it) }
        }
    }

    private suspend fun writeZip(source: TaskDatasetSource, taskId: String, output: java.io.OutputStream) {
        val manifests = JSONArray()
        var total = 0L
        ZipOutputStream(output).use { zip ->
            for ((name, file) in source.files) {
                currentCoroutineContext().ensureActive()
                val expected = file.length()
                if (expected > MAX_BYTES - total || manifests.length() >= MAX_ENTRIES) throw IOException("任务包过大")
                val digest = MessageDigest.getInstance("SHA-256")
                zip.putNextEntry(ZipEntry(name))
                var copied = 0L
                file.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        if (size > expected - copied) throw IOException("任务文件在导出时发生变化")
                        digest.update(buffer, 0, size)
                        zip.write(buffer, 0, size)
                        copied += size
                    }
                }
                if (copied != expected) throw IOException("任务文件在导出时发生变化")
                zip.closeEntry()
                total += copied
                manifests.put(JSONObject().put("path", name).put("bytes", copied).put("sha256", digest.hex()))
            }
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(JSONObject().put("schema", 1).put("format", "WirelessSignalMeterTask")
                .put("task_id", taskId).put("created_at_ms", System.currentTimeMillis())
                .put("content_bytes", total).put("entries", manifests).toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }

    suspend fun import(context: Context, uri: Uri): TaskDatasetSource = withContext(Dispatchers.IO) {
        val stage = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "task-import-").toFile()
        try {
            val archive = File(stage, "input.zip")
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("无法读取任务包")
            input.use { stream -> archive.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                var count = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val size = stream.read(buffer)
                    if (size < 0) break
                    count += size
                    if (count > MAX_BYTES || stage.usableSpace < size + 8L * 1024 * 1024) throw IOException("任务包过大或空间不足")
                    out.write(buffer, 0, size)
                }
            } }
            val job = currentCoroutineContext()
            val name = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
            val mime = context.contentResolver.getType(uri).orEmpty()
            if (name.endsWith(".csv", ignoreCase = true) || mime.contains("csv", ignoreCase = true)) {
                val task = JSONObject().put("task_id", "csv-import").put("name", name.take(120))
                    .put("recording_format", "Csv").put("started_at", 0).put("location_mode", "DT")
                TaskDatasetSource(stage, mapOf("captures/input.csv" to archive), task)
            } else if (name.endsWith(".gpx", ignoreCase = true) || mime.contains("gpx", ignoreCase = true)) {
                val task = JSONObject().put("task_id", "gpx-import").put("name", name.take(120)).put("started_at", 0)
                TaskDatasetSource(stage, mapOf("captures/input.gpx" to archive), task)
            } else if (name.endsWith(".cqt.json", ignoreCase = true) ||
                name.endsWith(".cqt.jsonl", ignoreCase = true)) {
                val journal = name.endsWith(".cqt.jsonl", ignoreCase = true)
                if (!journal && archive.length() > 32L * 1024 * 1024) throw IOException("室内数据文件过大，请选择完整任务数据包")
                val task = if (journal) archive.useLines { lines ->
                    lines.firstOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
                } else runCatching { JSONObject(archive.readText()) }.getOrElse { JSONObject() }
                val points = task.optJSONArray("points")
                val firstPointTime = (0 until (points?.length() ?: 0))
                    .mapNotNull { points?.optJSONObject(it)?.optLong("wall_time_ms")?.takeIf { stamp -> stamp > 0 } }
                    .minOrNull() ?: task.optLong("wall_time_ms", 0)
                val lastPointTime = (0 until (points?.length() ?: 0))
                    .mapNotNull { points?.optJSONObject(it)?.optLong("wall_time_ms")?.takeIf { stamp -> stamp > 0 } }
                    .maxOrNull() ?: firstPointTime
                task.put("task_id", task.optString("task_id").ifBlank { "cqt-import" })
                    .put("name", task.optString("name").ifBlank { name.take(120) })
                    .put("started_at", task.optLong("started_at",
                        if (journal) task.optLong("wall_time_ms", firstPointTime) else firstPointTime))
                    .put("ended_at", task.optLong("ended_at", lastPointTime))
                    .put("location_mode", "CQT")
                TaskDatasetSource(stage, mapOf("captures/input${if (journal) ".cqt.jsonl" else ".cqt.json"}" to archive), task)
            } else {
                if (name.endsWith(".qmdl", true) || name.endsWith(".dlf", true)) {
                    throw IOException("单独的 QMDL/DLF 不包含完整回放索引，请选择完整任务数据包")
                }
                unpack(archive, stage) { job.ensureActive() }
            }
        } catch (error: Exception) { stage.deleteRecursively(); throw error }
    }

    internal fun unpack(archive: File, stage: File, checkCancelled: () -> Unit = {}): TaskDatasetSource {
        ZipFile(archive).use { zip ->
            val entries = zip.entries().asSequence().take(MAX_ENTRIES + 2).toList()
            if (entries.size > MAX_ENTRIES + 1 || entries.map { it.name }.toSet().size != entries.size ||
                entries.any { !safePath(it.name) || it.isDirectory }) throw IOException("任务包目录无效")
            val manifestEntry = zip.getEntry("manifest.json") ?: throw IOException("缺少任务包清单")
            val manifest = JSONObject(zip.getInputStream(manifestEntry).use {
                com.craxiom.networksurvey.ui.rootdiag.readAtMost(it, 8 * 1024 * 1024)?.toString(Charsets.UTF_8)
                    ?: throw IOException("任务包清单过大")
            })
            if (manifest.optInt("schema") != 1 || manifest.optString("format") != "WirelessSignalMeterTask")
                throw IOException("不支持的任务包版本")
            val described = manifest.getJSONArray("entries")
            val expected = linkedMapOf<String, JSONObject>()
            var total = 0L
            for (i in 0 until described.length()) {
                val row = described.getJSONObject(i)
                val path = row.getString("path")
                val bytes = row.getLong("bytes")
                if (!safePath(path) || path == "manifest.json" || expected.put(path, row) != null ||
                    bytes < 0 || bytes > MAX_BYTES - total || !row.getString("sha256").matches(Regex("[a-fA-F0-9]{64}")))
                    throw IOException("任务包清单无效")
                val jsonLimit = when {
                    path == "task.json" || path == "dataset.json" -> 256 * 1024L
                    path == "execution.json" -> 4 * 1024 * 1024L
                    path.endsWith(".cqt-plan") -> 4 * 1024 * 1024L
                    else -> MAX_BYTES
                }
                if (bytes > jsonLimit) throw IOException("任务包元数据过大")
                total += bytes
            }
            if (expected.keys != entries.map { it.name }.filter { it != "manifest.json" }.toSet() ||
                total > stage.usableSpace - 8L * 1024 * 1024) throw IOException("任务包文件不一致或空间不足")
            val files = linkedMapOf<String, File>()
            val destination = File(stage, "content").apply { if (!mkdir()) throw IOException("无法创建任务包目录") }
            for ((path, row) in expected) {
                checkCancelled()
                val target = File(destination, path)
                if (!target.canonicalPath.startsWith(destination.canonicalPath + File.separator)) throw IOException("任务包路径越界")
                target.parentFile?.mkdirs()
                val digest = MessageDigest.getInstance("SHA-256")
                var count = 0L
                zip.getInputStream(zip.getEntry(path)).use { stream -> target.outputStream().use { out ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        checkCancelled()
                        val size = stream.read(buffer)
                        if (size < 0) break
                        count += size
                        if (count > row.getLong("bytes")) throw IOException("任务包文件大小不匹配")
                        digest.update(buffer, 0, size); out.write(buffer, 0, size)
                    }
                } }
                if (count != row.getLong("bytes") || !digest.hex().equals(row.getString("sha256"), true))
                    throw IOException("任务包校验失败")
                files[path] = target
            }
            val task = JSONObject(files["task.json"]?.readText() ?: throw IOException("缺少任务信息"))
            if (task.optString("task_id") != manifest.optString("task_id") ||
                !task.optString("task_id").matches(Regex("[A-Za-z0-9_-]{1,100}"))) throw IOException("任务归属不匹配")
            return TaskDatasetSource(stage, files, task)
        }
    }

    private fun safePath(path: String): Boolean = path.length in 1..512 && !path.contains('\\') &&
        !path.contains(':') && path.split('/').all { it.isNotBlank() && it != "." && it != ".." } &&
        path.none { it.code < 32 }

    private fun addFiles(root: File, prefix: String, files: MutableMap<String, File>, accept: (File) -> Boolean = { true }) {
        root.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") && accept(it) }.forEach {
            if (!it.canonicalPath.startsWith(root.canonicalPath + File.separator)) throw IOException("任务文件路径越界")
            files[prefix + it.relativeTo(root).invariantSeparatorsPath] = it
        }
    }

    internal fun requireRawStopped(context: Context, taskId: String) {
        val root = File(context.noBackupFilesDir, "qmdl")
        val id = File(root, "active.session").takeIf { it.isFile }?.readText()?.trim() ?: return
        if (!id.matches(Regex("[a-f0-9]{32}"))) throw IOException("录制会话标记无效")
        if (JSONObject(File(root, "sessions/$id/session.json").readText()).optString("task_id") == taskId)
            throw IOException("基带录制仍在收尾，请稍后导出")
    }

    private fun countTypeLines(file: File, type: String): Int = file.useLines { lines ->
        lines.count { line -> runCatching {
            val row = JSONObject(line)
            row.optString("type") == type || row.optJSONObject("record")?.optString("type") == type
        }.getOrDefault(false) }
    }
}

private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it.toInt() and 255) }

internal fun MapPointRecord.toTaskJson(): JSONObject = JSONObject()
    .put("type", "map_sample").put("task_id", taskId ?: JSONObject.NULL)
    .put("mission_id", missionId ?: JSONObject.NULL).put("time_ms", timestamp)
    .put("elapsed_ms", elapsedRealtimeMs).put("clock_id", clockId ?: JSONObject.NULL)
    .put("latitude", latitude).put("longitude", longitude)
    .put("location_age_ms", locationAgeMs).put("location_accuracy_m", locationAccuracyM)
    .put("location_provider", locationProvider ?: JSONObject.NULL)
    .put("subscription_id", subscriptionId).put("sim_slot", simSlot)
    .put("rat", netType ?: JSONObject.NULL).put("pci", pci).put("arfcn", earfcn)
    .put("cell_id", cellId).put("gnb_id", gnbId).put("tac", tac)
    .put("mcc", mcc).put("mnc", mnc)
    .put("rsrp_dbm", rsrp.takeIf { it in -160..-20 } ?: JSONObject.NULL)
    .put("sinr_db", sinr.takeIf { it in -40..50 } ?: JSONObject.NULL)
    .put("rsrq_db", rsrq.takeIf { it in -45..10 } ?: JSONObject.NULL)
    .put("remark", remark ?: JSONObject.NULL)
