package com.craxiom.networksurvey.indoor

import java.io.File

/**
 * Synthetic `*.cqt.jsonl` journals that pin the behaviour of every CQT journal consumer.
 *
 * Each case is the exact file content (including a missing final newline where the case
 * is about torn writes). Times start at [T0] and grow with the line order unless a case
 * says otherwise.
 */
internal object CqtJournalCorpus {
    const val T0 = 1_700_000_000_000L
    const val TASK = "task-1"

    fun floor(id: String, width: Int = 1000, height: Int = 1000, scale: Double? = 0.1, file: String? = null,
              kind: String = if (file == null) "BLANK" else "IMAGE", revision: Int = 1): String = buildString {
        append("{\"kind\":\"").append(kind).append("\",\"width_px\":").append(width)
        append(",\"height_px\":").append(height)
        append(",\"source_name\":").append(if (file == null) "null" else "\"plan-$id.jpg\"")
        append(",\"floor_id\":\"").append(id).append("\",\"floor_name\":\"").append(id).append("\",\"building\":\"A\"")
        append(",\"meters_per_pixel\":").append(scale?.toString() ?: "null")
        append(",\"revision\":").append(revision)
        if (file != null) append(",\"file\":\"").append(file).append('"')
        append('}')
    }

    fun session(floor: String, time: Long = T0, task: String = TASK) =
        """{"type":"session","mode":"CQT","task_id":"$task","clock_id":"clock-a","wall_time_ms":$time,"floor_plan":$floor}"""

    /** Rows written by RecordingLocationSidecar also carry the task id at row level; old files may not. */
    private fun owner(rowTask: String?) = if (rowTask == null) "" else ",\"task_id\":\"$rowTask\",\"clock_id\":\"clock-a\""

    fun floorPlan(floor: String, time: Long, rowTask: String? = TASK) =
        """{"type":"floor_plan"${owner(rowTask)},"wall_time_ms":$time,"floor_plan":$floor}"""

    fun mark(x: Double, y: Double, time: Long, rsrp: Int? = -90, rat: String = "LTE", task: String = TASK,
             floorId: String = "f1", sats: Int? = null, rowTask: String? = task): String = buildString {
        append("{\"type\":\"mark\"").append(owner(rowTask)).append(",\"wall_time_ms\":").append(time)
        append(",\"point\":{\"x_px\":").append(num(x)).append(",\"y_px\":").append(num(y))
        append(",\"canvas_width_px\":1000,\"canvas_height_px\":1000,\"elapsed_realtime_ms\":").append(time - T0 + 5_000)
        append(",\"wall_time_ms\":").append(time).append(",\"clock_id\":\"clock-a\",\"task_id\":\"").append(task)
        append("\",\"floor_id\":\"").append(floorId).append("\",\"floor_revision\":1")
        append(",\"rsrp_dbm\":").append(rsrp?.toString() ?: "null")
        append(",\"rat\":\"").append(rat).append("\",\"rsrq_db\":-11,\"sinr_db\":7,\"signal_source\":\"DIAG\"")
        append(",\"gnss\":").append(if (sats == null) "null" else "{\"satellite_count\":$sats}")
        append("}}")
    }

    fun undo(time: Long, rowTask: String? = TASK) =
        """{"type":"undo","elapsed_realtime_ms":${time - T0 + 5_000}${owner(rowTask)},"wall_time_ms":$time}"""

    private fun num(value: Double) = when {
        value.isNaN() -> "\"NaN\""
        value == Math.floor(value) && !value.isInfinite() -> value.toLong().toString()
        else -> value.toString()
    }

    private fun lines(vararg rows: String) = rows.joinToString("\n", postfix = "\n")

    private val F1 = floor("f1")
    private val F2 = floor("f2", width = 800, height = 600, scale = 0.05, file = "active.cqt-plan", revision = 2)
    private val F3 = floor("f3", width = 500, height = 400, scale = 0.2, revision = 3)

    /** name -> journal text. Ordered so the golden output reads top to bottom. */
    val cases: Map<String, String> = linkedMapOf(
        "empty" to "",
        "session-only" to lines(session(F1)),
        "basic-undo" to lines(
            session(F1),
            mark(100.0, 200.0, T0 + 1_000, rsrp = -80),
            mark(300.0, 400.0, T0 + 2_000, rsrp = -90),
            mark(500.0, 600.0, T0 + 3_000, rsrp = -100),
            undo(T0 + 3_500),
            mark(700.0, 800.0, T0 + 4_000, rsrp = -110),
        ),
        "undo-all-then-extra-undo" to lines(
            session(F1),
            mark(10.0, 10.0, T0 + 1_000),
            mark(20.0, 20.0, T0 + 2_000),
            undo(T0 + 2_100), undo(T0 + 2_200), undo(T0 + 2_300),
            mark(30.0, 30.0, T0 + 3_000, rsrp = -70),
        ),
        "undo-does-not-cross-floor-change" to lines(
            session(F1),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -81),
            mark(200.0, 200.0, T0 + 2_000, rsrp = -82),
            floorPlan(F2, T0 + 3_000),
            undo(T0 + 3_100),
            mark(50.0, 60.0, T0 + 4_000, rsrp = -83, floorId = "f2"),
            mark(70.0, 80.0, T0 + 5_000, rsrp = -84, floorId = "f2"),
            undo(T0 + 5_100),
        ),
        "three-floors" to lines(
            session(F1),
            mark(100.0, 900.0, T0 + 1_000, rsrp = -71),
            floorPlan(F2, T0 + 2_000),
            mark(400.0, 300.0, T0 + 3_000, rsrp = -72, floorId = "f2"),
            mark(800.0, 600.0, T0 + 4_000, rsrp = -73, floorId = "f2"),
            floorPlan(F3, T0 + 5_000),
            mark(250.0, 0.0, T0 + 6_000, rsrp = -74, floorId = "f3", sats = 9),
            undo(T0 + 6_500),
            mark(0.0, 400.0, T0 + 7_000, rsrp = -75, floorId = "f3", sats = 70_000),
        ),
        "torn-tail" to lines(
            session(F1),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -91),
            mark(150.0, 150.0, T0 + 2_000, rsrp = -92),
        ) + "{\"type\":\"undo\",\"wall_ti",
        "torn-tail-complete-json-without-newline" to lines(
            session(F1),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -91),
            mark(150.0, 150.0, T0 + 2_000, rsrp = -92),
        ) + undo(T0 + 2_500),
        "bad-lines-in-middle" to lines(
            session(F1),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -95),
            "this is not json",
            "",
            "{\"type\":\"mark\",\"point\":{\"x_px\":",
            mark(200.0, 200.0, T0 + 2_000, rsrp = -96),
            "[1,2,3]",
            undo(T0 + 2_500),
        ),
        "unknown-types-and-missing-point" to lines(
            session(F1),
            "{\"type\":\"note\",\"text\":\"hello\"}",
            "{\"type\":\"mark\"}",
            mark(111.0, 222.0, T0 + 1_000, rsrp = -88),
            "{\"type\":\"mark\",\"point\":null}",
            undo(T0 + 1_500),
        ),
        "out-of-bounds-mark-then-undo" to lines(
            session(F1),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -61),
            mark(200.0, 200.0, T0 + 2_000, rsrp = -62),
            mark(1500.0, 200.0, T0 + 3_000, rsrp = -63),
            undo(T0 + 3_500),
        ),
        "nan-mark-then-undo" to lines(
            session(F1),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -61),
            mark(Double.NaN, 200.0, T0 + 2_000, rsrp = -62),
            undo(T0 + 2_500),
        ),
        "foreign-task-rows" to lines(
            session(F1),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -51),
            mark(200.0, 200.0, T0 + 2_000, rsrp = -52, task = "other"),
            mark(250.0, 250.0, T0 + 2_200, rsrp = -54, task = "other", rowTask = null),
            undo(T0 + 2_500),
            session(F2, T0 + 3_000, task = "other"),
            mark(300.0, 300.0, T0 + 4_000, rsrp = -53),
        ),
        "marks-before-session" to lines(
            mark(10.0, 10.0, T0 + 500, rsrp = -41, rowTask = null),
            undo(T0 + 600, rowTask = null),
            mark(20.0, 20.0, T0 + 700, rsrp = -42, rowTask = null),
            session(F1, T0 + 1_000),
            mark(30.0, 30.0, T0 + 2_000, rsrp = -43),
        ),
        "no-scale-floor" to lines(
            session(floor("f1", scale = null)),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -66),
        ),
        "no-scale-floor-out-of-bounds-only" to lines(
            session(floor("f1", scale = null)),
            mark(-5.0, 100.0, T0 + 1_000, rsrp = -66),
        ),
        "no-scale-floor-undone" to lines(
            session(floor("f1", scale = null)),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -66),
            undo(T0 + 1_500),
            floorPlan(F1, T0 + 2_000),
            mark(100.0, 100.0, T0 + 3_000, rsrp = -67),
        ),
        "oversized-floor-for-replay" to lines(
            session(floor("big", width = 4096, height = 1000)),
            mark(100.0, 100.0, T0 + 1_000, rsrp = -77),
        ),
        "edges-inclusive" to lines(
            session(F1),
            mark(0.0, 0.0, T0 + 1_000, rsrp = -60),
            mark(1000.0, 1000.0, T0 + 2_000, rsrp = -61),
            mark(1000.5, 1000.0, T0 + 3_000, rsrp = -62),
        ),
        "null-rsrp-and-crlf" to lines(
            session(F1),
            mark(100.0, 100.0, T0 + 1_000, rsrp = null, rat = "NR"),
        ).replace("\n", "\r\n"),
        "earliest-mark-not-first-line" to lines(
            session(F1, T0 + 10_000),
            mark(900.0, 900.0, T0 + 20_000, rsrp = -55),
            mark(100.0, 900.0, T0 + 5_000, rsrp = -56),
        ),
    )

    fun write(dir: File, name: String, text: String): File = File(dir, name).apply { writeText(text) }
}
