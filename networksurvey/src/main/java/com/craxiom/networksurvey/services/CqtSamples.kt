package com.craxiom.networksurvey.services

import com.craxiom.networksurvey.model.MapPointRecord
import java.io.File
import org.json.JSONObject

/** Task journals span recording volumes. A snapshot only describes the last floor. */
internal fun readCqtSamples(files: List<File>, taskId: String): List<MapPointRecord> {
    val sources = files.filter { it.name.endsWith(".cqt.jsonl") || it.name.endsWith(".cqt.json") }
    val taskFiles = sources.filter { it.parentFile?.parentFile?.name == "location" }.ifEmpty { sources }
    val samples = mutableListOf<MapPointRecord>()
    fun owned(row: JSONObject) = row.optString("task_id").let { it.isBlank() || it == taskId }
    fun add(point: JSONObject) {
        if (!owned(point) || !point.optDouble("x_px").isFinite() || !point.optDouble("y_px").isFinite()) return
        samples += MapPointRecord().apply {
            rsrp = point.optInt("rsrp_dbm", -999)
            rsrq = point.optInt("rsrq_db", -999)
            sinr = point.optInt("sinr_db", -999)
            netType = point.optString("rat", "")
        }
    }
    for (pair in taskFiles.groupBy { it.path.substringBeforeLast('.') }.values) {
        val start = samples.size
        var floorStart = start
        var found = false
        val journal = pair.firstOrNull { it.extension == "jsonl" }
        try {
            journal?.forEachLine { line ->
                val row = try { JSONObject(line) } catch (_: org.json.JSONException) { return@forEachLine }
                if (!owned(row)) return@forEachLine
                when (row.optString("type")) {
                    "session", "floor_plan" -> floorStart = samples.size
                    "mark" -> row.optJSONObject("point")?.let { add(it); found = samples.size > start }
                    "undo" -> if (samples.size > floorStart) samples.removeAt(samples.lastIndex)
                }
            }
            if (!found) {
                val snapshot = pair.firstOrNull { it.extension == "json" && it.length() <= 32L * 1024 * 1024 } ?: continue
                val row = JSONObject(snapshot.readText())
                if (!owned(row)) continue
                val points = row.optJSONArray("points") ?: continue
                for (index in 0 until points.length()) points.optJSONObject(index)?.let(::add)
            }
        } catch (_: java.io.IOException) {
            // A simultaneous deletion can remove one volume during a list refresh.
        } catch (_: org.json.JSONException) {
            // A truncated compatibility snapshot must not hide other sessions.
        }
    }
    return samples
}
