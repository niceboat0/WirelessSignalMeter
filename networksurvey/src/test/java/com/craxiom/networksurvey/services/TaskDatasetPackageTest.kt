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
                assertNotNull(replay.positionAt(1100)); assertNull(replay.positionAt(12_000))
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
}
