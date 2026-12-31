package com.craxiom.networksurvey.services

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class TaskDatasetPackageTest {
    private fun archive(root: File, files: Map<String, String>, corrupt: Boolean = false): File {
        val manifest = JSONObject().put("schema", 1).put("format", "WirelessSignalMeterTask").put("task_id", "task")
            .put("entries", JSONArray(files.map { (name, text) -> JSONObject().put("path", name)
                .put("bytes", text.toByteArray().size).put("sha256", if (corrupt) "0".repeat(64) else
                    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }) }))
        return File(root, "source.zip").also { file -> ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, text) in files + ("manifest.json" to manifest.toString())) {
                zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
            }
        } }
    }

    @Test fun verifiedImportBuildsPagedTimeIndexAndKeepsSharedCursorPosition() {
        val root = createTempDirectory("task-package").toFile()
        try {
            val diag = (1..250).joinToString("") { index ->
                JSONObject().put("type", "diag_record").put("record", JSONObject().put("type", "rrc")
                    .put("t", 1000 + index).put("sim", 2)).toString() + "\n"
            }
            val files = mapOf("task.json" to "{\"task_id\":\"task\",\"name\":\"test\",\"started_at\":1000}",
                "task-data/diagnostics-test.jsonl" to diag,
                "map_samples.jsonl" to "{\"time_ms\":1100,\"latitude\":31,\"longitude\":121}\n")
            val zip = archive(root, files)
            TaskDatasetReplay(TaskDatasetPackage.unpack(zip, root)).use { replay ->
                assertEquals(251L, replay.rows)
                val first = replay.page(1000, "signaling")
                assertEquals(100, first.size)
                val second = replay.page(first.last().time, "signaling", first.last().id)
                assertTrue(first.map { it.id }.intersect(second.map { it.id }.toSet()).isEmpty())
                assertEquals(2, second.first().data.getInt("sim"))
                assertNotNull(replay.positionAt(1100))
                assertEquals(1100L, replay.positionAt(12_000)!!.getLong("time_ms"))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectsTraversalAndModifiedPayloadsBeforeOpeningReplay() {
        for ((name, corrupt) in listOf("../outside" to false, "task.json" to true)) {
            val root = createTempDirectory("task-package-invalid").toFile()
            try {
                val zip = archive(root, mapOf(name to "{\"task_id\":\"task\"}"), corrupt)
                assertThrows(IOException::class.java) { TaskDatasetPackage.unpack(zip, root) }
                assertFalse(File(root.parentFile, "outside").exists())
            } finally { root.deleteRecursively() }
        }
    }

    @Test fun tornJournalTailIsNotIndexedAsAValidRecord() {
        val root = createTempDirectory("task-tail").toFile()
        try {
            val file = File(root, "records.jsonl").apply { writeText("{\"type\":\"rrc\"}\n{\"type\":\"nas\"") }
            val seen = mutableListOf<String>()
            scanDatasetLines(file) { _, _, text -> seen += text }
            assertEquals(listOf("{\"type\":\"rrc\"}"), seen)
        } finally { root.deleteRecursively() }
    }

    @Test fun gpxAndCqtUseTheSameCursorWithoutDependingOnRawRecording() {
        val root = createTempDirectory("task-location-replay").toFile()
        try {
            val task = File(root, "task.json").apply { writeText("{\"task_id\":\"task\",\"name\":\"location\",\"started_at\":1000}") }
            val gpx = File(root, "task.gpx").apply { writeText("""<gpx><trk><trkseg><trkpt lat="31" lon="121"><extensions><wall_time_ms>1500</wall_time_ms></extensions></trkpt></trkseg></trk></gpx>""") }
            val marks = File(root, "task.cqt.jsonl").apply { writeText(
                "{\"type\":\"session\",\"wall_time_ms\":1000,\"floor_plan\":{\"width_px\":1000,\"height_px\":1000}}\n" +
                    "{\"type\":\"mark\",\"point\":{\"wall_time_ms\":1200,\"x_px\":12,\"y_px\":13}}\n" +
                    "{\"type\":\"undo\",\"wall_time_ms\":1800}\n") }
            val source = TaskDatasetSource(root, mapOf("task.json" to task, "task-data/task.gpx" to gpx, "task-data/task.cqt.jsonl" to marks), JSONObject(task.readText()))
            TaskDatasetReplay(source).use { replay ->
                assertEquals(31.0, replay.positionAt(1600)!!.getDouble("latitude"), 0.0)
                assertEquals(1, replay.indoorAt(1500)!!.second.size)
                assertEquals(0, replay.indoorAt(1900)!!.second.size)
                assertNull(replay.indoorAt(999))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun legacyCqtSnapshotRemainsReadableWithoutAJournal() {
        val root = createTempDirectory("task-legacy-cqt").toFile()
        try {
            val json = File(root, "old.cqt.json").apply { writeText("""{"mode":"CQT","task_id":"task","floor_plan":{"width_px":1000,"height_px":1000,"kind":"blank"},"points":[{"wall_time_ms":1200,"x_px":25,"y_px":30}]}""") }
            val source = TaskDatasetSource(root, mapOf("task-data/old.cqt.json" to json),
                JSONObject().put("task_id", "task").put("started_at", 1000))
            TaskDatasetReplay(source).use { replay ->
                assertEquals(0, replay.indoorAt(1100)!!.second.size)
                assertEquals(25, replay.indoorAt(1300)!!.second.single().getInt("x_px"))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun csvRowsReplayAsSignalSnapshotsAndPositionsOnTheSameCursor() {
        val root = createTempDirectory("task-csv-replay").toFile()
        try {
            val csv = File(root, "capture.csv").apply {
                writeText(
                    "Timestamp,Latitude,Longitude,Altitude_m,Accuracy_m,Speed_mps,RAT,SIM,PCI,ARFCN,RSRP_dBm,RSRQ_dB,SINR_dB,DL_MCS\n" +
                        "2026-12-09T10:00:00.000+08:00,31.2,121.5,,,,NR,1,100,635000,-95,-10,16,24\n" +
                        "2026-12-09T10:00:01.000+08:00,31.2,121.5,,,,NR,1,100,635000,-93,-9,18,25\n",
                )
            }
            val source = TaskDatasetSource(
                root, mapOf("captures/capture.csv" to csv),
                JSONObject().put("task_id", "csv-import").put("name", "csv").put("started_at", 0),
            )
            TaskDatasetReplay(source).use { replay ->
                val at = replay.startTime + 500
                assertEquals(1, replay.parametersAt(at).count { it.data.optString("type") == "serving" })
                assertEquals("-95", replay.parametersAt(at).single { it.data.optString("type") == "serving" }
                    .data.optString("rsrp"))
                assertEquals(1, replay.routeRows(at).size)
                assertEquals(0, replay.routeRows(replay.startTime - 1).size)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun cqtRsrpSurvivesReplayAndSeekRebuildsTheCorrectColoredPoints() {
        val root = createTempDirectory("cqt-signal-replay").toFile()
        try {
            val journal = File(root, "track.cqt.jsonl").apply { writeText(listOf(
                """{"type":"session","wall_time_ms":1000,"floor_plan":{"kind":"image","width_px":1000,"height_px":1000,"file":"track.cqt-plan"}}""",
                """{"type":"mark","point":{"wall_time_ms":1500,"x_px":10,"y_px":20,"rsrp_dbm":-85}}""",
                """{"type":"mark","point":{"wall_time_ms":2000,"x_px":30,"y_px":40,"rsrp_dbm":-115}}""",
                """{"type":"undo","wall_time_ms":2500}""",
            ).joinToString("\n", postfix = "\n")) }
            val image = File(root, "track.cqt-plan").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            TaskDatasetReplay(TaskDatasetSource(root, mapOf(
                "task-data/track.cqt.jsonl" to journal,
                "task-data/track.cqt-plan" to image,
            ),
                JSONObject().put("task_id", "test").put("started_at", 1000))).use { replay ->
                val at1750 = replay.indoorAt(1750)!!
                assertEquals(listOf(-85.0), at1750.second.map { it.getDouble("rsrp_dbm") })
                assertEquals(byteArrayOf(1, 2, 3).toList(), replay.indoorImage(at1750.first)!!.toList())
                assertEquals(listOf(-85.0, -115.0), replay.indoorAt(2250)!!.second.map { it.getDouble("rsrp_dbm") })
                assertEquals(1, replay.indoorAt(3000)!!.second.size)
                assertEquals(2, replay.indoorAt(2250)!!.second.size)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun servingSamplesAreIndexedByReplayTimeForCqtRoute() {
        val root = createTempDirectory("cqt-serving-samples").toFile()
        try {
            val diag = File(root, "diagnostics.jsonl").apply { writeText(listOf(
                """{"type":"diag_record","record":{"type":"serving","received_time_ms":1500,"rsrp":-91,"rat":"LTE"}}""",
                """{"type":"diag_record","record":{"type":"serving","received_time_ms":2000,"rsrp":-93,"rat":"LTE"}}""",
            ).joinToString("\n", postfix = "\n")) }
            val source = TaskDatasetSource(root, mapOf("task-data/diagnostics.jsonl" to diag),
                JSONObject().put("task_id", "test").put("started_at", 1000))
            TaskDatasetReplay(source).use { replay ->
                val samples = replay.servingSamplesBetween(1000, 2500)
                assertEquals(listOf(1500L, 2000L), samples.map { it.time })
                assertEquals(listOf(-91, -93), samples.map { it.data.optInt("rsrp") })
            }
        } finally { root.deleteRecursively() }
    }
}
