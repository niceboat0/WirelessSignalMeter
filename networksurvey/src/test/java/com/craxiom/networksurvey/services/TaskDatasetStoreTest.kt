package com.craxiom.networksurvey.services

import android.app.Application
import com.craxiom.networksurvey.db.MapPointDbHelper
import com.craxiom.networksurvey.db.SpeedTestDbHelper
import com.craxiom.networksurvey.db.SurveyTaskStore
import com.craxiom.networksurvey.db.TestPlanStore
import com.craxiom.networksurvey.model.MapPointRecord
import com.craxiom.networksurvey.model.SpeedTestRecord
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class TaskDatasetStoreTest {
    private lateinit var app: Application

    private fun resetStores() {
        for (type in listOf(SurveyTaskStore::class.java, TestPlanStore::class.java,
            MapPointDbHelper::class.java, SpeedTestDbHelper::class.java)) {
            val field = type.getDeclaredField("instance").apply { isAccessible = true }
            (field.get(null) as? android.database.sqlite.SQLiteOpenHelper)?.close()
            field.set(null, null)
        }
    }

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        resetStores()
    }

    @After fun cleanup() {
        SurveyTaskStore.get(app).finish()
        resetStores()
    }

    @Test fun deleteRemovesOnlySelectedFinishedDatasetIncludingSpeedResults() {
        val tasks = SurveyTaskStore.get(app)
        val first = tasks.start("first")
        tasks.finish(first.id)
        val second = tasks.start("second")
        tasks.finish(second.id)
        val raw = File(app.noBackupFilesDir, "qmdl").apply { mkdirs() }
        val firstFile = File(raw, "${first.id}.csv").apply { writeText("first") }
        val secondFile = File(raw, "${second.id}.csv").apply { writeText("second") }
        MapPointDbHelper.getInstance(app).insert(MapPointRecord().apply { taskId = first.id })
        MapPointDbHelper.getInstance(app).insert(MapPointRecord().apply { taskId = second.id })
        SpeedTestDbHelper.getInstance(app).insert(SpeedTestRecord().apply { taskId = first.id })
        SpeedTestDbHelper.getInstance(app).insert(SpeedTestRecord().apply { taskId = second.id })
        TaskDatasetStore.delete(app, first.id)
        assertNull(tasks.task(first.id))
        assertNotNull(tasks.task(second.id))
        assertFalse(firstFile.exists())
        assertTrue(secondFile.exists())
        assertEquals(0L, MapPointDbHelper.getInstance(app).countByTask(first.id))
        assertEquals(1L, MapPointDbHelper.getInstance(app).countByTask(second.id))
        assertEquals(listOf(second.id), SpeedTestDbHelper.getInstance(app).getRecent(10).map { it.taskId })
    }

    @Test fun exitCleanupRemovesOnlyUnassignedBackgroundMapPoints() {
        val tasks = SurveyTaskStore.get(app)
        val saved = tasks.start("saved map")
        val mapPoints = MapPointDbHelper.getInstance(app)
        mapPoints.insert(MapPointRecord().apply { taskId = saved.id })
        mapPoints.insert(MapPointRecord())

        assertEquals(1, mapPoints.deleteUnassigned())
        assertEquals(1L, mapPoints.countByTask(saved.id))
        assertEquals(1, mapPoints.count())
    }

    @Test fun deleteRejectsActiveTaskAndRawSessionStillFinalizing() {
        val tasks = SurveyTaskStore.get(app)
        val task = tasks.start("active")
        assertThrows(IllegalStateException::class.java) { TaskDatasetStore.delete(app, task.id) }
        tasks.finish(task.id)
        val root = File(app.noBackupFilesDir, "qmdl").apply { mkdirs() }
        val sessionId = "1".repeat(32)
        val directory = File(root, "sessions/$sessionId").apply { mkdirs() }
        File(root, "active.session").writeText(sessionId)
        File(directory, "session.json").writeText(JSONObject().put("task_id", task.id).toString())
        val segment = File(directory, "part-000001.qmdl").apply { writeText("raw") }
        assertThrows(java.io.IOException::class.java) { TaskDatasetStore.delete(app, task.id) }
        assertNotNull(tasks.task(task.id))
        assertTrue(segment.exists())
    }

    @Test fun directExportFindsNestedQmdlVolumesAndPreservesTheirExactBytes() = kotlinx.coroutines.test.runTest {
        val tasks = SurveyTaskStore.get(app)
        val task = tasks.start("raw test")
        tasks.finish(task.id)
        val root = File(app.noBackupFilesDir, "qmdl").apply { mkdirs() }
        val session = File(root, "sessions/${"2".repeat(32)}").apply { mkdirs() }
        File(session, "session.json").writeText(JSONObject().put("task_id", task.id).toString())
        val bytes = byteArrayOf(0x10, 0, 1, 2, 3, 0x7e)
        val raw = File(session, "part-000001.qmdl").apply { writeBytes(bytes) }
        File(session, "part-000002.qmdl").createNewFile()
        File(session, "record-index.bin").writeBytes(byteArrayOf(42))
        val other = File(root, "sessions/${"3".repeat(32)}").apply { mkdirs() }
        File(other, "session.json").writeText(JSONObject().put("task_id", "other").toString())
        val foreign = File(other, "part-000001.qmdl").apply { writeText("other task") }
        assertEquals(listOf(raw), TaskDatasetStore.recordingFiles(app, task.id))
        assertThrows(IllegalStateException::class.java) { TaskDatasetStore.recordingFile(app, task.id, foreign.absolutePath) }
        val output = java.io.ByteArrayOutputStream()
        TaskRecordingExport.copy(TaskDatasetStore.recordingFile(app, task.id, raw.absolutePath), output)
        assertArrayEquals(bytes, output.toByteArray())
        TaskDatasetPackage.prepare(app, task.id).use { packageData ->
            assertEquals(raw, packageData.files["raw/qmdl/sessions/${session.name}/part-000001.qmdl"])
        }
    }

    @Test fun standaloneRecordingIsItsOwnListedExportableAndDeletableDataset() {
        val tasks = SurveyTaskStore.get(app)
        val first = tasks.createRecordingTask("手动录制 QMDL 12-10 18:00:00", "Qmdl")
        val second = tasks.createRecordingTask("手动录制 QMDL 12-10 18:05:00", "Qmdl")
        assertNotEquals(first.id, second.id)
        // Never the active task, so no map track / CSV / task UI follows it.
        assertNull(tasks.active.value)
        assertTrue(TaskDatasetStore.list(app).none { it.task.id == first.id })
        val root = File(app.noBackupFilesDir, "qmdl").apply { mkdirs() }
        val directory = File(root, "sessions/" + "2".repeat(32)).apply { mkdirs() }
        File(directory, "session.json").writeText(JSONObject().put("task_id", first.id).toString())
        val part = File(directory, "part-000001.qmdl").apply { writeText("raw") }
        tasks.closeRecordingTask(first.id)
        tasks.closeRecordingTask(second.id)
        assertNotNull(tasks.task(first.id)!!.endedAt)
        val listed = TaskDatasetStore.list(app).single { it.task.id == first.id }
        assertEquals("Qmdl", listed.format)
        assertEquals(listOf(part.absolutePath), TaskDatasetStore.recordingFiles(app, first.id).map { it.absolutePath })
        TaskDatasetStore.delete(app, first.id)
        assertNull(tasks.task(first.id))
        assertFalse(part.exists())
        assertNotNull(tasks.task(second.id))
    }

    @Test fun interruptedStandaloneRecordingIsClosedNotResumedAsActiveTask() {
        val tasks = SurveyTaskStore.get(app)
        val open = tasks.createRecordingTask("手动录制", "Qmdl")
        resetStores()
        val reopened = SurveyTaskStore.get(app)
        assertNull(reopened.active.value)
        assertNotNull(reopened.task(open.id)!!.endedAt)
    }
}
