package com.craxiom.networksurvey.services

import com.craxiom.networksurvey.indoor.CqtEvent
import com.craxiom.networksurvey.indoor.CqtMarkPoint
import com.craxiom.networksurvey.indoor.CqtReader
import com.craxiom.networksurvey.model.MapPointRecord
import java.io.File

/** Task journals span recording volumes. A snapshot only describes the last floor. */
internal fun readCqtSamples(files: List<File>, taskId: String): List<MapPointRecord> {
    val sources = files.filter { it.name.endsWith(".cqt.jsonl") || it.name.endsWith(".cqt.json") }
    val taskFiles = sources.filter { it.parentFile?.parentFile?.name == "location" }.ifEmpty { sources }
    val samples = mutableListOf<MapPointRecord>()
    fun counted(point: CqtMarkPoint) = CqtReader.owned(taskId, point.taskId) && point.isFinite
    fun sample(point: CqtMarkPoint) = MapPointRecord().apply {
        rsrp = point.optInt("rsrp_dbm", -999)
        rsrq = point.optInt("rsrq_db", -999)
        sinr = point.optInt("sinr_db", -999)
        netType = point.optString("rat", "")
    }
    for (pair in taskFiles.groupBy { it.path.substringBeforeLast('.') }.values) {
        val journal = pair.firstOrNull { it.extension == "jsonl" }
        try {
            val events = mutableListOf<CqtEvent>()
            journal?.let { CqtReader.forEachEventIncludingUnterminatedTail(it, taskId) { event -> events += event } }
            val read = CqtReader.fold(events.asSequence()) { _, point -> counted(point) }
            samples += read.marks.map(::sample)
            if (read.acceptedMarks == 0) {
                val snapshot = pair.firstOrNull { it.extension == "json" && it.length() <= 32L * 1024 * 1024 } ?: continue
                val parsed = CqtReader.snapshot(snapshot.readText())
                if (!CqtReader.owned(taskId, parsed.taskId)) continue
                samples += parsed.points.filter(::counted).map(::sample)
            }
        } catch (_: java.io.IOException) {
            // A simultaneous deletion can remove one volume during a list refresh.
        } catch (_: org.json.JSONException) {
            // A truncated compatibility snapshot must not hide other sessions.
        }
    }
    return samples
}
