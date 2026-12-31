package com.craxiom.networksurvey.services

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import com.craxiom.networksurvey.BuildConfig
import com.craxiom.networksurvey.ui.rootdiag.RecordIndexSim
import com.craxiom.networksurvey.ui.rootdiag.readAtMost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.math.ceil
import kotlin.math.roundToLong
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Experimental CU 7.x export. Source recordings are never modified or replaced. */
internal object CuTaskExport {
    data class Source(val sim: Int) {
        val label: String get() = if (sim == 0) "未标记订阅" else "DIAG 订阅 $sim"
    }

    suspend fun sources(context: Context, taskId: String): List<Source> = withContext(Dispatchers.IO) {
        val files = TaskDatasetStore.recordingFiles(context, taskId).filter { it.extension in setOf("qmdl", "dlf") }
        check(files.isNotEmpty()) { "请先录制 QMDL，再导出 CU" }
        val found = sortedSetOf<Int>()
        val declaredSims = mutableSetOf<Int>()
        val job = currentCoroutineContext()
        for (directory in files.mapNotNull(File::getParentFile).distinct()) {
            val index = File(directory, "record-index.bin")
            check(index.isFile) { "这份旧录制缺少原始记录索引，请重新录一段后导出 CU" }
            RecordIndexSim.owner(directory)?.optInt("recording_sim", -1)?.takeIf { it in 1..2 }
                ?.let(declaredSims::add)
            val legacy = RecordIndexSim.isLegacy(directory)
            indexRows(index) { entry -> job.ensureActive(); found += RecordIndexSim.normalize(entry.sim, legacy) }
        }
        check(found.isNotEmpty()) { "录制索引没有有效记录" }
        sourceChoices(found, declaredSims)
    }

    internal fun sourceChoices(found: Set<Int>, declaredSims: Set<Int>): List<Source> = when {
        // Current sessions declare the selected primary data subscription.
        // Untagged/global frames are folded into that CU in write().
        declaredSims.size == 1 -> listOf(Source(declaredSims.single()))
        // A task may span a deliberate default-data-SIM change.
        declaredSims.size > 1 -> declaredSims.sorted().map(::Source)
        // A single tagged subscription plus shared records is one source even
        // in older unfiltered recordings. Preserve the choice for actual dual SIM.
        found.any { it in 1..2 } -> found.filter { it in 1..2 }.sorted().map(::Source)
        else -> found.sorted().map(::Source)
    }

    fun fileName(name: String, mode: String?, startedAt: Long, sim: Int): String {
        val clean = name.filter { it.code >= 32 && it !in "\\/:*?\"<>|_" }.trim().take(45)
        val time = SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT).format(Date(startedAt))
        return "${if (mode == "CQT") "CQT" else "DT"}___WSM___${time}_${clean}-D${sim}_MS1.CU"
    }

    suspend fun export(context: Context, taskId: String, sim: Int, destination: Uri) = withContext(Dispatchers.IO) {
        require(sim in 0..2)
        TaskDatasetPackage.prepare(context, taskId).use { source ->
            val stage = File(source.directory, "export.CU")
            stage.outputStream().buffered(256 * 1024).use { write(source, sim, it, Build.MODEL, Build.getRadioVersion().orEmpty()) }
            val output = context.contentResolver.openOutputStream(destination, "wt") ?: throw IOException("无法创建 CU 文件")
            output.use { TaskRecordingExport.copy(stage, it) }
        }
    }

    internal suspend fun write(source: TaskDatasetSource, sim: Int, output: OutputStream,
                               model: String = "", baseband: String = ""): Long {
        val job = currentCoroutineContext()
        val task = source.task
        val start = task.optLong("started_at")
        check(start > 0) { "缺少任务开始时间" }
        val end = task.optLong("ended_at", start).coerceAtLeast(start)
        val indoor = task.optString("location_mode") == "CQT"
        val dbFile = File(source.directory, "cu-frames-${java.util.UUID.randomUUID()}.db")
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.execSQL("CREATE TABLE cu(id INTEGER PRIMARY KEY,t INTEGER NOT NULL,kind INTEGER NOT NULL,payload BLOB,path TEXT,offset INTEGER,bytes INTEGER,indoor INTEGER NOT NULL DEFAULT 0)")
            fun put(time: Long, kind: Int, payload: ByteArray, mark: Boolean = false): Long {
                require(payload.size <= 65535) { "CU 帧内容超过 65535 字节" }
                return db.insertOrThrow("cu", null, ContentValues().apply {
                    put("t", time); put("kind", kind); put("payload", payload); put("indoor", if (mark) 1 else 0)
                })
            }
            var rawCount = 0L
            var network = ""
            var operator = 0
            var firstPosition: JSONObject? = null
            var executionData: JSONObject? = null
            val hasTaskGpx = source.files.keys.any { it.startsWith("task-data/") && it.endsWith(".gpx") }
            val hasDtGpx = source.files.entries.any { (path, file) ->
                file.extension == "gpx" && (!hasTaskGpx || path.startsWith("task-data/"))
            }
            val hasTaskCqt = source.files.keys.any { it.startsWith("task-data/") && it.endsWith(".cqt.jsonl") }
            val indoorOriginMeters = if (indoor) cqtOriginMeters(source.files, task.optString("task_id"), hasTaskCqt) else null
            val rawFiles = source.files.filter { (path, file) -> path.startsWith("raw/") && file.extension in setOf("qmdl", "dlf") }
            check(rawFiles.isNotEmpty()) { "没有 QMDL 原始记录，无法生成 CU" }
            /* TestInfo is emitted before the frame scan below. Resolve the first
             * valid DT position up front so the standard XML carries the same
             * origin as the 228-byte CU header. */
            if (!indoor) {
                val firstGpx = source.files.entries.firstOrNull { (path, file) ->
                    file.extension == "gpx" && (!hasTaskGpx || path.startsWith("task-data/"))
                }?.value
                firstGpx?.let { file ->
                    cuGpx(file) { _, point -> if (firstPosition == null) firstPosition = point }
                }
                if (firstPosition == null && !hasDtGpx) {
                    source.files["map_samples.jsonl"]?.let { file ->
                        scanDatasetLines(file) { _, _, text ->
                            if (firstPosition == null) {
                                val point = JSONObject(text)
                                if (mapSampleMatchesSim(point, sim) && validCoordinate(point)) firstPosition = point
                            }
                        }
                    }
                }
            }
            db.beginTransaction()
            try {
                val indexedDirectories = rawFiles.values.mapNotNull(File::getParentFile).distinct()
                for (directory in indexedDirectories) {
                    job.ensureActive()
                    val index = File(directory, "record-index.bin")
                    check(index.isFile) { "这份旧录制缺少原始记录索引，请重新录一段后导出 CU" }
                    val volumes = rawFiles.entries.filter { it.value.parentFile == directory }.associateBy {
                        it.value.name.substringAfter("part-").substringBefore('.').toIntOrNull()
                    }
                    // Old recordings stored 0/1 for SIM1/SIM2 and 2 for untagged.
                    val legacy = RecordIndexSim.isLegacy(directory)
                    indexRows(index) { row ->
                        job.ensureActive()
                        val rowSim = RecordIndexSim.normalize(row.sim, legacy)
                        if (rowSim != sim && !(sim in 1..2 && rowSim == 0)) return@indexRows
                        val volume = volumes[row.segment] ?: throw IOException("CU 原始卷缺失：${row.segment}")
                        val original = volume.value
                        val path = volume.key
                        check(row.offset <= original.length() && row.bytes <= original.length() - row.offset) {
                            "原始记录尾部尚未完整保存，无法导出 CU"
                        }
                        db.insertOrThrow("cu", null, ContentValues().apply {
                            put("t", row.time); put("kind", 3); put("path", path)
                            put("offset", row.offset); put("bytes", row.bytes)
                        })
                        rawCount++
                    }
                }
                check(rawCount > 0) { "该订阅没有有效原始记录" }
                source.files["execution.json"]?.let { file ->
                    val execution = JSONObject(file.readText())
                    executionData = execution
                    val steps = execution.optJSONObject("plan")?.optJSONArray("steps")
                    val types = (0 until (steps?.length() ?: 0)).mapNotNull { n -> steps?.optJSONObject(n) }
                        .associateBy { it.optString("id") }
                    val attempts = execution.optJSONArray("attempts")
                    for (i in 0 until (attempts?.length() ?: 0)) {
                        job.ensureActive()
                        val attempt = attempts?.optJSONObject(i) ?: continue
                        val step = types[attempt.optString("step_id")] ?: continue
                        val code = when (step.optString("protocol")) {
                            "FTP" -> if (step.optBoolean("upload")) 0x1011 else 0x100f
                            "HTTP", "WebDAV" -> if (step.optBoolean("upload")) 0x100d else 0x100b
                            else -> null
                        }
                        val rateType = cuRateType(step.optString("protocol"), step.optBoolean("upload"))
                        val began = attempt.optLong("started_at_ms", start)
                        val ended = attempt.optLong("ended_at_ms", began).coerceAtLeast(began)
                        if (code != null) {
                            put(began, 13, le(2).putShort(code.toShort()).array())
                            put(ended, 13, le(2).putShort((code + 1).toShort()).array())
                        }
                        val bytes = attempt.optLong("bytes", -1L)
                        val seconds = attempt.optDouble("seconds", Double.NaN)
                        if (rateType != null && bytes >= 0 && seconds.isFinite() && seconds > 0.0) {
                            throughputFrames(bytes, began, ended, seconds).forEach { (time, rate) ->
                                put(time, rateType, throughputPayload(rate))
                            }
                        }
                    }
                    val outcome = execution.optString("outcome").ifBlank { task.optString("outcome") }
                    if (outcome.isNotBlank() && outcome != "Running") {
                        put(end, 13, le(2).putShort(testEndLabel(outcome).toShort()).array())
                    }
                }
                val testInfo = testInfoXml(task, executionData, model, indoor, firstPosition)
                check(testInfo.size <= 65535) { "CU 测试信息超过单帧上限，请减少测试项目后重试" }
                put(start, 19, testInfo)
                val recordingOutcome = task.optString("recording_outcome")
                val logEnd = if (recordingOutcome in setOf("Failed", "Interrupted")) 0x101A else 0x1019
                put(end, 13, le(2).putShort(logEnd.toShort()).array())

                for ((path, file) in source.files) {
                    job.ensureActive()
                    when {
                        path == "events.jsonl" -> scanDatasetLines(file) { _, _, text ->
                            job.ensureActive()
                            val event = JSONObject(text)
                            standardEventCode(event)?.let { code ->
                                val detail = sequenceOf("event_info", "eventInfo", "detail", "title")
                                    .map { event.optString(it) }.firstOrNull(String::isNotBlank).orEmpty()
                                put(event.optLong("time_ms", start), 12, cuEventPayload(code, detail))
                            }
                        }
                        file.name.startsWith("diagnostics-") && file.extension == "jsonl" -> scanDatasetLines(file) { _, _, text ->
                            job.ensureActive()
                            val value = JSONObject(text)
                            val row = value.optJSONObject("record") ?: value
                            if (row.optString("type") == "serving" && row.optInt("sim") == sim) {
                                val rat = row.optString("rat")
                                if (rat in setOf("LTE", "NR") && rat !in network.split('/')) network = listOf(network, rat).filter(String::isNotBlank).joinToString("/")
                                val mcc = row.optInt("mcc", -1)
                                val mnc = row.optInt("mnc", -1)
                                if (mcc == 460) operator = when (mnc) {
                                    1, 6, 9, 10 -> 1
                                    0, 2, 4, 7, 8, 13 -> 2
                                    3, 5, 11, 12 -> 3
                                    else -> 0
                                }
                            }
                        }
                        !indoor && file.extension == "gpx" && (!hasTaskGpx || path.startsWith("task-data/")) -> cuGpx(file) { time, point ->
                            job.ensureActive()
                            if (firstPosition == null) firstPosition = point
                            put(time, 1, gps(point))
                        }
                        !indoor && path == "map_samples.jsonl" && !hasDtGpx -> scanDatasetLines(file) { _, _, text ->
                            job.ensureActive()
                            val point = JSONObject(text)
                            if (mapSampleMatchesSim(point, sim) && validCoordinate(point)) {
                                put(point.optLong("time_ms", start), 1, gps(point))
                            }
                        }
                        indoor && path.endsWith(".cqt.jsonl") && (!hasTaskCqt || path.startsWith("task-data/")) -> {
                            var floor: JSONObject? = null
                            val marks = mutableListOf<List<Long>>()
                            scanDatasetLines(file) { _, _, text ->
                                job.ensureActive()
                                val row = JSONObject(text)
                                val time = row.optLong("wall_time_ms", start)
                                when (row.optString("type")) {
                                    "session", "floor_plan" -> {
                                        floor = row.optJSONObject("floor_plan")
                                        marks.clear()
                                        floor?.let { plan ->
                                            val scale = plan.optDouble("meters_per_pixel").takeIf { it.isFinite() && it > 0 } ?: 0.0
                                            val name = plan.optString("file")
                                            val imagePath = path.substringBeforeLast('/') + "/" + name
                                            val image = source.files[imagePath]?.takeIf { name.matches(Regex("[A-Za-z0-9_.-]{1,120}")) }
                                                ?.inputStream()?.use { readAtMost(it, 4 * 1024 * 1024) }
                                            val imageType = when {
                                                image?.take(2) == listOf(0x42.toByte(), 0x4d.toByte()) -> 0
                                                image?.take(4) == listOf(0x89.toByte(), 0x50.toByte(), 0x4e.toByte(), 0x47.toByte()) -> 2
                                                else -> 1
                                            }
                                            val planFrame = le(145).putFloat(scale.toFloat()).put(imageType.toByte())
                                            fixed(planFrame, plan.optString("source_name").takeUnless { it == "null" }.orEmpty(), 128)
                                            planFrame.putInt(plan.optInt("width_px")).putInt(plan.optInt("height_px")).putInt(image?.size ?: 0)
                                            put(time, 16, planFrame.array())
                                            if (image != null) {
                                                val count = (image.size + 59_999) / 60_000
                                                check(count <= 255)
                                                for (i in 0 until count) {
                                                    val from = i * 60_000
                                                    val size = minOf(60_000, image.size - from)
                                                    job.ensureActive()
                                                    put(time, 20, le(2 + size).put((i + 1).toByte())
                                                        .put((if (i + 1 == count) 0 else 1).toByte())
                                                        .put(image, from, size).array())
                                                }
                                            }
                                        }
                                    }
                                    "mark" -> row.optJSONObject("point")?.let { point ->
                                        val plan = floor ?: return@let
                                        val scale = plan.optDouble("meters_per_pixel")
                                        val x = point.optDouble("x_px")
                                        val y = point.optDouble("y_px")
                                        val height = plan.optDouble("height_px")
                                        val ids = mutableListOf<Long>()

                                        check(scale.isFinite() && scale > 0) {
                                            timber.log.Timber.w(
                                                "CU CQT export blocked: missing floor scale task=%s",
                                                task.optString("task_id"),
                                            )
                                            "CQT 楼层图未设置米/像素比例尺，无法导出室内相对坐标。请先设置比例尺再导出 CU。"
                                        }
                                        if (scale.isFinite() && scale > 0 && x in 0.0..plan.optDouble("width_px") && y in 0.0..height) {
                                            val absoluteX = x * scale
                                            val absoluteY = (height - y) * scale
                                            val origin = indoorOriginMeters ?: (absoluteX to absoluteY)
                                            ids += put(
                                                point.optLong("wall_time_ms", time),
                                                1,
                                                le(22)
                                                    .putFloat((absoluteX - origin.first).toFloat())
                                                    .putFloat((absoluteY - origin.second).toFloat())
                                                    .putFloat(0f).putFloat(0f).putFloat(0f)
                                                    .putShort(satelliteCount(point).toShort()).array(),
                                                true,
                                            )
                                        }
                                        marks += ids
                                    }
                                    "undo" -> {
                                        if (marks.isNotEmpty()) marks.removeAt(marks.lastIndex).forEach {
                                            db.delete("cu", "id=?", arrayOf(it.toString()))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            db.execSQL("CREATE INDEX cu_time ON cu(t,id)")
            val services = source.files["execution.json"]?.let { JSONObject(it.readText()).optJSONObject("plan")?.optJSONArray("steps") }
            val serviceCodes = (0 until (services?.length() ?: 0)).mapNotNull { i ->
                val item = services?.optJSONObject(i) ?: return@mapNotNull null
                when (item.optString("protocol")) {
                    "FTP" -> if (item.optBoolean("upload")) "4" else "3"
                    "HTTP", "WebDAV" -> if (item.optBoolean("upload")) "10" else "9"
                    else -> null
                }
            }.distinct().joinToString("/")
            output.write(header(task, model, baseband, indoor, network, operator, serviceCodes, firstPosition))
            val inputs = object : LinkedHashMap<String, RandomAccessFile>(8, 0.75f, true), Closeable {
                fun input(path: String): RandomAccessFile {
                    val opened = getOrPut(path) { RandomAccessFile(source.files.getValue(path), "r") }
                    if (size > 4) remove(keys.first())?.close()
                    return opened
                }
                override fun close() { values.forEach { runCatching { it.close() } }; clear() }
            }
            inputs.use {
                db.rawQuery("SELECT t,kind,payload,path,offset,bytes FROM cu ORDER BY t,CASE WHEN kind=19 THEN 0 ELSE 1 END,id", null).use { rows ->
                    while (rows.moveToNext()) {
                        job.ensureActive()
                        val kind = rows.getInt(1)
                        val payload = if (kind != 3) rows.getBlob(2) else {
                            val path = rows.getString(3)
                            val size = rows.getInt(5)
                            check(size in 12..131083) { "原始帧长度无效" }
                            val bytes = ByteArray(size)
                            inputs.input(path).apply { seek(rows.getLong(4)); readFully(bytes) }
                            if (path.endsWith(".qmdl")) validateQmdl(bytes) else frameDlf(bytes)
                        }
                        frame(output, kind, rows.getLong(0), payload)
                    }
                }
            }
            output.flush()
            return rawCount
        } finally { db.close(); dbFile.delete() }
    }

    internal data class IndexRow(val time: Long, val offset: Long, val segment: Int, val bytes: Int, val sim: Int)

    private fun indexRows(file: File, consume: (IndexRow) -> Unit) {
        check(file.length() % 48 == 0L) { "原始录制索引不完整" }
        file.inputStream().buffered(64 * 1024).use { input ->
            val bytes = ByteArray(48)
            var sequence = 0L
            while (true) {
                val first = input.read()
                if (first < 0) break
                bytes[0] = first.toByte()
                var at = 1
                while (at < bytes.size) {
                    val count = input.read(bytes, at, bytes.size - at)
                    check(count > 0) { "原始索引尾部不完整" }
                    at += count
                }
                val row = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val next = row.long; val offset = row.long; val time = row.long
                row.long
                val segment = row.int; val size = row.int; val sim = row.int
                check(next > sequence && offset >= 0 && time > 0 && segment > 0 && size > 0 && sim in 0..2) { "原始索引内容无效" }
                sequence = next
                consume(IndexRow(time, offset, segment, size, sim))
            }
        }
    }

    internal fun header(task: JSONObject, model: String, baseband: String, indoor: Boolean,
                        network: String, operator: Int, services: String, position: JSONObject?): ByteArray {
        val data = le(228).put(0x72)
        /* CU V7.2 readers dispatch on the standard DL vendor tag. The WSM
         * version stays in the device field, which is the field shown by
         * compatible road-test tools and is still bounded to eight bytes. */
        fixed(data, "DL", 4); fixed(data, "WSM${BuildConfig.VERSION_NAME}", 8)
        time(data, task.getLong("started_at"))
        data.putFloat(position?.optDouble("longitude")?.toFloat() ?: 0f)
            .putFloat(position?.optDouble("latitude")?.toFloat() ?: 0f).put((if (indoor) 2 else 1).toByte())
            .putFloat(position?.optDouble("altitude", 0.0)?.toFloat() ?: 0f)
            .put((if (indoor) 1 else 0).toByte()).put(1)
        fixed(data, baseband, 20)
        data.put(1).putInt(0).put(ByteArray(3)).put(1)
        fixed(data, model, 32); data.put(operator.toByte()); fixed(data, network, 20); fixed(data, services, 30)
        data.put(ByteArray(80))
        check(data.position() == 228)
        return data.array()
    }

    private fun testInfoXml(task: JSONObject, execution: JSONObject?, model: String,
                            indoor: Boolean, position: JSONObject?): ByteArray {
        fun esc(value: String): String = value
            .replace("&", "&amp;").replace("<", "&lt;")
            .replace(">", "&gt;").replace("\"", "&quot;")
            .replace("'", "&apos;")
            .filter { it == '\n' || it == '\r' || it == '\t' || it >= ' ' }
        val plan = execution?.optJSONObject("plan")
        val taskId = task.optString("task_id").ifBlank { "wsm" }
        val planId = execution?.optString("plan_id")?.takeIf { it.isNotBlank() }
            ?: execution?.optJSONObject("plan")?.optString("id")?.takeIf { it.isNotBlank() }
            ?: "-9999"
        val name = task.optString("name").ifBlank { "WirelessSignalMeter" }
        val planName = plan?.optString("name")?.takeIf { it.isNotBlank() } ?: name
        val longitude = position?.optDouble("longitude")?.takeIf { it.isFinite() }?.toString() ?: "0"
        val latitude = position?.optDouble("latitude")?.takeIf { it.isFinite() }?.toString() ?: "0"
        val testType = if (indoor) 1 else 0
        return """
            <TestInfo>
              <DeviceID>{${esc(taskId)}}</DeviceID>
              <Vendor>0</Vendor>
              <DeviceType>2</DeviceType>
              <DeviceModel>${esc(model.ifBlank { Build.MODEL })}</DeviceModel>
              <TestPlanID>${esc(planId)}</TestPlanID>
              <TestPlanName>${esc(planName)}</TestPlanName>
              <TestType>$testType</TestType>
              <TestLevel>-9999</TestLevel>
              <Testscenario>-9999</Testscenario>
              <Address>WirelessSignalMeter</Address>
              <SecondAddress>Null</SecondAddress>
              <Longitude>${esc(longitude)}</Longitude>
              <Latitude>${esc(latitude)}</Latitude>
              <TestPoint>0</TestPoint>
              <Tester>WirelessSignalMeter</Tester>
              <MOT>-9999</MOT>
              <MOT_GUID>Null</MOT_GUID>
              <Number></Number>
            </TestInfo>
        """.trimIndent().toByteArray(Charsets.UTF_8)
    }

    /** Standard CU throughput frame types, sampled at one-second intervals. */
    private fun cuRateType(protocol: String, upload: Boolean): Int? = when (protocol) {
        "FTP" -> if (upload) 5 else 4
        "HTTP", "WebDAV" -> if (upload) 11 else 10
        else -> null
    }

    /**
     * The observed CU rate records contain (bytes/s, bits/s), once per second for the
     * duration of a transfer. We only have an aggregate byte count, so a constant
     * measured rate is a truthful interpolation rather than a fabricated live sample.
     */
    private fun throughputFrames(totalBytes: Long, began: Long, ended: Long, measuredSeconds: Double): List<Pair<Long, Long>> {
        val measured = measuredSeconds.takeIf { it.isFinite() && it > 0.0 }
            ?: (ended.coerceAtLeast(began + 1) - began).coerceAtLeast(1) / 1000.0
        val cadenceEnd = maxOf(ended, began + ceil(measured * 1000.0).toLong())
        val count = ceil((cadenceEnd - began).coerceAtLeast(1) / 1000.0).toInt().coerceAtLeast(1)
        val rate = (totalBytes.coerceAtLeast(0) / measured).roundToLong()
        return (1..count).map { index -> minOf(cadenceEnd, began + index * 1000L) to rate }
    }

    private fun throughputPayload(bytesPerSecond: Long): ByteArray {
        val bytes = bytesPerSecond.coerceIn(0L, 0xffffffffL)
        val bits = (bytesPerSecond * 8.0).roundToLong().coerceIn(0L, 0xffffffffL)
        return le(8).putInt(bytes.toInt()).putInt(bits.toInt()).array()
    }

    private fun cuEventPayload(code: Int, detail: String): ByteArray = le(22).apply {
        putShort(code.toShort())
        val bytes = detail.toByteArray(Charset.forName("GBK"))
        val length = minOf(bytes.size, 20)
        put(bytes, 0, length).put(ByteArray(20 - length))
    }.array()

    private fun testEndLabel(outcome: String): Int =
        if (outcome == "Completed") 0x101B else 0x101C

    /**
     * Only map an explicitly supplied CU business event code. Task lifecycle
     * events are labels (type=13), so guessing a type=12 code from their title
     * would make compatible CU readers interpret a control marker as a business
     * event. Unknown task events remain available in the type=19 JSON frame.
     */
    private fun standardEventCode(event: JSONObject): Int? {
        val value = sequenceOf("event_code", "eventCode", "cu_event_code")
            .mapNotNull { key -> event.opt(key).takeUnless { it == null || it == JSONObject.NULL } }
            .firstOrNull() ?: return null
        val code = when (value) {
            is Number -> value.toInt()
            else -> value.toString().trim().let { text ->
                if (text.startsWith("0x", ignoreCase = true)) text.substring(2).toIntOrNull(16)
                else text.toIntOrNull() ?: text.toIntOrNull(16)
            }
        } ?: return null
        return code.takeIf { it in 0..0xffff }
    }

    private fun mapSampleMatchesSim(point: JSONObject, sim: Int): Boolean {
        val slot = point.optInt("sim_slot", -1)
        return when (sim) {
            0 -> slot < 0
            1 -> slot == 0
            2 -> slot == 1
            else -> false
        }
    }

    private fun validCoordinate(point: JSONObject): Boolean {
        val latitude = point.optDouble("latitude", Double.NaN)
        val longitude = point.optDouble("longitude", Double.NaN)
        return latitude.isFinite() && longitude.isFinite() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0
    }

    internal fun frame(output: OutputStream, kind: Int, timeMs: Long, payload: ByteArray) {
        require(kind in 1..255 && payload.size <= 65535)
        val header = le(11).put(kind.toByte()); time(header, timeMs); header.putShort(payload.size.toShort())
        output.write(header.array()); output.write(payload)
    }

    private fun time(buffer: ByteBuffer, timeMs: Long) {
        require(timeMs >= 0 && timeMs / 1000 <= 0xffffffffL)
        buffer.putInt((timeMs / 1000).toInt()).putInt((timeMs % 1000 * 1000).toInt())
    }

    private fun fixed(buffer: ByteBuffer, text: String, size: Int) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        var length = minOf(size, bytes.size)
        if (length < bytes.size) while (length > 0 && (bytes[length].toInt() and 0xc0) == 0x80) length--
        buffer.put(bytes, 0, length).put(ByteArray(size - length))
    }

    internal fun validateQmdl(bytes: ByteArray): ByteArray {
        check(bytes.lastOrNull()?.toInt()?.and(255) == 0x7e) { "QMDL 存在不完整帧" }
        val decoded = java.io.ByteArrayOutputStream()
        var escape = false
        for (i in 0 until bytes.lastIndex) {
            val b = bytes[i].toInt() and 255
            check(b != 0x7e) { "QMDL 索引跨越多个帧" }
            if (escape) { decoded.write(b xor 0x20); escape = false }
            else if (b == 0x7d) escape = true else decoded.write(b)
        }
        val raw = decoded.toByteArray()
        check(!escape && raw.size >= 18 && raw[0] == 0x10.toByte() && raw[1] == 0.toByte()) { "QMDL 帧封装无效" }
        val length = (raw[2].toInt() and 255) or ((raw[3].toInt() and 255) shl 8)
        check(length + 6 == raw.size && length == ((raw[4].toInt() and 255) or ((raw[5].toInt() and 255) shl 8))) { "QMDL 帧长度不一致" }
        var crc = 0xffff
        for (b in raw) crc = crcByte(crc, b.toInt() and 255)
        check(crc == 0xf0b8) { "QMDL 帧 CRC 校验失败" }
        check(bytes.size <= 65535) { "芯片原始帧超过 CU 单帧上限" }
        return bytes
    }

    internal fun frameDlf(record: ByteArray): ByteArray {
        check(record.size in 12..65535 && ((record[0].toInt() and 255) or ((record[1].toInt() and 255) shl 8)) == record.size) { "原始记录长度无效" }
        val out = java.io.ByteArrayOutputStream(record.size + 8)
        var crc = 0xffff
        fun escaped(b: Int) { if (b == 0x7d || b == 0x7e) { out.write(0x7d); out.write(b xor 0x20) } else out.write(b) }
        for (b in byteArrayOf(0x10, 0, record.size.toByte(), (record.size shr 8).toByte()) + record) {
            val value = b.toInt() and 255; crc = crcByte(crc, value); escaped(value)
        }
        crc = crc xor 0xffff
        escaped(crc and 255); escaped(crc shr 8); out.write(0x7e)
        check(out.size() <= 65535) { "芯片原始帧超过 CU 单帧上限" }
        return out.toByteArray()
    }

    private fun crcByte(before: Int, byte: Int): Int {
        var crc = before xor byte
        repeat(8) { crc = (crc ushr 1) xor if (crc and 1 != 0) 0x8408 else 0 }
        return crc
    }

    private fun gps(point: JSONObject): ByteArray = le(22).putFloat(point.getDouble("longitude").toFloat())
        .putFloat(point.getDouble("latitude").toFloat()).putFloat(point.optDouble("altitude", 0.0).toFloat())
        .putFloat(0f).putFloat((point.optDouble("speed_mps", 0.0) * 3.6).toFloat()).putShort(satelliteCount(point).toShort()).array()

    internal fun cqtOriginMeters(files: Map<String, File>, taskId: String, hasTaskCqt: Boolean): Pair<Double, Double>? {
        data class Candidate(val time: Long, val xMeters: Double, val yMeters: Double)
        val candidates = mutableListOf<Candidate>()
        val journals = files.entries.filter { (path, file) ->
            file.extension == "jsonl" && path.endsWith(".cqt.jsonl") && (!hasTaskCqt || path.startsWith("task-data/"))
        }
        for ((path, file) in journals) {
            var floor: JSONObject? = null
            var floorStart = candidates.size
            scanDatasetLines(file) { _, _, text ->
                val row = runCatching { JSONObject(text) }.getOrNull() ?: return@scanDatasetLines
                if (row.optString("task_id").let { it.isNotBlank() && it != taskId }) return@scanDatasetLines
                when (row.optString("type")) {
                    "session", "floor_plan" -> {
                        floor = row.optJSONObject("floor_plan")
                        floorStart = candidates.size
                    }
                    "mark" -> {
                        val point = row.optJSONObject("point") ?: return@scanDatasetLines
                        val plan = floor ?: return@scanDatasetLines
                        val x = point.optDouble("x_px", Double.NaN)
                        val y = point.optDouble("y_px", Double.NaN)
                        val width = plan.optDouble("width_px", Double.NaN)
                        val height = plan.optDouble("height_px", Double.NaN)
                        val scale = plan.optDouble("meters_per_pixel", Double.NaN)
                        if (x !in 0.0..width || y !in 0.0..height || !x.isFinite() || !y.isFinite()) return@scanDatasetLines
                        check(scale.isFinite() && scale > 0) {
                            timber.log.Timber.w("CU CQT export blocked: missing floor scale task=%s", taskId)
                            "CQT 楼层图未设置米/像素比例尺，无法导出室内相对坐标。请先设置比例尺再导出 CU。"
                        }
                        candidates += Candidate(point.optLong("wall_time_ms", row.optLong("wall_time_ms")),
                            x * scale, (height - y) * scale)
                    }
                    "undo" -> if (candidates.size > floorStart) candidates.removeAt(candidates.lastIndex)
                }
            }
        }
        val first = candidates.minByOrNull { it.time } ?: return null
        timber.log.Timber.i("CU CQT relative origin selected task=%s time_ms=%d", taskId, first.time)
        return first.xMeters to first.yMeters
    }

    private fun satelliteCount(point: JSONObject): Int {
        val count = point.optInt("satellite_count", -1).takeIf { it >= 0 }
            ?: point.optJSONObject("gnss")?.optInt("satellite_count", -1)?.takeIf { it >= 0 }
            ?: 0
        return count.coerceIn(0, 65535)
    }

    private fun cuGpx(file: File, consume: (Long, JSONObject) -> Unit) {
        val parser = org.xmlpull.v1.XmlPullParserFactory.newInstance().newPullParser()
        parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        file.inputStream().use { input ->
            parser.setInput(input, "UTF-8")
            var point: JSONObject? = null
            while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    org.xmlpull.v1.XmlPullParser.START_TAG -> when (parser.name) {
                        "trkpt" -> point = JSONObject().put("latitude", parser.getAttributeValue(null, "lat").toDouble())
                            .put("longitude", parser.getAttributeValue(null, "lon").toDouble())
                        "time", "wall_time_ms", "ele", "speed_mps" -> if (point != null) {
                            point.put(if (parser.name == "ele") "altitude" else parser.name, parser.nextText())
                        }
                        "satellite_count", "satellites", "sat", "num_sats", "used_in_fix" -> if (point != null) {
                            parser.nextText().toIntOrNull()?.takeIf { it in 0..65535 }
                                ?.let { point.put("satellite_count", it) }
                        }
                    }
                    org.xmlpull.v1.XmlPullParser.END_TAG -> if (parser.name == "trkpt") {
                        point?.let {
                            val time = it.optLong("wall_time_ms").takeIf { t -> t > 0 }
                                ?: java.time.Instant.parse(it.getString("time")).toEpochMilli()
                            if (it.optDouble("latitude") in -90.0..90.0 && it.optDouble("longitude") in -180.0..180.0) consume(time, it)
                        }
                        point = null
                    }
                }
                parser.next()
            }
        }
    }

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
}
