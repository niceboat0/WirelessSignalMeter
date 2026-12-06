package com.craxiom.networksurvey.db

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class SurveyTaskExecutionTest {
    private lateinit var app: Application

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("survey_tasks.db")
    }

    private fun open(): SurveyTaskStore = SurveyTaskStore::class.java.getDeclaredConstructor(Context::class.java)
        .apply { isAccessible = true }.newInstance(app)

    @Test fun databaseVersionOneAndTwoUpgradeWithoutLosingTheActiveTask() {
        for (version in 1..2) {
            app.deleteDatabase("survey_tasks.db")
            val file = app.getDatabasePath("survey_tasks.db")
            file.parentFile?.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("""CREATE TABLE survey_task(id TEXT PRIMARY KEY,name TEXT NOT NULL,started_at INTEGER NOT NULL,
                    ended_at INTEGER,started_elapsed_ms INTEGER NOT NULL,clock_id TEXT NOT NULL
                    ${if (version == 2) ",need_log INTEGER NOT NULL DEFAULT 0" else ""})""")
                db.execSQL("INSERT INTO survey_task(id,name,started_at,started_elapsed_ms,clock_id) VALUES('legacy','keep',100,10,'clock')")
                db.execSQL("CREATE TABLE sentinel(value TEXT)")
                db.execSQL("INSERT INTO sentinel VALUES('keep history')")
                db.version = version
            }
            open().use { store ->
                assertEquals(3, store.readableDatabase.version)
                assertEquals("legacy", store.active.value?.id)
                assertEquals("keep", store.active.value?.name)
                assertFalse(store.active.value!!.needLog)
                store.readableDatabase.rawQuery("SELECT execution_plan_id FROM survey_task", null).use {
                    assertTrue(it.moveToFirst()); assertTrue(it.isNull(0))
                }
                store.readableDatabase.rawQuery("SELECT value FROM sentinel", null).use {
                    assertTrue(it.moveToFirst()); assertEquals("keep history", it.getString(0))
                }
            }
        }
    }

    @Test fun exclusiveStartAndConditionalFinishDoNotReplaceAnotherTask() {
        open().use { store ->
            val original = store.start("manual")
            assertThrows(IllegalStateException::class.java) { store.start("plan", requireIdle = true) }
            store.finish("wrong-task")
            assertEquals(original.id, store.active.value?.id)
            store.recoverInterruptedExecution()
            assertEquals(original.id, store.active.value?.id)
            store.finish(original.id)
            assertNull(store.active.value)
        }
    }

    @Test fun planOwnershipSurvivesTheCrashWindowBeforeRunSnapshotExists() {
        val id = open().use { it.start("plan", requireIdle = true, executionPlanId = "plan-id").id }
        open().use { restored ->
            assertEquals(id, restored.active.value?.id)
            restored.recoverInterruptedExecution()
            assertNull(restored.active.value)
            assertNotNull(restored.recentTasks().single().endedAt)
            assertEquals("task_end", restored.events(id).last().kind)
        }
    }

    @Test fun fullExportStreamsEventsPastTheUiWindowAndIsTaskScoped() {
        open().use { store ->
            val first = store.start("first")
            val db = store.writableDatabase
            db.beginTransaction()
            try {
                repeat(10_100) { i -> db.execSQL("""INSERT INTO survey_event(id,task_id,time,elapsed_ms,clock_id,source,kind,title,detail,time_basis)
                    VALUES(?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any>("event-$i", first.id, i.toLong(), i.toLong(), "clock", "test", "event", "event $i", "", "received")) }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            store.finish(first.id)
            val second = store.start("second")
            val out = java.io.StringWriter()
            assertEquals(10_102L, store.writeEvents(first.id, out))
            assertTrue(out.toString().contains("event-10099")); assertFalse(out.toString().contains(second.id))
            store.finish(second.id)
        }
    }

    @Test fun cqtTaskWithoutRawRecordingStillOwnsAPersistentLocationJournal() {
        open().use { store ->
            val task = store.start("CQT without DIAG", needLog = false,
                locationMode = com.craxiom.networksurvey.model.SurveyLocationMode.CQT)
            val root = TaskDiagnosticArchive.directory(app, task.id)
            assertTrue(root.walkTopDown().any { it.name == "active.cqt.jsonl" })
            assertFalse(java.io.File(app.noBackupFilesDir, "qmdl/active.session").exists())
            store.finish(task.id)
            assertTrue(root.walkTopDown().any { it.name == "task-${task.id}.cqt.jsonl" })
            assertTrue(root.walkTopDown().any { it.name == "task-${task.id}.cqt.json" })
        }
    }
}
