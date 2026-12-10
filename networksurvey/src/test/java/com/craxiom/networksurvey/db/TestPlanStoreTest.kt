package com.craxiom.networksurvey.db

import android.app.Application
import com.craxiom.networksurvey.model.*
import com.craxiom.networksurvey.ui.rootdiag.SignalCsvField
import com.craxiom.networksurvey.ui.rootdiag.TaskRecordingFormat
import com.craxiom.networksurvey.ui.speedtest.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class TestPlanStoreTest {
    private lateinit var app: Application
    private lateinit var store: TestPlanStore

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("test_plans.db")
        store = TestPlanStore(app, { it.reversed() }, { it.reversed() })
    }

    @After fun cleanup() { store.close() }

    private fun plan() = TestPlan(name = "mixed plan", steps = listOf(TestStep(name = "upload", upload = true,
        server = SpeedServer(SpeedProtocol.WebDAV, "https://example.invalid", "/download.bin", "/uploads/",
            "user", "secret-password", false, "server", true, 90, IpFamily.IPV6)),
        TestStep(name = "disabled", enabled = false)), recording = TaskRecordingFormat.Dlf,
        locationMode = SurveyLocationMode.CQT, loops = 2, stopOnFailure = true)

    @Test fun allPlanParametersAndCredentialFieldsRoundTrip() {
        val plan = plan()
        store.save(plan)
        assertEquals(plan, store.plan(plan.id))
        assertEquals(listOf(plan), store.plans())
        store.readableDatabase.rawQuery("SELECT payload FROM test_plan", null).use {
            assertTrue(it.moveToFirst())
            assertFalse(it.getString(0).contains("secret-password"))
        }
    }

    @Test fun csvRecordingAndItsFieldsRoundTrip() {
        val plan = plan().copy(recording = TaskRecordingFormat.Csv,
            csvFields = listOf(SignalCsvField.Rat, SignalCsvField.Rsrp, SignalCsvField.DlMcs), csvIntervalMs = 500)
        store.save(plan)
        assertEquals(plan, store.plan(plan.id))
        assertTrue(plan.needLog)
        val json = plan.toJson()
        assertEquals("Csv", json.getString("recording"))
        // An older app reads need_log/recording_format and must see a plan that opens no DIAG file.
        assertFalse(json.getBoolean("need_log"))
        assertEquals("rat,rsrp,dl_mcs", json.getString("csv_fields"))
        assertEquals(500L, json.getLong("csv_interval_ms"))
    }

    @Test fun recordingOnlyRoundTripsWithoutASavedBusinessPlan() {
        val plan = TestPlan(name = "recording", recording = TaskRecordingFormat.Qmdl, recordingOnly = true)
        assertEquals(plan, testPlanFromJson(plan.toJson()))
        plan.validate()
        assertEquals(0, plan.attempts)
    }

    @Test fun explicitStopPolicyRoundTripsAndOldPlansKeepTheirBehavior() {
        val plan = plan().copy(keepRecordingUntilStopped = true)
        store.save(plan)
        assertTrue(store.plan(plan.id).keepRecordingUntilStopped)
        val old = plan.toJson().apply { remove("keep_recording_until_stopped") }
        assertFalse(testPlanFromJson(old).keepRecordingUntilStopped)
    }

    @Test fun legacyPlanJsonWithoutRecordingKeyIsMigrated() {
        fun legacy(needLog: Boolean, format: String) = plan().toJson().apply {
            remove("recording"); remove("csv_fields"); remove("csv_interval_ms")
            put("need_log", needLog); put("recording_format", format)
        }
        assertEquals(TaskRecordingFormat.Dlf, testPlanFromJson(legacy(true, "Dlf")).recording)
        assertEquals(TaskRecordingFormat.Qmdl, testPlanFromJson(legacy(true, "Qmdl")).recording)
        assertEquals(TaskRecordingFormat.None, testPlanFromJson(legacy(false, "Dlf")).recording)
        val migrated = testPlanFromJson(legacy(true, "Qmdl"))
        assertEquals(SignalCsvField.DEFAULTS, migrated.csvFields)
        assertEquals(1_000L, migrated.csvIntervalMs)
        // QMDL/DLF plans still write the legacy keys in their old meaning.
        val written = plan().toJson()
        assertTrue(written.getBoolean("need_log")); assertEquals("Dlf", written.getString("recording_format"))
    }

    @Test fun csvPlanWithoutFieldsIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            store.save(plan().copy(recording = TaskRecordingFormat.Csv, csvFields = emptyList()))
        }
    }

    @Test fun editingOrDeletingPlanDoesNotMutateRunSnapshot() {
        val plan = plan()
        store.save(plan)
        store.begin("task", plan)
        store.save(plan.copy(name = "edited", steps = plan.steps.reversed()))
        store.delete(plan.id)
        assertTrue(store.plans().isEmpty())
        store.readableDatabase.rawQuery("SELECT snapshot FROM test_run WHERE task_id='task'", null).use {
            assertTrue(it.moveToFirst())
            assertEquals(plan, testPlanFromJson(org.json.JSONObject(it.getString(0).reversed())))
        }
        assertEquals("mixed plan", store.runs().single().name)
    }

    @Test fun interruptedRunAndOnlyUnfinishedAttemptAreMarkedInterrupted() {
        val plan = plan()
        store.begin("task", plan)
        val running = TestAttempt("task", "step", "download", 1, 1, 1, 100, 200, TestRunOutcome.Running)
        store.attempt(running.copy(ordinal = 1, outcome = TestRunOutcome.Completed, result = SpeedResult(100, 1.0, 800)))
        store.attempt(running.copy(ordinal = 2))
        assertEquals(listOf("task"), store.interruptUnfinished())
        assertEquals(TestRunOutcome.Interrupted, store.runs().single().outcome)
        val attempts = store.attempts("task")
        assertEquals(listOf(TestRunOutcome.Completed, TestRunOutcome.Interrupted), attempts.map { it.outcome })
        assertEquals(100L, attempts.first().result?.bytes)
        assertTrue(store.interruptUnfinished().isEmpty())
    }

    @Test fun sameAttemptIsUpdatedRatherThanDuplicatedAndUploadIsRetained() {
        val started = TestAttempt("task", "step", "up", 1, 1, 1, 100, 100, TestRunOutcome.Running, upload = true)
        store.attempt(started)
        store.attempt(started.copy(endedAt = 500, outcome = TestRunOutcome.Completed, result = SpeedResult(30, 3.0, 100)))
        assertEquals(1, store.attempts("task").size)
        assertTrue(store.attempts("task").single().upload)
        assertEquals(TestRunOutcome.Completed, store.attempts("task").single().outcome)
    }

    @Test fun encryptionFailureDoesNotOverwriteExistingSavedPlan() {
        val plan = plan()
        store.save(plan)
        val broken = TestPlanStore(app, { null }, { it.reversed() })
        try {
            assertThrows(IllegalStateException::class.java) { broken.save(plan.copy(name = "lost")) }
            assertEquals(plan, store.plan(plan.id))
        } finally { broken.close() }
    }

    @Test fun invalidOrNoEnabledStepsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { store.save(TestPlan()) }
        assertThrows(IllegalArgumentException::class.java) { store.save(plan().copy(steps = listOf(TestStep(enabled = false)))) }
        assertThrows(IllegalArgumentException::class.java) { store.save(plan().copy(loops = 0)) }
    }

    @Test fun taskPackageExportsTheExecutionSnapshotWithoutAnyServerCredentials() {
        val plan = plan()
        store.begin("task", plan)
        store.finish("task", TestRunOutcome.Completed, "done")
        val exported = store.taskExport("task")!!.toString()
        assertFalse(exported.contains("secret-password")); assertFalse(exported.contains("/uploads/"))
        assertFalse(exported.contains("example.invalid")); assertFalse(exported.contains("\"user\""))
        assertTrue(exported.contains("WebDAV")); assertTrue(exported.contains("CQT"))
        assertNull(store.taskExport("missing"))
    }

    @Test fun recordingCompletionIsStoredSeparatelyFromStoppedBusinessAndExported() {
        val plan = plan()
        store.begin("task", plan)
        store.finish("task", TestRunOutcome.Cancelled, "", TestRecordingOutcome.Completed)
        assertEquals(TestRunOutcome.Cancelled, store.runs().single().outcome)
        assertEquals(TestRecordingOutcome.Completed, store.runs().single().recordingOutcome)
        val exported = store.taskExport("task")!!
        assertEquals("Completed", exported.getString("recording_outcome"))
        assertEquals("Cancelled", exported.getString("outcome"))
    }

    @Test fun upgradingOldRunTablePreservesHistoryAndDoesNotInventRecordingSuccess() {
        store.close()
        app.deleteDatabase("test_plans.db")
        val file = app.getDatabasePath("test_plans.db")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("""CREATE TABLE test_run(task_id TEXT PRIMARY KEY,name TEXT NOT NULL,snapshot TEXT NOT NULL,
                started_at INTEGER NOT NULL,ended_at INTEGER,outcome TEXT NOT NULL,detail TEXT NOT NULL)""")
            db.execSQL("INSERT INTO test_run VALUES('old','keep','encrypted',100,200,'Cancelled','old detail')")
            db.version = 1
        }
        store = TestPlanStore(app, { it.reversed() }, { it.reversed() })
        val run = store.runs().single()
        assertEquals("keep", run.name)
        assertEquals(TestRunOutcome.Cancelled, run.outcome)
        assertNull(run.recordingOutcome)
        assertEquals(2, store.readableDatabase.version)
    }
}
