package com.craxiom.networksurvey.indoor

import com.craxiom.networksurvey.services.scanDatasetLines
import org.json.JSONException
import org.json.JSONObject
import java.io.File

/*
 * One reader for the CQT floor-plan journal (`*.cqt.jsonl`) and its compatibility snapshot
 * (`*.cqt.json`). The format is unchanged; this only gathers the parsing and the undo rule
 * that used to be written out separately in the data-management stats, the CU export
 * (frames and origin), the replay index and crash recovery.
 *
 * Journal rows:
 *   {"type":"session", task_id, clock_id, wall_time_ms, floor_plan:{...}}
 *   {"type":"floor_plan", floor_plan:{...}}
 *   {"type":"mark", point:{x_px, y_px, wall_time_ms, task_id, rsrp_dbm, ...}}
 *   {"type":"undo"}
 * Any other type is ignored.
 *
 * Undo rule (the same in every consumer): `session` and `floor_plan` start a new floor; a
 * mark the consumer accepts is pushed; `undo` removes the newest accepted mark of the current
 * floor and does nothing when that floor has none. Which marks count as accepted is the
 * consumer's choice (stats: owned and finite; CU origin: inside the floor; replay: inside the
 * floor; recovery: any), so that choice stays with the caller.
 */

/**
 * Read-only view over one JSON object of the journal. The wrapped object is created by the
 * reader (or handed over by a caller that does not keep it), never exposed, and never
 * mutated; [toJson] returns an independent copy. The `opt*` accessors keep Android
 * org.json's own conversions and defaults.
 */
open class CqtJsonView internal constructor(private val json: JSONObject) {
    fun has(name: String): Boolean = json.has(name)
    fun optString(name: String, fallback: String = ""): String = json.optString(name, fallback)
    fun optInt(name: String, fallback: Int = 0): Int = json.optInt(name, fallback)
    fun optLong(name: String, fallback: Long = 0L): Long = json.optLong(name, fallback)
    fun optDouble(name: String, fallback: Double = Double.NaN): Double = json.optDouble(name, fallback)
    fun optObject(name: String): CqtJsonView? = json.optJSONObject(name)?.let(::CqtJsonView)

    /** `wall_time_ms` when it is present and a number, else null. */
    val wallTimeMs: Long? get() = json.optLong("wall_time_ms", Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }

    fun toJson(): JSONObject = JSONObject(json.toString())
    override fun toString(): String = json.toString()
}

/** The `floor_plan` object of a session/floor_plan row or a snapshot. */
class CqtFloorRef internal constructor(json: JSONObject) : CqtJsonView(json) {
    val widthPx: Double = optDouble("width_px")
    val heightPx: Double = optDouble("height_px")
    /** NaN when the floor has no scale. */
    val metersPerPixel: Double = optDouble("meters_per_pixel")
    /** Plan image file name next to the journal, or "" for a blank floor. */
    val file: String = optString("file")
    val floorId: String = optString("floor_id")

    val hasScale: Boolean get() = metersPerPixel.isFinite() && metersPerPixel > 0

    /** Inclusive bounds check used by every consumer that rejects off-floor marks; NaN never fits. */
    fun contains(point: CqtMarkPoint): Boolean = point.xPx in 0.0..widthPx && point.yPx in 0.0..heightPx
}

/**
 * The `point` object of a mark row or a snapshot entry. [rowWallTimeMs] is the enclosing
 * mark row's own `wall_time_ms` (null for snapshot points or when the row has none).
 */
class CqtMarkPoint internal constructor(json: JSONObject, val rowWallTimeMs: Long? = null) : CqtJsonView(json) {
    /** NaN when missing or not a number. */
    val xPx: Double = optDouble("x_px")
    val yPx: Double = optDouble("y_px")
    val taskId: String = optString("task_id")

    val isFinite: Boolean get() = xPx.isFinite() && yPx.isFinite()
}

/** One journal row. [row] is the whole row, read-only. */
sealed class CqtEvent(val row: CqtJsonView) {
    /** Row-level `task_id` ("" when absent; "null" when written as JSON null, as org.json reports it). */
    val ownerTaskId: String get() = row.optString("task_id")

    /** `session` or `floor_plan`: starts a new floor. [floor] is null when the row carries none. */
    sealed class FloorStart(row: CqtJsonView, val floor: CqtFloorRef?) : CqtEvent(row)
    class Session(row: CqtJsonView, floor: CqtFloorRef?) : FloorStart(row, floor)
    class FloorPlan(row: CqtJsonView, floor: CqtFloorRef?) : FloorStart(row, floor)

    /** [point] is null for a mark row without a point object. */
    class Mark(row: CqtJsonView, val point: CqtMarkPoint?) : CqtEvent(row)
    class Undo(row: CqtJsonView) : CqtEvent(row)
}

/** A compatibility snapshot (`*.cqt.json`). [points] skips array entries that are not objects. */
class CqtSnapshot internal constructor(
    val row: CqtJsonView,
    val taskId: String,
    val floor: CqtFloorRef?,
    val points: List<CqtMarkPoint>,
)

/** The marks left on one floor after undo. [start] is null for marks written before any session. */
class CqtFloorMarks internal constructor(val start: CqtEvent.FloorStart?, val marks: List<CqtMarkPoint>) {
    val floor: CqtFloorRef? get() = start?.floor
}

/** A folded journal: every floor in file order, each with its surviving marks. */
class CqtJournal internal constructor(
    val floors: List<CqtFloorMarks>,
    /** The newest `session` row, if any. */
    val session: CqtEvent.Session?,
    /** Marks the caller accepted before undo (a journal with none has never had a usable mark). */
    val acceptedMarks: Int,
) {
    /** Surviving marks of every floor, in journal order. */
    val marks: List<CqtMarkPoint> get() = floors.flatMap { it.marks }

    /** The newest floor (the one a recording would still be drawing on). */
    val current: CqtFloorMarks? get() = floors.lastOrNull()
}

/**
 * The shared undo rule as a small stack, for callers that act on each mark as it is read
 * (the CU writer deletes frames it already wrote). [CqtReader.fold] uses the same class.
 */
class CqtUndoStack<T> {
    private val items = ArrayList<T>()
    private var floorStart = 0

    fun startFloor() { floorStart = items.size }
    fun push(item: T) { items += item }

    /** Remove and return the newest item of the current floor, or null when the floor has none. */
    fun undo(): T? = if (items.size > floorStart) items.removeAt(items.lastIndex) else null

    val size: Int get() = items.size
    fun all(): List<T> = items.toList()
    fun currentFloor(): List<T> = items.subList(floorStart, items.size).toList()
}

object CqtReader {
    private val PLAN_FILE = Regex("[A-Za-z0-9_.-]{1,120}")

    /** Parse one already-decoded row. Returns null for a type the journal does not define. */
    fun event(row: JSONObject): CqtEvent? {
        val view = CqtJsonView(row)
        return when (row.optString("type")) {
            "session" -> CqtEvent.Session(view, row.optJSONObject("floor_plan")?.let(::CqtFloorRef))
            "floor_plan" -> CqtEvent.FloorPlan(view, row.optJSONObject("floor_plan")?.let(::CqtFloorRef))
            "mark" -> CqtEvent.Mark(view, row.optJSONObject("point")?.let { CqtMarkPoint(it, view.wallTimeMs) })
            "undo" -> CqtEvent.Undo(view)
            else -> null
        }
    }

    /**
     * Parse one journal line. A line that is not a JSON object is skipped (null), or rethrown
     * when [strict] is set (the CU export refuses a journal with a corrupt committed line).
     */
    fun parseLine(text: String, strict: Boolean = false): CqtEvent? {
        val row = if (strict) JSONObject(text) else try { JSONObject(text) } catch (_: JSONException) { return null }
        return event(row)
    }

    /** A read-only view of a `floor_plan` object the caller holds (copied, so later edits to [json] do not leak in). */
    fun floor(json: JSONObject): CqtFloorRef = CqtFloorRef(JSONObject(json.toString()))

    /** True when a row or point belongs to [taskId]: no task id, or the same one. */
    fun owned(taskId: String, owner: String): Boolean = owner.isBlank() || owner == taskId

    /**
     * Stream the committed rows of [file] in order. A torn final line (no newline) is never
     * read, matching every other replay/export reader. [taskId], when set, drops rows whose
     * own `task_id` names another task. [beforeLine] runs for each committed line first (the
     * CU export checks for cancellation there).
     */
    fun forEachEvent(file: File, taskId: String? = null, strict: Boolean = false,
                     beforeLine: () -> Unit = {}, consume: (CqtEvent) -> Unit) {
        scanDatasetLines(file) { _, _, text ->
            beforeLine()
            val event = parseLine(text, strict) ?: return@scanDatasetLines
            if (taskId != null && !owned(taskId, event.ownerTaskId)) return@scanDatasetLines
            consume(event)
        }
    }

    /**
     * Data-management statistics read the journal with Kotlin's line reader, which also offers
     * an unterminated final line (and splits on CR). That older behaviour is kept here as is
     * so the stats count does not move in this refactor.
     */
    fun forEachEventIncludingUnterminatedTail(file: File, taskId: String?, consume: (CqtEvent) -> Unit) {
        file.forEachLine { text ->
            val event = parseLine(text) ?: return@forEachLine
            if (taskId != null && !owned(taskId, event.ownerTaskId)) return@forEachLine
            consume(event)
        }
    }

    /**
     * Fold [events] with the shared undo rule. [accept] decides which marks are kept (it may
     * throw to refuse the whole journal); it sees the floor the mark was written on.
     */
    fun fold(events: Sequence<CqtEvent>,
             accept: (floor: CqtFloorRef?, point: CqtMarkPoint) -> Boolean = { _, _ -> true }): CqtJournal {
        val floors = mutableListOf<CqtFloorMarks>()
        val stack = CqtUndoStack<CqtMarkPoint>()
        var start: CqtEvent.FloorStart? = null
        var session: CqtEvent.Session? = null
        var accepted = 0
        // A floor can no longer change once the next one starts, so it is closed right there.
        fun close() {
            val marks = stack.currentFloor()
            if (start != null || marks.isNotEmpty()) floors += CqtFloorMarks(start, marks)
        }
        for (event in events) when (event) {
            is CqtEvent.FloorStart -> {
                close()
                stack.startFloor()
                start = event
                if (event is CqtEvent.Session) session = event
            }
            is CqtEvent.Mark -> event.point?.let { point ->
                if (accept(start?.floor, point)) { stack.push(point); accepted++ }
            }
            is CqtEvent.Undo -> stack.undo()
        }
        close()
        return CqtJournal(floors, session, accepted)
    }

    /** [fold] over the committed rows of one journal file. */
    fun read(file: File, taskId: String? = null,
             accept: (floor: CqtFloorRef?, point: CqtMarkPoint) -> Boolean = { _, _ -> true }): CqtJournal {
        val events = mutableListOf<CqtEvent>()
        forEachEvent(file, taskId) { events += it }
        return fold(events.asSequence(), accept)
    }

    /** Parse a compatibility snapshot. Throws [JSONException] when [text] is not a JSON object. */
    fun snapshot(text: String): CqtSnapshot {
        val row = JSONObject(text)
        val points = row.optJSONArray("points")
        return CqtSnapshot(
            CqtJsonView(row),
            row.optString("task_id"),
            row.optJSONObject("floor_plan")?.let(::CqtFloorRef),
            if (points == null) emptyList() else (0 until points.length()).mapNotNull { i -> points.optJSONObject(i)?.let { CqtMarkPoint(it) } },
        )
    }

    /** The plan image next to [journalPath] for [floor], or null when the name is not a plain file name. */
    fun planImagePath(journalPath: String, floor: CqtFloorRef): String? =
        floor.file.takeIf { it.matches(PLAN_FILE) }?.let { journalPath.substringBeforeLast('/') + "/" + it }
}
