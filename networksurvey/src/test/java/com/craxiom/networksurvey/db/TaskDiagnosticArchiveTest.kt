package com.craxiom.networksurvey.db

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class TaskDiagnosticArchiveTest {
    @Test fun boundedAdmissionReportsOverflowAndStopDrainsAcceptedRows() {
        val directory = createTempDirectory("task-archive").toFile()
        try {
            val writer = TaskArchiveWriter("task", directory, capacity = 2)
            assertTrue(writer.append("{\"type\":\"rrc\"}"))
            assertTrue(writer.append("{\"type\":\"nr_meas\"}"))
            assertFalse(writer.append("{\"type\":\"overflow\"}"))
            writer.start(); writer.finish()
            val rows = writer.file.readLines().map(::JSONObject).filter { it.optString("type") == "diag_record" }
            assertEquals(listOf(1L, 2L), rows.map { it.getLong("sequence") })
            val health = JSONObject(writer.healthFile.readText())
            assertEquals("closed", health.getString("state"))
            assertEquals(1L, health.getLong("dropped_rows"))
            assertEquals(0L, health.getLong("unwritten_rows"))
            assertFalse(writer.append("{}"))
        } finally { directory.deleteRecursively() }
    }

    @Test fun fileOpenFailureCannotTrapStopBehindFullQueue() {
        val directory = createTempDirectory("task-archive-failure").toFile()
        try {
            val writer = TaskArchiveWriter("task", directory, capacity = 1)
            writer.file.mkdir()
            assertTrue(writer.append("{}"))
            writer.start()
            assertThrows(IOException::class.java) { writer.finish(2_000) }
            assertEquals("error", JSONObject(writer.healthFile.readText()).getString("state"))
        } finally { directory.deleteRecursively() }
    }

    @Test fun identitiesAndPrivateTreesNeverReachStructuredArchive() {
        val app = RuntimeEnvironment.getApplication() as Application
        val id = "archive-privacy-test"
        TaskDiagnosticArchive.start(app, JSONObject().put("task_id", id))
        val row = JSONObject().put("type", "rrc").put("sim", 2).put("selected_slot", 1)
            .put("pdu_hex", "deadbeef").put("decoded_tree_private", "private-identity")
            .put("ue_identity_value", "1234").put("pci", 50)
        TaskDiagnosticArchive.append(id, row)
        row.put("pci", 99)
        TaskDiagnosticArchive.finish(app, id, JSONObject().put("task_id", id).put("ended_at", 10))
        val folder = TaskDiagnosticArchive.directory(app, id)
        val text = folder.listFiles()!!.filter { it.extension == "jsonl" }.joinToString { it.readText() }
        assertFalse(text.contains("deadbeef")); assertFalse(text.contains("private-identity"))
        assertFalse(text.contains("ue_identity_value"))
        val lines = text.lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()
        val saved = lines.single { it.optString("type") == "diag_record" }.getJSONObject("record")
        assertEquals(50, saved.getInt("pci")); assertEquals(2, saved.getInt("sim")); assertEquals(1, saved.getInt("selected_slot"))
        val metadata = lines.filter { it.optString("type") == "task_metadata" }
        assertEquals(listOf("start", "end"), metadata.map { it.getString("phase") })
        assertEquals(10, metadata.last().getJSONObject("task").getInt("ended_at"))
    }

    @Test fun metadataLivesInsideTheLogAndIsNotDroppedWhenTheSampleQueueIsFull() {
        val directory = createTempDirectory("task-metadata").toFile()
        try {
            val writer = TaskArchiveWriter("task", directory, capacity = 1,
                taskMetadata = JSONObject().put("task_id", "task").put("name", "CQT plan"))
            assertTrue(writer.append("{\"type\":\"rrc\"}"))
            assertFalse(writer.append("{\"type\":\"overflow\"}"))
            writer.start()
            writer.finish(metadata = JSONObject().put("task_id", "task").put("recording_outcome", "Completed"))
            val rows = writer.file.readLines().map(::JSONObject)
            assertEquals("CQT plan", rows.first().getJSONObject("task").getString("name"))
            assertEquals("Completed", rows[rows.lastIndex - 1].getJSONObject("task").getString("recording_outcome"))
            assertEquals("task_archive_end", rows.last().getString("type"))
            assertEquals(1L, JSONObject(writer.healthFile.readText()).getLong("written_rows"))
        } finally { directory.deleteRecursively() }
    }
}
