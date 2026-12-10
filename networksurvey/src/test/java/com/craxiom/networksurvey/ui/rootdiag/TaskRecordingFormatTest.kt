package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TaskRecordingFormatTest {
    @Test
    fun legacyPlansMigrateFromNeedLogAndRecordingFormat() {
        assertEquals(TaskRecordingFormat.None, TaskRecordingFormat.fromLegacyPlan(false, "Qmdl"))
        // A DLF choice left behind while recording was off stays off.
        assertEquals(TaskRecordingFormat.None, TaskRecordingFormat.fromLegacyPlan(false, "Dlf"))
        assertEquals(TaskRecordingFormat.Qmdl, TaskRecordingFormat.fromLegacyPlan(true, "Qmdl"))
        assertEquals(TaskRecordingFormat.Dlf, TaskRecordingFormat.fromLegacyPlan(true, "Dlf"))
        // need_log=true always recorded something; the old default was QMDL.
        assertEquals(TaskRecordingFormat.Qmdl, TaskRecordingFormat.fromLegacyPlan(true, null))
        assertEquals(TaskRecordingFormat.Qmdl, TaskRecordingFormat.fromLegacyPlan(true, "bogus"))
    }

    @Test
    fun newRecordingKeyWinsAndUnknownValuesFallBackToLegacyKeys() {
        assertEquals(TaskRecordingFormat.Csv, TaskRecordingFormat.fromPlanJson("Csv", false, "Qmdl"))
        assertEquals(TaskRecordingFormat.None, TaskRecordingFormat.fromPlanJson("None", true, "Dlf"))
        assertEquals(TaskRecordingFormat.Dlf, TaskRecordingFormat.fromPlanJson(null, true, "Dlf"))
        assertEquals(TaskRecordingFormat.Dlf, TaskRecordingFormat.fromPlanJson("Future", true, "Dlf"))
    }

    @Test
    fun storageNamesKeepTheDiagNamesOlderTasksUse() {
        assertNull(TaskRecordingFormat.None.storageName)
        assertEquals("Csv", TaskRecordingFormat.Csv.storageName)
        assertEquals(DiagLogFormat.Qmdl.name, TaskRecordingFormat.Qmdl.storageName)
        assertEquals(DiagLogFormat.Dlf.name, TaskRecordingFormat.Dlf.storageName)
        TaskRecordingFormat.entries.filter { it.records }.forEach {
            assertEquals(it, TaskRecordingFormat.fromStorage(it.storageName))
        }
        assertNull(TaskRecordingFormat.fromStorage("QMDL"))
        assertNull(TaskRecordingFormat.fromStorage(null))
        assertFalse(TaskRecordingFormat.None.records)
        assertNull(TaskRecordingFormat.Csv.diagFormat)
    }

    /**
     * The native recording mask (root_diag.c k_qmdl_codes, which carries the GNSS Position
     * Report 0x1476 for #108) is only requested once a QMDL / DLF file opens. Only these two
     * formats may reach that path; "不录制" and CSV never do. The C side is pinned by
     * diag_record_mask_test.c.
     */
    @Test
    fun onlyQmdlAndDlfOpenTheRecordingThatRequestsGnssPosition() {
        assertEquals(
            listOf(TaskRecordingFormat.Qmdl, TaskRecordingFormat.Dlf),
            TaskRecordingFormat.entries.filter { it.diagFormat != null },
        )
        TaskRecordingFormat.entries.forEach { format ->
            assertEquals(format.diagFormat, DiagRecordingPolicy.automaticRecordingFormat(true, format.storageName))
            assertNull(DiagRecordingPolicy.automaticRecordingFormat(false, format.storageName))
        }
    }

    @Test
    fun csvTasksNeverOpenADiagFile() {
        assertNull(DiagRecordingPolicy.automaticRecordingFormat(true, TaskRecordingFormat.Csv.storageName))
        assertEquals(DiagLogFormat.Dlf, DiagRecordingPolicy.automaticRecordingFormat(true, TaskRecordingFormat.Dlf.storageName))
        assertEquals("CSV", DiagRecordingPolicy.recordingFormatLabel("Csv"))
    }

    @Test
    fun csvConfigRoundTripsAndRejectsGarbage() {
        val config = SignalCsvConfig(listOf(SignalCsvField.Rsrp, SignalCsvField.Rat), 250)
        val parsed = SignalCsvConfig.parse(config.serialize())!!
        assertEquals(listOf(SignalCsvField.Rat, SignalCsvField.Rsrp), parsed.fields)
        assertEquals(250L, parsed.intervalMs)
        assertNull(SignalCsvConfig.parse(null))
        assertNull(SignalCsvConfig.parse(""))
        assertNull(SignalCsvConfig.parse("fast;rat"))
        assertEquals(SignalCsvConfig(SignalCsvField.DEFAULTS, 1_000), SignalCsvConfig.parse("5;"))
    }

    @Test
    fun csvFilesFollowTheCommittedRecordingNames() {
        val root = Files.createTempDirectory("task-csv").toFile()
        try {
            val first = TaskCsvFiles.next(root, "task-1")
            assertEquals("task-1.csv", first.name)
            first.writeText("x")
            val second = TaskCsvFiles.next(root, "task-1")
            assertEquals("task-1-2.csv", second.name)
            second.writeText("y")
            File(root, "task-10.csv").writeText("other task")
            File(root, "task-1.qmdl").writeText("raw")
            assertEquals(listOf("task-1-2.csv", "task-1.csv"), TaskCsvFiles.forTask(root, "task-1").map { it.name })
            assertEquals("bad_id_.csv", TaskCsvFiles.next(root, "bad/id?").name)
            assertTrue(TaskCsvFiles.forTask(root, "missing").isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
