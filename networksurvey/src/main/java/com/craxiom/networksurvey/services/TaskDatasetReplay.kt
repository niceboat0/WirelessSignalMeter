package com.craxiom.networksurvey.services

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.craxiom.networksurvey.indoor.CqtEvent
import com.craxiom.networksurvey.indoor.CqtFloorRef
import com.craxiom.networksurvey.indoor.CqtReader
import com.craxiom.networksurvey.indoor.CqtUndoStack
import com.craxiom.networksurvey.model.SurveyEvent
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import org.apache.commons.csv.CSVFormat

internal data class TaskReplayRow(val id: Long, val time: Long, val category: String, val data: JSONObject)

internal data class TaskReplayPage(val rows: List<TaskReplayRow>, val hasMore: Boolean)

/** A disposable index keeps playback RAM bounded even when a task contains millions of messages. */
internal class TaskDatasetReplay(val source: TaskDatasetSource) : Closeable {
    private val db = SQLiteDatabase.openOrCreateDatabase(File(source.directory, "replay-index.db"), null)
    var startTime: Long = 0; private set
    var endTime: Long = 0; private set
    var rows: Long = 0; private set
    var invalidLines: Long = 0; private set
    private var imagePath: String? = null
    private var imageBytes: ByteArray? = null
    private val inputs = linkedMapOf<String, RandomAccessFile>()
    private val rowCache = linkedMapOf<Long, String>()
    private var cachedBytes = 0
    internal val openInputCount: Int get() = inputs.size
    val execution: JSONObject? get() = source.files["execution.json"]?.let { JSONObject(it.readText()) }

    init {
        try {
            db.execSQL("CREATE TABLE replay(id INTEGER PRIMARY KEY,time_ms INTEGER NOT NULL,category TEXT NOT NULL,path TEXT NOT NULL,offset INTEGER NOT NULL,bytes INTEGER NOT NULL,kind TEXT NOT NULL,source_key TEXT NOT NULL DEFAULT '',inline_data TEXT)")
            db.execSQL("CREATE INDEX replay_time ON replay(time_ms,id)")
            db.execSQL("CREATE INDEX replay_category_time ON replay(category,time_ms,id)")
            db.execSQL("CREATE INDEX replay_kind_time ON replay(category,kind,source_key,time_ms,id)")
            index()
        } catch (error: Exception) { db.close(); throw error }
    }

    private fun index() {
        db.beginTransaction()
        try {
            val taskStart = source.task.optLong("started_at", 0)
            val begin = source.task.optLong("started_elapsed_ms", -1)
            val initialClock = source.task.optString("clock_id")
            for ((path, file) in source.files) {
                if (path.endsWith(".csv")) {
                    indexCsv(file, path)
                    continue
                }
                if (path.endsWith(".gpx")) {
                    indexGpx(file, path, taskStart)
                    continue
                }
                if (path.endsWith(".cqt.json") && !source.files.containsKey(path.removeSuffix(".json") + ".jsonl")) {
                    indexLegacyCqt(file, path, taskStart)
                    continue
                }
                val base = when {
                    path.startsWith("task-data/") && file.name.startsWith("diagnostics") && file.extension == "jsonl" -> "parameters"
                    path == "events.jsonl" -> "events"
                    path.substringAfterLast('/') == "map_samples.jsonl" || file.name == "map_samples.jsonl" -> "positions"
                    path.endsWith(".cqt.jsonl") -> "indoor"
                    else -> continue
                }
                scanDatasetLines(file) { offset, size, text ->
                    val envelope = try { JSONObject(text) } catch (_: org.json.JSONException) { invalidLines++; return@scanDatasetLines }
                    val data = envelope.optJSONObject("record") ?: envelope
                    val owner = data.optString("task_id").takeUnless { it.isBlank() || it == "null" }
                    if (owner != null && owner != source.task.optString("task_id")) {
                        invalidLines++; return@scanDatasetLines
                    }
                    val type = data.optString("type")
                    if (type in setOf("task_archive_end", "task_metadata", "task_execution_snapshot")) return@scanDatasetLines
                    val elapsed = data.optLong("received_elapsed_ms", data.optLong("elapsed_ms", data.optLong("elapsed_realtime_ms", -1)))
                    val clock = data.optString("clock_id")
                    val point = data.optJSONObject("point")
                    val time = when {
                        point?.optLong("wall_time_ms", 0)?.let { it > 0 } == true -> point.getLong("wall_time_ms")
                        elapsed >= begin && begin >= 0 && clock.isNotBlank() && clock == initialClock -> taskStart + elapsed - begin
                        data.optLong("received_time_ms") > 0 -> data.getLong("received_time_ms")
                        data.optLong("time_ms") > 0 -> data.getLong("time_ms")
                        data.optLong("wall_time_ms") > 0 -> data.getLong("wall_time_ms")
                        data.optLong("t") > 0 -> data.getLong("t")
                        else -> taskStart
                    }
                    val category = when {
                        base == "parameters" && type == "android_map_sample" -> "positions"
                        base == "parameters" && type in signaling -> "signaling"
                        else -> base
                    }
                    db.insertOrThrow("replay", null, ContentValues().apply {
                        put("time_ms", time); put("category", category); put("path", path); put("offset", offset); put("bytes", size)
                        put("kind", type)
                        val keys = when (type) {
                            "serving", "nr_cfg", "nas_mm" -> listOf("sim", "subscription_id", "rat")
                            "nas_pdu", "nas_qos", "nas_release", "nas_reject" -> listOf("sim", "rat", "psi", "ebi")
                            else -> listOf("sim", "subscription_id", "rat", "src", "pci", "arfcn",
                                "earfcn", "cc", "layer", "dir", "psi", "ebi")
                        }
                        put("source_key", keys.joinToString(":") {
                            when (val value = data.opt(it)) {
                                is Number, is String, is Boolean -> value.toString()
                                else -> ""
                            }
                        })
                    })
                    rows++
                    startTime = if (rows == 1L) time else minOf(startTime, time)
                    endTime = maxOf(endTime, time)
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun page(time: Long, category: String, afterId: Long = 0, limit: Int = 100): List<TaskReplayRow> {
        val filter = if (category == "all") "" else " AND category=?"
        val args = mutableListOf(time.toString(), time.toString(), afterId.toString())
        if (category != "all") args += category
        return db.rawQuery("SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay WHERE (time_ms>? OR (time_ms=? AND id>?))$filter ORDER BY time_ms,id LIMIT ${limit.coerceIn(1, 200)}", args.toTypedArray()).use { c ->
            buildList { while (c.moveToNext()) add(readRow(c)) }
        }
    }

    fun pageForward(time: Long, category: String, afterId: Long = 0,
                    limit: Int = 200): TaskReplayPage {
        val size = limit.coerceIn(1, 200)
        val scope = if (category == "events") {
            val placeholders = workbenchEventTypes.joinToString(",") { "?" }
            "(category='events' OR (category='signaling' AND kind IN ($placeholders)))"
        } else "category=?"
        val scopeArgs = if (category == "events") workbenchEventTypes.toList() else listOf(category)
        val args = scopeArgs + listOf(time.toString(), time.toString(), afterId.toString(), (size + 1).toString())
        val rows = db.rawQuery(
            "SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay " +
                "WHERE $scope AND (time_ms>? OR (time_ms=? AND id>?)) " +
                "ORDER BY time_ms,id LIMIT ?",
            args.toTypedArray(),
        ).use { c -> buildList { while (c.moveToNext()) add(readRow(c)) } }
        return TaskReplayPage(rows.take(size), rows.size > size)
    }

    /**
     * Pages backwards from a stable (time, id) cursor so the UI can browse the whole task.
     * The event workbench is a logical timeline: task events and DIAG-derived events live in
     * different physical categories and must share one cursor.
     */
    fun pageBackward(time: Long, category: String, beforeId: Long = Long.MAX_VALUE,
                     limit: Int = 200, inclusive: Boolean = true): TaskReplayPage {
        val size = limit.coerceIn(1, 200)
        val idOperator = if (inclusive) "<=" else "<"
        val scope = if (category == "events") {
            val placeholders = workbenchEventTypes.joinToString(",") { "?" }
            "(category='events' OR (category='signaling' AND kind IN ($placeholders)))"
        } else "category=?"
        val scopeArgs = if (category == "events") workbenchEventTypes.toList() else listOf(category)
        val args = scopeArgs + listOf(time.toString(), time.toString(), beforeId.toString(), (size + 1).toString())
        return db.rawQuery(
            "SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay " +
                "WHERE $scope AND (time_ms<? OR (time_ms=? AND id$idOperator?)) " +
                "ORDER BY time_ms DESC,id DESC LIMIT ?",
            args.toTypedArray(),
        ).use { c ->
            val result = ArrayList<TaskReplayRow>(size + 1)
            while (c.moveToNext()) result += readRow(c)
            TaskReplayPage(result.take(size), result.size > size)
        }
    }

    private fun readRow(c: android.database.Cursor): TaskReplayRow {
        val id = c.getLong(0)
        val cached = rowCache.remove(id)
        val text = cached ?: if (!c.isNull(6)) c.getString(6) else {
            val bytes = ByteArray(c.getInt(5))
            val path = c.getString(3)
            val input = inputs.remove(path) ?: RandomAccessFile(source.files.getValue(path), "r")
            inputs[path] = input
            while (inputs.size > 8) inputs.remove(inputs.keys.first())?.close()
            input.seek(c.getLong(4)); input.readFully(bytes)
            bytes.toString(Charsets.UTF_8)
        }
        if (cached == null) cachedBytes += text.length * 2
        rowCache[id] = text
        while (rowCache.size > 1_024 || cachedBytes > 4 * 1024 * 1024) {
            cachedBytes -= rowCache.remove(rowCache.keys.first())!!.length * 2
        }
        // Consumers enrich rows for display. Never share mutable JSON with cached frames.
        val value = JSONObject(text)
        return TaskReplayRow(id, c.getLong(1), c.getString(2), value.optJSONObject("record") ?: value)
    }

    fun parametersAt(time: Long, since: Long = Long.MIN_VALUE): List<TaskReplayRow> = db.rawQuery(
        """SELECT r.id,r.time_ms,r.category,r.path,r.offset,r.bytes,r.inline_data FROM replay r
            WHERE r.category='parameters' AND r.time_ms<=? AND r.time_ms>=? AND NOT EXISTS (
                SELECT 1 FROM replay n WHERE n.category=r.category AND n.kind=r.kind AND n.source_key=r.source_key
                AND n.time_ms<=? AND (n.time_ms>r.time_ms OR (n.time_ms=r.time_ms AND n.id>r.id)))
            ORDER BY r.time_ms DESC,r.id DESC LIMIT 512""", arrayOf(time.toString(), since.toString(), time.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(readRow(c)) } }

    fun servingSamplesBetween(from: Long, to: Long, limit: Int = 10_000): List<TaskReplayRow> = db.rawQuery(
        "SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay " +
            "WHERE category='parameters' AND kind='serving' AND time_ms>=? AND time_ms<=? " +
            "ORDER BY time_ms,id LIMIT ?",
        arrayOf(from.toString(), to.toString(), limit.coerceIn(1, 50_000).toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(readRow(c)) } }

    fun nasStateAt(time: Long): List<TaskReplayRow> = db.rawQuery(
        """SELECT r.id,r.time_ms,r.category,r.path,r.offset,r.bytes,r.inline_data FROM replay r
            WHERE r.category='signaling' AND r.kind IN ('nas_pdu','nas_qos','nas_mm','nas_release','nas_reject')
            AND r.time_ms<=? AND NOT EXISTS (
                SELECT 1 FROM replay n WHERE n.category=r.category AND n.kind=r.kind AND n.source_key=r.source_key
                AND n.time_ms<=? AND (n.time_ms>r.time_ms OR (n.time_ms=r.time_ms AND n.id>r.id)))
            ORDER BY r.time_ms,r.id LIMIT 512""", arrayOf(time.toString(), time.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(readRow(c)) } }

    fun allRows(category: String, limit: Int): Pair<List<TaskReplayRow>, Boolean> =
        db.rawQuery("SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay WHERE category=? ORDER BY time_ms,id LIMIT ?",
            arrayOf(category, (limit.coerceIn(1, 100_000) + 1).toString())).use { c ->
            val result = mutableListOf<TaskReplayRow>()
            while (c.moveToNext()) result += readRow(c)
            (result.take(limit) to (result.size > limit))
        }

    fun packageEvents(limit: Int = 10_000): Pair<List<SurveyEvent>, Boolean> {
        val (nativeEvents, eventsLimited) = allRows("events", limit + 1)
        val (signalingRows, signalingLimited) = allRows("signaling", limit + 1)
        val selectedSignals = signalingRows.filter {
            it.data.optBoolean("timeline_event") || it.data.optString("type") in setOf(
                "rrc", "nas", "sip", "nas_mm", "nas_release", "ims_state", "ims_reg", "ims_call", "event",
            )
        }
        val merged = (nativeEvents + selectedSignals).distinctBy(TaskReplayRow::id)
            .sortedWith(compareBy<TaskReplayRow> { it.time }.thenBy { it.id })
        val limited = eventsLimited || signalingLimited || merged.size > limit
        return merged.takeLast(limit).map { row ->
            val data = row.data
            val isEvent = data.optString("type") == "task_event"
            val message = data.optString("msg").ifBlank { data.optString("event") }
            SurveyEvent(
                id = if (isEvent) data.optString("id", row.id.toString()) else "diag-${row.id}",
                taskId = data.optString("task_id", source.task.optString("task_id")),
                time = row.time,
                elapsedMs = data.optLong("elapsed_ms", data.optLong("received_elapsed_ms", row.time)),
                clockId = data.optString("clock_id", source.task.optString("clock_id")),
                source = data.optString("source", if (isEvent) "task" else "root_diag"),
                kind = data.optString("kind", data.optString("type")),
                title = data.optString("title").ifBlank { message.ifBlank { data.optString("type") } },
                detail = if (isEvent) data.optString("detail") else
                    listOfNotNull(data.optString("rat").takeIf(String::isNotBlank),
                        message.takeIf(String::isNotBlank),
                        data.optInt("pci", -1).takeIf { it >= 0 }?.let { "PCI $it" },
                        data.optInt("arfcn", -1).takeIf { it >= 0 }?.let { "ARFCN $it" })
                        .joinToString(" · "),
                subscriptionId = data.optInt("subscription_id", -1).takeIf { it >= 0 },
                simSlot = data.optInt("sim_slot", -1).takeIf { it >= 0 },
                rat = data.optString("rat").takeIf(String::isNotBlank),
                pci = data.optInt("pci", -1).takeIf { it >= 0 },
                arfcn = data.optInt("arfcn", -1).takeIf { it >= 0 },
            )
        } to limited
    }

    fun positionAt(time: Long): JSONObject? = db.rawQuery(
        "SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay WHERE category='positions' AND time_ms<=? ORDER BY time_ms DESC,id DESC LIMIT 1",
        arrayOf(time.toString()),
    ).use { c ->
        if (!c.moveToFirst()) return null
        readRow(c).data
    }

    fun indoorAt(time: Long): Pair<JSONObject, List<JSONObject>>? {
        val origin = db.rawQuery("SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay WHERE category='indoor' AND kind IN ('session','floor_plan') AND time_ms<=? ORDER BY time_ms DESC,id DESC LIMIT 1",
            arrayOf(time.toString())).use { c -> if (c.moveToFirst()) readRow(c) else null } ?: return null
        val floor = origin.data.optJSONObject("floor_plan") ?: return null
        val bounds = cqtReplayFloor(floor) ?: return null
        floor.put("_replay_path", db.rawQuery("SELECT path FROM replay WHERE id=?", arrayOf(origin.id.toString())).use {
            it.moveToFirst(); it.getString(0)
        })
        val rows = mutableListOf<JSONObject>()
        db.rawQuery("SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay WHERE category='indoor' AND time_ms<=? AND (time_ms>? OR (time_ms=? AND id>?)) ORDER BY time_ms,id",
            arrayOf(time.toString(), origin.time.toString(), origin.time.toString(), origin.id.toString())).use { c ->
            while (c.moveToNext()) rows += readRow(c).data
        }
        // v2: the newest plan placement at the cursor rides on the floor object replay draws.
        rows.lastOrNull { it.optString("type") == "layer" }?.optJSONObject("layer")?.let { floor.put("layer", it) }
        return floor to cqtReplayMarks(bounds, rows)
    }

    fun indoorImage(floor: JSONObject): ByteArray? {
        val path = CqtReader.planImagePath(floor.optString("_replay_path"), CqtReader.floor(floor)) ?: return null
        if (imagePath == path) return imageBytes
        val file = source.files[path] ?: return null
        imagePath = path
        imageBytes = file.inputStream().use { com.craxiom.networksurvey.ui.rootdiag.readAtMost(it, 4 * 1024 * 1024) }
        return imageBytes
    }

    fun route(time: Long): List<JSONObject> = db.rawQuery(
        "SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay WHERE category='positions' AND time_ms BETWEEN ? AND ? ORDER BY time_ms LIMIT 200",
        arrayOf((time - 60_000).toString(), (time + 60_000).toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(readRow(c).data) } }

    fun allPositions(limit: Int = 50_000) = allRows("positions", limit)

    fun routeRows(time: Long): List<TaskReplayRow> = db.rawQuery(
        "SELECT id,time_ms,category,path,offset,bytes,inline_data FROM " +
            "(SELECT id,time_ms,category,path,offset,bytes,inline_data FROM replay " +
            "WHERE category='positions' AND time_ms<=? ORDER BY time_ms DESC,id DESC LIMIT 2000) " +
            "ORDER BY time_ms,id",
        arrayOf(time.toString()),
    ).use { c -> buildList { while (c.moveToNext()) add(readRow(c)) } }

    private fun indexGpx(file: File, path: String, taskStart: Long) {
        try {
            val parser = org.xmlpull.v1.XmlPullParserFactory.newInstance().newPullParser()
            parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            file.inputStream().use { input ->
                parser.setInput(input, "UTF-8")
                var point: JSONObject? = null
                while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) {
                        if (parser.name == "trkpt") point = JSONObject().put("type", "location")
                            .put("latitude", parser.getAttributeValue(null, "lat").toDouble())
                            .put("longitude", parser.getAttributeValue(null, "lon").toDouble())
                        else if (point != null && parser.name in setOf("time", "wall_time_ms", "elapsed_realtime_ms", "clock_id", "task_id", "provider", "accuracy_m", "age_ms")) {
                            val key = parser.name; point.put(key, parser.nextText())
                        }
                    } else if (parser.eventType == org.xmlpull.v1.XmlPullParser.END_TAG && parser.name == "trkpt") {
                        val row = point
                        if (row != null) {
                            val time = row.optLong("wall_time_ms", 0).takeIf { it > 0 } ?: runCatching {
                                java.time.Instant.parse(row.optString("time")).toEpochMilli()
                            }.getOrDefault(taskStart)
                            row.put("time_ms", time)
                            db.insertOrThrow("replay", null, ContentValues().apply {
                                put("time_ms", time); put("category", "positions"); put("path", path)
                                put("offset", 0); put("bytes", 0); put("kind", "location"); put("inline_data", row.toString())
                            })
                            rows++; startTime = if (rows == 1L) time else minOf(startTime, time); endTime = maxOf(endTime, time)
                        }
                        point = null
                    }
                    parser.next()
                }
            }
        } catch (_: Exception) { invalidLines++ }
    }

    private fun indexCsv(file: File, path: String) {
        val format = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).get()
        file.bufferedReader().use { reader ->
            format.parse(reader).use { csv ->
                require("Timestamp" in csv.headerMap) { "不是信号参数 CSV 文件" }
                for (row in csv) {
                    if (Thread.currentThread().isInterrupted) throw IOException("Replay indexing interrupted")
                    val time = runCatching { java.time.OffsetDateTime.parse(row.get("Timestamp")).toInstant().toEpochMilli() }.getOrNull()
                    if (time == null) { invalidLines++; continue }
                    fun cell(header: String) = if (row.isMapped(header) && row.isSet(header)) row.get(header).takeIf(String::isNotBlank) else null
                    val values = JSONObject()
                    for (header in csv.headerMap.keys) cell(header)?.let { values.put(header, it) }
                    val serving = JSONObject().put("type", "serving").put("time_ms", time)
                        .put("rat", cell("RAT")).put("sim", cell("SIM")?.toIntOrNull() ?: 0)
                        .put("seen_age_ms", 0).put("meas_age_ms", 0)
                    for ((header, key) in mapOf("PCI" to "pci", "ARFCN" to "arfcn", "CellID" to "cid",
                        "TAC" to "tac", "Band" to "band", "RSRP_dBm" to "rsrp", "RSRQ_dB" to "rsrq",
                        "SINR_dB" to "sinr", "RSSI_dBm" to "rssi", "BW_MHz" to "bw_mhz")) {
                        cell(header)?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { serving.put(key, it) }
                    }
                    fun store(category: String, kind: String, data: JSONObject) {
                        db.insertOrThrow("replay", null, ContentValues().apply {
                            put("time_ms", time); put("category", category); put("kind", kind); put("path", path)
                            put("source_key", cell("SIM").orEmpty()); put("offset", 0); put("bytes", 0)
                            put("inline_data", data.toString())
                        })
                        rows++; startTime = if (rows == 1L) time else minOf(startTime, time); endTime = maxOf(endTime, time)
                    }
                    store("parameters", "serving", serving)
                    store("parameters", "csv_sample", JSONObject().put("type", "csv_sample").put("values", values))
                    val latitude = cell("Latitude")?.toDoubleOrNull()
                    val longitude = cell("Longitude")?.toDoubleOrNull()
                    if (latitude != null && longitude != null && latitude.isFinite() && longitude.isFinite() &&
                        latitude in -90.0..90.0 && longitude in -180.0..180.0) {
                        store("positions", "csv_position", JSONObject().put("time_ms", time)
                            .put("latitude", latitude).put("longitude", longitude).put("rat", cell("RAT"))
                            .put("rsrp_dbm", serving.opt("rsrp")).put("rsrq_db", serving.opt("rsrq"))
                            .put("sinr_db", serving.opt("sinr")).put("pci", serving.opt("pci"))
                            .put("arfcn", serving.opt("arfcn")))
                    }
                }
            }
        }
    }

    private fun indexLegacyCqt(file: File, path: String, taskStart: Long) {
        val text = file.inputStream().use { com.craxiom.networksurvey.ui.rootdiag.readAtMost(it, 32 * 1024 * 1024) }
        if (text == null) { invalidLines++; return }
        val snapshot = runCatching { CqtReader.snapshot(text.toString(Charsets.UTF_8)) }.getOrNull()
        if (snapshot == null) { invalidLines++; return }
        if (!CqtReader.owned(source.task.optString("task_id"), snapshot.taskId)) { invalidLines++; return }
        val floor = snapshot.floor ?: return
        fun store(time: Long, kind: String, data: JSONObject) {
            db.insertOrThrow("replay", null, ContentValues().apply {
                put("time_ms", time); put("category", "indoor"); put("kind", kind); put("path", path)
                put("offset", 0); put("bytes", 0); put("inline_data", data.toString())
            })
            rows++; startTime = if (rows == 1L) time else minOf(startTime, time); endTime = maxOf(endTime, time)
        }
        store(taskStart, "session", JSONObject().put("type", "session").put("floor_plan", floor.toJson()))
        for (point in snapshot.points) {
            store(point.wallTimeMs ?: taskStart, "mark", JSONObject().put("type", "mark").put("point", point.toJson()))
        }
    }

    override fun close() {
        try { db.close() } finally {
            inputs.values.forEach { runCatching { it.close() } }
            inputs.clear(); rowCache.clear(); cachedBytes = 0
            source.close()
        }
    }

    companion object {
        val signaling = setOf("rrc", "nas", "nas_pdu", "nas_qos", "nas_mm", "nas_release", "nas_reject", "sip", "event",
            "nr_rach", "lte_rach", "ims_call", "ims_reg", "ims_session", "ims_reg_log", "ims_state", "cell_change", "process_event")
        val workbenchEventTypes = setOf("process_event", "event", "cell_change", "nas_release",
            "ims_call", "ims_reg", "ims_state", "threshold_period")
    }
}

/**
 * Replay draws one floor: the floor of the newest session/floor_plan row at the cursor.
 * Returns its bounds, or null when the floor is not drawable (outside 1..2048 px).
 */
internal fun cqtReplayFloor(floor: JSONObject): CqtFloorRef? =
    CqtReader.floor(floor).takeIf { it.widthPx in 1.0..2048.0 && it.heightPx in 1.0..2048.0 }

/**
 * The marks replay draws on [floor] from the indexed rows after its origin row, in replay
 * order: only marks inside the floor count, and undo removes the newest of them. The point
 * objects are returned as they were read.
 */
internal fun cqtReplayMarks(floor: CqtFloorRef, rows: List<JSONObject>): List<JSONObject> {
    val marks = CqtUndoStack<JSONObject>()
    for (row in rows) when (val event = CqtReader.event(row)) {
        is CqtEvent.Mark -> event.point?.let { if (floor.contains(it)) marks.push(row.getJSONObject("point")) }
        is CqtEvent.Undo -> marks.undo()
        else -> Unit
    }
    return marks.all()
}

/** A partial final line is never accepted as a committed record. */
internal fun scanDatasetLines(file: File, consume: (Long, Int, String) -> Unit) {
    file.inputStream().buffered(64 * 1024).use { input ->
        var offset = 0L
        var start = 0L
        val line = java.io.ByteArrayOutputStream()
        var overlong = false
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (Thread.currentThread().isInterrupted) throw IOException("Replay indexing interrupted")
            for (index in 0 until count) {
                val byte = buffer[index].toInt() and 255
                if (byte == 10) {
                    if (!overlong && line.size() > 0) consume(start, line.size(), line.toString(Charsets.UTF_8.name()))
                    line.reset(); overlong = false; start = offset + 1
                } else if (line.size() < 1_300_000 && !overlong) line.write(byte)
                else { overlong = true; line.reset() }
                offset++
            }
        }
    }
}
