package com.craxiom.networksurvey.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.SystemClock
import com.craxiom.networksurvey.model.SurveyEvent
import com.craxiom.networksurvey.model.SurveyLocationMode
import com.craxiom.networksurvey.model.SurveyTask
import com.craxiom.networksurvey.ui.rootdiag.SignalCsvConfig
import com.craxiom.networksurvey.ui.rootdiag.TaskRecordingFormat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Tasks survive navigation and process restarts; only explicit finish/new closes them. */
internal class SurveyTaskStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "survey_tasks.db", null, 3) {
    private val appContext = context.applicationContext
    private val activeState = MutableStateFlow<SurveyTask?>(null)
    val active = activeState.asStateFlow()
    private val revisionState = MutableStateFlow(0L)
    val revision = revisionState.asStateFlow()
    private val boundMissions = mutableSetOf<Pair<String, String>>()
    private var activeMission: String? = null

    init {
        // A standalone recording interrupted by process death is closed, never resumed as the active task.
        runCatching {
            writableDatabase.execSQL("UPDATE survey_task SET ended_at=? WHERE ended_at IS NULL AND execution_plan_id=?",
                arrayOf<Any>(System.currentTimeMillis(), STANDALONE_RECORDING_MARKER))
        }.onFailure { timber.log.Timber.w(it, "Could not close interrupted standalone recordings") }
        readableDatabase.rawQuery(
            "SELECT id,name,started_at,started_elapsed_ms,clock_id,need_log FROM survey_task WHERE ended_at IS NULL " +
                "AND (execution_plan_id IS NULL OR execution_plan_id != ?) ORDER BY started_at DESC LIMIT 1",
            arrayOf(STANDALONE_RECORDING_MARKER),
        ).use { if (it.moveToFirst()) activeState.value = SurveyTask(it.getString(0), it.getString(1), it.getLong(2),
            startedElapsedMs = it.getLong(3), clockId = it.getString(4), needLog = it.getInt(5) != 0) }
        activeState.value?.let { active ->
            runCatching { TaskDiagnosticArchive.start(appContext, taskMetadata(active.id).put("recovered", true)) }
                .onFailure { timber.log.Timber.w(it, "Could not resume task diagnostic archive") }
            runCatching { TaskLocationCapture.start(appContext, active.id) }
                .onFailure { timber.log.Timber.w(it, "Could not resume task location capture") }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE survey_task(id TEXT PRIMARY KEY,name TEXT NOT NULL,started_at INTEGER NOT NULL,ended_at INTEGER,started_elapsed_ms INTEGER NOT NULL,clock_id TEXT NOT NULL,need_log INTEGER NOT NULL DEFAULT 0,execution_plan_id TEXT)")
        db.execSQL("CREATE TABLE task_mission(task_id TEXT NOT NULL,mission_id TEXT NOT NULL,PRIMARY KEY(task_id,mission_id))")
        db.execSQL("""CREATE TABLE survey_event(id TEXT PRIMARY KEY,task_id TEXT NOT NULL,time INTEGER NOT NULL,
            elapsed_ms INTEGER NOT NULL,clock_id TEXT NOT NULL,source TEXT NOT NULL,kind TEXT NOT NULL,
            title TEXT NOT NULL,detail TEXT NOT NULL,subscription_id INTEGER,sim_slot INTEGER,rat TEXT,pci INTEGER,arfcn INTEGER,source_time_ms INTEGER,time_basis TEXT NOT NULL)""")
        db.execSQL("CREATE INDEX idx_event_task_time ON survey_event(task_id,time)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE survey_task ADD COLUMN need_log INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 3) db.execSQL("ALTER TABLE survey_task ADD COLUMN execution_plan_id TEXT")
    }

    /**
     * Returns the running task, or creates one with no DT/CQT choice.
     * Mission start and map tracking must not call this; they only attach to a task the user created.
     */
    @Synchronized fun ensure(): SurveyTask = activeState.value ?: start()

    /** Returns the running test task only. Viewing live packets must not open a recording session. */
    @Synchronized fun observationTask(): SurveyTask? = activeState.value

    /**
     * [locationMode], [recordingFormat] and the CSV setup are stored by task id, not as survey_task columns.
     * [needLog] means the task records something; [recordingFormat] says what (QMDL, DLF or Csv).
     * Blank names may show DT or CQT. The format is written before the active task is published.
     */
    @Synchronized fun start(
        name: String = "",
        needLog: Boolean = false,
        locationMode: SurveyLocationMode? = null,
        recordingFormat: String? = null,
        requireIdle: Boolean = false,
        executionPlanId: String? = null,
        volumePolicy: RecordingVolumePolicy = RecordingVolumePolicy(),
        csvConfig: SignalCsvConfig? = null,
    ): SurveyTask {
        check(!requireIdle || activeState.value == null) { "请先结束当前测试任务" }
        val previousTask = activeState.value
        val now = System.currentTimeMillis()
        val requested = name.trim().take(80)
        val task = SurveyTask(UUID.randomUUID().toString(), requested.ifBlank {
            val kind = locationMode?.let { "${it.name} " }.orEmpty()
            kind + "采集 " + SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(now))
        }, now, startedElapsedMs = SystemClock.elapsedRealtime(), clockId = CLOCK_ID, needLog = needLog)
        val db = writableDatabase
        db.beginTransaction()
        try {
            activeState.value?.let {
                db.execSQL("UPDATE survey_task SET ended_at=? WHERE id=?", arrayOf<Any>(now, it.id))
                insertEvent(db, lifecycle(it, now, "task_end", "任务结束"))
            }
            db.insertOrThrow("survey_task", null, ContentValues().apply {
                put("id", task.id); put("name", task.name); put("started_at", now)
                put("started_elapsed_ms", task.startedElapsedMs); put("clock_id", task.clockId)
                put("need_log", if (task.needLog) 1 else 0)
                put("execution_plan_id", executionPlanId)
            })
            insertEvent(db, lifecycle(task, now, "task_start", "任务开始"))
            activeMission?.let { mission ->
                db.insertWithOnConflict("task_mission", null, ContentValues().apply {
                    put("task_id", task.id); put("mission_id", mission)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        previousTask?.let { previous ->
            runCatching { TaskDiagnosticArchive.finish(appContext, previous.id, taskMetadata(previous.id)) }
                .onFailure { timber.log.Timber.w(it, "Could not flush previous task archive") }
            runCatching { TaskLocationCapture.finish(previous.id) }
                .onFailure { timber.log.Timber.w(it, "Could not finish previous task location") }
        }
        locationMode?.let { mode ->
            val remembered = runCatching { rememberSurveyLocationMode(appContext, task.id, mode) }.getOrDefault(false)
            if (!remembered) timber.log.Timber.w("Could not remember DT/CQT choice for this task")
        }
        if (task.needLog) {
            rememberVolumePolicy(appContext, task.id, volumePolicy)
            val formatName = recordingFormat?.trim().orEmpty()
            if (formatName.isNotEmpty()) {
                val remembered = runCatching {
                    rememberSurveyRecordingFormat(appContext, task.id, formatName)
                }.getOrDefault(false)
                if (!remembered) timber.log.Timber.w("Could not remember air-interface format for this task")
            }
            if (formatName == TaskRecordingFormat.CSV_STORAGE_NAME) {
                val remembered = runCatching {
                    rememberTaskCsvConfig(appContext, task.id, csvConfig ?: SignalCsvConfig())
                }.getOrDefault(false)
                if (!remembered) timber.log.Timber.w("Could not remember CSV fields for this task")
            }
        }
        activeState.value = task
        runCatching { TaskDiagnosticArchive.start(appContext, taskMetadata(task.id)) }
            .onFailure { timber.log.Timber.w(it, "Could not start task diagnostic archive") }
        runCatching { TaskLocationCapture.start(appContext, task.id) }
            .onFailure { timber.log.Timber.w(it, "Could not start task location capture") }
        activeMission?.let { boundMissions.add(task.id to it) }
        revisionState.value++
        return task
    }

    @Synchronized fun finish(expectedTaskId: String? = null) {
        val task = activeState.value ?: return
        if (expectedTaskId != null && task.id != expectedTaskId) return
        val now = System.currentTimeMillis()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("UPDATE survey_task SET ended_at=? WHERE id=?", arrayOf<Any>(now, task.id))
            insertEvent(db, lifecycle(task, now, "task_end", "任务结束"))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val archive = runCatching { TaskDiagnosticArchive.finish(appContext, task.id, taskMetadata(task.id)) }
            .onFailure { timber.log.Timber.w(it, "Could not flush task diagnostic archive") }
        val location = runCatching { TaskLocationCapture.finish(task.id) }
            .onFailure { timber.log.Timber.w(it, "Could not finish task location capture") }
        activeState.value = null
        revisionState.value++
        val failures = listOfNotNull(archive.exceptionOrNull(), location.exceptionOrNull())
        if (failures.isNotEmpty()) throw java.io.IOException("任务日志或位置数据未完整保存", failures.first()).apply {
            failures.drop(1).forEach(::addSuppressed)
        }
    }

    /**
     * A QMDL/DLF recording started without a task gets its own task row, so data
     * management can list, export and delete it like any other dataset. It never
     * becomes the active task (no map track, CSV or task UI); [closeRecordingTask] ends it.
     */
    @Synchronized fun createRecordingTask(name: String, recordingFormat: String): SurveyTask {
        val now = System.currentTimeMillis()
        val task = SurveyTask(UUID.randomUUID().toString(), name.trim().take(80), now,
            startedElapsedMs = SystemClock.elapsedRealtime(), clockId = CLOCK_ID, needLog = true)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertOrThrow("survey_task", null, ContentValues().apply {
                put("id", task.id); put("name", task.name); put("started_at", now)
                put("started_elapsed_ms", task.startedElapsedMs); put("clock_id", task.clockId)
                put("need_log", 1)
                put("execution_plan_id", STANDALONE_RECORDING_MARKER)
            })
            insertEvent(db, lifecycle(task, now, "task_start", "录制开始"))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        runCatching { rememberSurveyRecordingFormat(appContext, task.id, recordingFormat) }
        revisionState.value++
        return task
    }

    /** Ends a standalone recording task; a no-op for any other task or one already ended. */
    @Synchronized fun closeRecordingTask(taskId: String) {
        val task = task(taskId) ?: return
        val now = System.currentTimeMillis()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val updated = db.update("survey_task", ContentValues().apply { put("ended_at", now) },
                "id=? AND ended_at IS NULL AND execution_plan_id=?", arrayOf(taskId, STANDALONE_RECORDING_MARKER))
            if (updated > 0) insertEvent(db, lifecycle(task, now, "task_end", "录制结束"))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        revisionState.value++
    }

    /** Permanently remove a completed task and its timeline rows. */
    @Synchronized fun deleteFinished(taskId: String) {
        require(taskId.isNotBlank())
        check(activeState.value?.id != taskId) { "请先结束当前测试任务" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("survey_event", "task_id=?", arrayOf(taskId))
            db.delete("task_mission", "task_id=?", arrayOf(taskId))
            check(db.delete("survey_task", "id=?", arrayOf(taskId)) > 0) { "测试任务不存在" }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        revisionState.value++
    }

    /** The marker is inserted with the task, covering a crash before the run snapshot is written. */
    @Synchronized fun recoverInterruptedExecution() {
        val id = activeState.value?.id ?: return
        val owned = readableDatabase.rawQuery(
            "SELECT execution_plan_id FROM survey_task WHERE id=?", arrayOf(id),
        ).use { it.moveToFirst() && !it.isNull(0) }
        if (owned) finish(id)
    }

    @Synchronized fun bindMission(taskId: String, missionId: String?) {
        if (missionId.isNullOrBlank()) return
        val key = taskId to missionId
        if (key in boundMissions) return
        writableDatabase.insertWithOnConflict("task_mission", null, ContentValues().apply {
            put("task_id", taskId); put("mission_id", missionId)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        boundMissions.add(key)
    }

    @Synchronized private fun missionState(missionId: String?, active: Boolean) {
        activeMission = missionId?.takeIf { active && it.isNotBlank() }
        val taskId = missionTaskToBind(activeState.value?.id, missionId, active) ?: return
        activeMission?.let { bindMission(taskId, it) }
    }

    @Synchronized fun append(event: SurveyEvent) {
        insertEvent(writableDatabase, event)
        revisionState.value++
    }

    fun events(taskId: String, limit: Int = EVENT_LIMIT + 1): List<SurveyEvent> =
        readableDatabase.query("survey_event", null, "task_id=?", arrayOf(taskId),
            null, null, "time DESC,rowid DESC", limit.coerceIn(1, EVENT_LIMIT + 1).toString()).use { c ->
            buildList {
                fun text(key: String) = c.getString(c.getColumnIndexOrThrow(key))
                fun number(key: String) = c.getLong(c.getColumnIndexOrThrow(key))
                fun optional(key: String) = c.getColumnIndexOrThrow(key).let { if (c.isNull(it)) null else c.getInt(it) }
                while (c.moveToNext()) add(SurveyEvent(text("id"), text("task_id"), number("time"),
                    number("elapsed_ms"), text("clock_id"), text("source"), text("kind"), text("title"),
                    text("detail"), optional("subscription_id"), optional("sim_slot"),
                    text("rat"), optional("pci"), optional("arfcn"),
                    c.getColumnIndexOrThrow("source_time_ms").let { if (c.isNull(it)) null else c.getLong(it) }, text("time_basis")))
            }.asReversed()
        }

    fun writeEvents(taskId: String, output: java.io.Writer): Long =
        readableDatabase.query("survey_event", null, "task_id=?", arrayOf(taskId),
            null, null, "time ASC,rowid ASC").use { c ->
            var count = 0L
            while (c.moveToNext()) {
                fun text(key: String) = c.getString(c.getColumnIndexOrThrow(key))
                fun long(key: String) = c.getLong(c.getColumnIndexOrThrow(key))
                fun optional(key: String): Any = c.getColumnIndexOrThrow(key).let { index ->
                    if (c.isNull(index)) JSONObject.NULL else c.getLong(index)
                }
                output.append(JSONObject().put("type", "task_event").put("id", text("id"))
                    .put("task_id", taskId).put("time_ms", long("time")).put("elapsed_ms", long("elapsed_ms"))
                    .put("clock_id", text("clock_id")).put("source", text("source")).put("kind", text("kind"))
                    .put("title", text("title")).put("detail", text("detail"))
                    .put("subscription_id", optional("subscription_id")).put("sim_slot", optional("sim_slot"))
                    .put("rat", text("rat") ?: JSONObject.NULL).put("pci", optional("pci"))
                    .put("arfcn", optional("arfcn")).put("source_time_ms", optional("source_time_ms"))
                    .put("time_basis", text("time_basis")).toString()).append('\n')
                count++
            }
            count
        }

    fun taskMetadata(taskId: String): JSONObject {
        val result = JSONObject().put("task_id", taskId)
        readableDatabase.rawQuery("SELECT name,started_at,ended_at,started_elapsed_ms,clock_id,need_log,execution_plan_id FROM survey_task WHERE id=?", arrayOf(taskId)).use {
            if (it.moveToFirst()) result.put("name", it.getString(0)).put("started_at", it.getLong(1))
                .put("ended_at", if (it.isNull(2)) JSONObject.NULL else it.getLong(2))
                .put("started_elapsed_ms", it.getLong(3)).put("clock_id", it.getString(4))
                .put("need_log", it.getInt(5) != 0)
                .put("execution_plan_id", if (it.isNull(6)) JSONObject.NULL else it.getString(6))
        }
        val missions = org.json.JSONArray()
        readableDatabase.rawQuery("SELECT mission_id FROM task_mission WHERE task_id=? ORDER BY mission_id", arrayOf(taskId))
            .use { while (it.moveToNext()) missions.put(it.getString(0)) }
        val volume = recallVolumePolicy(appContext, taskId)
        runCatching { TestPlanStore.get(appContext).taskExport(taskId) }
            .onSuccess { it?.let { execution -> result.put("execution", execution) } }
            .onFailure { result.put("execution_unavailable", true) }
        result.put("location_mode", recallSurveyLocationMode(appContext, taskId)?.name ?: JSONObject.NULL)
            .put("recording_format", recallSurveyRecordingFormat(appContext, taskId) ?: JSONObject.NULL)
        return result.put("mission_ids", missions).put("recording_volume_mib", volume.mebibytes)
            .put("recording_volume_minutes", volume.minutes)
    }

    fun task(taskId: String): SurveyTask? = readableDatabase.rawQuery(
        "SELECT id,name,started_at,ended_at,started_elapsed_ms,clock_id,need_log FROM survey_task WHERE id=?",
        arrayOf(taskId),
    ).use { c -> if (!c.moveToFirst()) null else SurveyTask(c.getString(0), c.getString(1), c.getLong(2),
        if (c.isNull(3)) null else c.getLong(3), c.getLong(4), c.getString(5), c.getInt(6) != 0) }

    fun eventCount(taskId: String): Long = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM survey_event WHERE task_id=?", arrayOf(taskId),
    ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    fun recentTasks(): List<SurveyTask> = readableDatabase.rawQuery(
        "SELECT id,name,started_at,ended_at,started_elapsed_ms,clock_id,need_log FROM survey_task ORDER BY started_at DESC LIMIT 200", null,
    ).use { c -> buildList {
        while (c.moveToNext()) add(SurveyTask(c.getString(0), c.getString(1), c.getLong(2),
            if (c.isNull(3)) null else c.getLong(3), c.getLong(4), c.getString(5), c.getInt(6) != 0))
    } }

    private fun lifecycle(task: SurveyTask, now: Long, kind: String, title: String) =
        SurveyEvent(UUID.randomUUID().toString(), task.id, now, SystemClock.elapsedRealtime(), CLOCK_ID,
            "task", kind, title, task.name)

    private fun insertEvent(db: SQLiteDatabase, e: SurveyEvent) {
        db.insertOrThrow("survey_event", null, ContentValues().apply {
            put("id", e.id); put("task_id", e.taskId); put("time", e.time); put("elapsed_ms", e.elapsedMs)
            put("clock_id", e.clockId); put("source", e.source); put("kind", e.kind); put("title", e.title)
            put("detail", e.detail); put("subscription_id", e.subscriptionId); put("sim_slot", e.simSlot)
            put("rat", e.rat); put("pci", e.pci); put("arfcn", e.arfcn)
            put("source_time_ms", e.sourceTimeMs)
            put("time_basis", e.timeBasis)
        })
    }

    companion object {
        const val EVENT_LIMIT = 10_000
        /** execution_plan_id of a task row that only owns a recording started without a task. */
        const val STANDALONE_RECORDING_MARKER = "standalone-recording"
        val CLOCK_ID: String = UUID.randomUUID().toString()
        @JvmStatic fun peekActiveTaskId(): String? = instance?.active?.value?.id
        @JvmStatic fun clockId(): String = CLOCK_ID
        @Volatile private var instance: SurveyTaskStore? = null
        private val missionWriter = java.util.concurrent.Executors.newSingleThreadExecutor()
        fun get(context: Context): SurveyTaskStore = instance ?: synchronized(this) {
            instance ?: SurveyTaskStore(context).also { instance = it }
        }
        @JvmStatic fun onMissionState(context: Context, missionId: String?, active: Boolean) {
            val app = context.applicationContext
            missionWriter.execute {
                try { get(app).missionState(missionId, active) }
                catch (error: android.database.SQLException) { timber.log.Timber.w(error, "Could not link survey Mission ID") }
            }
        }
    }
}

/** A mission start binds the id only when a test task already exists. It does not create one. */
internal fun missionTaskToBind(activeTaskId: String?, missionId: String?, sessionActive: Boolean): String? {
    if (!sessionActive || missionId.isNullOrBlank() || activeTaskId.isNullOrBlank()) return null
    return activeTaskId
}

/** Map tracking records into the current task. A blank id is not a task. */
internal fun existingTaskForMapTracking(activeTaskId: String?): String? =
    activeTaskId?.trim()?.takeIf { it.isNotEmpty() }

internal fun SurveyEvent.toJson(): JSONObject = JSONObject()
    .put("type", "task_event").put("id", id).put("task_id", taskId).put("time_ms", time)
    .put("elapsed_ms", elapsedMs).put("clock_id", clockId).put("source", source).put("kind", kind)
    .put("title", title).put("detail", detail).put("subscription_id", subscriptionId ?: JSONObject.NULL)
    .put("sim_slot", simSlot ?: JSONObject.NULL).put("rat", rat ?: JSONObject.NULL)
    .put("pci", pci ?: JSONObject.NULL).put("arfcn", arfcn ?: JSONObject.NULL)
    .put("source_time_ms", sourceTimeMs ?: JSONObject.NULL).put("time_basis", timeBasis)
