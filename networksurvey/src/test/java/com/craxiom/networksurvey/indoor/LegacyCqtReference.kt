package com.craxiom.networksurvey.indoor

import com.craxiom.networksurvey.services.scanDatasetLines
import org.json.JSONObject
import java.io.File

/**
 * Frozen copies of the CQT journal folds that lived inline at origin/main 2dfc6e3, kept only so
 * the shared reader can be compared against them. The SQLite/CU writer around each fold is
 * replaced by plain lists; the event handling itself is copied line for line.
 *
 * Do not "fix" anything here: these are the behaviour the refactor must keep.
 */
internal object LegacyCqtReference {

    /**
     * `CuTaskExport.write`, branch `indoor && path.endsWith(".cqt.jsonl")`.
     * Returns the surviving frames in insertion order, rendered by [CqtFrameText].
     */
    fun cuJournalFrames(file: File, path: String, start: Long, origin: Pair<Double, Double>?,
                        images: Map<String, ByteArray>): List<String> {
        val frames = linkedMapOf<Long, String>()
        var nextId = 1L
        fun put(time: Long, text: String): Long { val id = nextId++; frames[id] = text; return id }
        var floor: JSONObject? = null
        val marks = mutableListOf<List<Long>>()
        scanDatasetLines(file) { _, _, text ->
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
                        val image = images[imagePath]?.takeIf { name.matches(Regex("[A-Za-z0-9_.-]{1,120}")) }
                        val imageType = when {
                            image?.take(2) == listOf(0x42.toByte(), 0x4d.toByte()) -> 0
                            image?.take(4) == listOf(0x89.toByte(), 0x50.toByte(), 0x4e.toByte(), 0x47.toByte()) -> 2
                            else -> 1
                        }
                        put(time, CqtFrameText.plan(time, scale.toFloat(), imageType,
                            plan.optString("source_name").takeUnless { it == "null" }.orEmpty(),
                            plan.optInt("width_px"), plan.optInt("height_px"), image?.size ?: 0))
                        if (image != null) {
                            val count = (image.size + 59_999) / 60_000
                            check(count <= 255)
                            for (i in 0 until count) {
                                val from = i * 60_000
                                val size = minOf(60_000, image.size - from)
                                put(time, CqtFrameText.chunk(time, i + 1, if (i + 1 == count) 0 else 1, size))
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
                        "CQT 楼层图未设置米/像素比例尺，无法导出室内相对坐标。请先设置比例尺再导出 CU。"
                    }
                    if (scale.isFinite() && scale > 0 && x in 0.0..plan.optDouble("width_px") && y in 0.0..height) {
                        val absoluteX = x * scale
                        val absoluteY = (height - y) * scale
                        val o = origin ?: (absoluteX to absoluteY)
                        val markTime = point.optLong("wall_time_ms", time)
                        ids += put(markTime, CqtFrameText.mark(markTime, (absoluteX - o.first).toFloat(),
                            (absoluteY - o.second).toFloat(), legacySatelliteCount(point)))
                    }
                    marks += ids
                }
                "undo" -> {
                    if (marks.isNotEmpty()) marks.removeAt(marks.lastIndex).forEach { frames.remove(it) }
                }
            }
        }
        return frames.values.toList()
    }

    /** `CuTaskExport.satelliteCount` at 2dfc6e3. */
    fun legacySatelliteCount(point: JSONObject): Int {
        val count = point.optInt("satellite_count", -1).takeIf { it >= 0 }
            ?: point.optJSONObject("gnss")?.optInt("satellite_count", -1)?.takeIf { it >= 0 }
            ?: 0
        return count.coerceIn(0, 65535)
    }

    /**
     * `TaskDatasetReplay.indoorAt`, the fold after the origin row. [rows] are the indexed
     * `indoor` rows in replay order (time, then insertion); [time] is the cursor.
     */
    fun replayIndoorAt(rows: List<Pair<Long, JSONObject>>, time: Long): Pair<JSONObject, List<JSONObject>>? {
        val originIndex = rows.indices.lastOrNull { i ->
            rows[i].first <= time && rows[i].second.optString("type") in setOf("session", "floor_plan")
        } ?: return null
        val floor = rows[originIndex].second.optJSONObject("floor_plan") ?: return null
        val width = floor.optDouble("width_px")
        val height = floor.optDouble("height_px")
        if (width !in 1.0..2048.0 || height !in 1.0..2048.0) return null
        val marks = mutableListOf<JSONObject>()
        for (i in originIndex + 1 until rows.size) {
            if (rows[i].first > time) continue
            val event = rows[i].second
            when (event.optString("type")) {
                "mark" -> event.optJSONObject("point")?.let {
                    if (it.optDouble("x_px") in 0.0..width && it.optDouble("y_px") in 0.0..height) marks += it
                }
                "undo" -> if (marks.isNotEmpty()) marks.removeAt(marks.lastIndex)
            }
        }
        return floor to marks.toList()
    }

    /**
     * The replay index for a `.cqt.jsonl`: rows that parse, ordered by the time
     * `TaskDatasetReplay.index` gives them (point wall time, then row wall time), ties by line.
     */
    fun replayRows(file: File, taskId: String, taskStart: Long): List<Pair<Long, JSONObject>> {
        val rows = mutableListOf<Pair<Long, JSONObject>>()
        scanDatasetLines(file) { _, _, text ->
            val data = try { JSONObject(text) } catch (_: org.json.JSONException) { return@scanDatasetLines }
            val owner = data.optString("task_id").takeUnless { it.isBlank() || it == "null" }
            if (owner != null && owner != taskId) return@scanDatasetLines
            val point = data.optJSONObject("point")
            val time = when {
                point?.optLong("wall_time_ms", 0)?.let { it > 0 } == true -> point.getLong("wall_time_ms")
                data.optLong("wall_time_ms") > 0 -> data.getLong("wall_time_ms")
                else -> taskStart
            }
            rows += time to data
        }
        return rows.withIndex().sortedWith(compareBy({ it.value.first }, { it.index })).map { it.value }
    }
}

/** One readable line per CU frame so the old and new CQT branches can be compared. */
internal object CqtFrameText {
    fun plan(time: Long, scale: Float, type: Int, name: String, width: Int, height: Int, size: Int) =
        "16@$time scale=$scale type=$type name=$name w=$width h=$height bytes=$size"

    fun chunk(time: Long, index: Int, more: Int, size: Int) = "20@$time #$index more=$more size=$size"

    fun mark(time: Long, x: Float, y: Float, sats: Int) = "1@$time x=$x y=$y sats=$sats"
}
