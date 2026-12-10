package com.craxiom.networksurvey.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.craxiom.networksurvey.model.*
import com.craxiom.networksurvey.ui.rootdiag.DiagLogFormat
import com.craxiom.networksurvey.ui.rootdiag.SignalCsvFormat
import com.craxiom.networksurvey.ui.rootdiag.TaskRecordingFormat
import com.craxiom.networksurvey.ui.speedtest.*
import com.craxiom.networksurvey.util.CryptoManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Plan credentials and immutable run snapshots use the same Keystore encryption as speed profiles. */
internal class TestPlanStore internal constructor(
    context: Context,
    private val encrypt: (String) -> String?,
    private val decrypt: (String) -> String?,
) : SQLiteOpenHelper(context.applicationContext, "test_plans.db", null, 2) {
    private val revisionState = MutableStateFlow(0L)
    val revision = revisionState.asStateFlow()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE test_plan(id TEXT PRIMARY KEY,name TEXT NOT NULL,payload TEXT NOT NULL,updated_at INTEGER NOT NULL)")
        db.execSQL("""CREATE TABLE test_run(task_id TEXT PRIMARY KEY,name TEXT NOT NULL,snapshot TEXT NOT NULL,
            started_at INTEGER NOT NULL,ended_at INTEGER,outcome TEXT NOT NULL,detail TEXT NOT NULL,recording_outcome TEXT)""")
        db.execSQL("""CREATE TABLE test_attempt(task_id TEXT NOT NULL,step_id TEXT NOT NULL,title TEXT NOT NULL,
            ordinal INTEGER NOT NULL,loop INTEGER NOT NULL,repeat INTEGER NOT NULL,started_at INTEGER NOT NULL,
            ended_at INTEGER,outcome TEXT NOT NULL,bytes INTEGER,seconds REAL,peak INTEGER,detail TEXT NOT NULL,upload INTEGER NOT NULL,
            PRIMARY KEY(task_id,ordinal))""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE test_run ADD COLUMN recording_outcome TEXT")
    }

    @Synchronized fun save(plan: TestPlan) {
        plan.validate()
        val encrypted = encrypt(plan.toJson().toString()) ?: error("无法加密测试计划")
        writableDatabase.insertWithOnConflict("test_plan", null, ContentValues().apply {
            put("id", plan.id); put("name", plan.name); put("payload", encrypted)
            put("updated_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) { "无法保存测试计划" } }
        revisionState.value++
    }

    fun plans(): List<TestPlan> = readableDatabase.rawQuery("SELECT payload FROM test_plan ORDER BY updated_at DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(decode(c.getString(0))) }
    }

    fun plan(id: String): TestPlan = readableDatabase.rawQuery("SELECT payload FROM test_plan WHERE id=?", arrayOf(id)).use {
        check(it.moveToFirst()) { "测试计划已删除" }
        decode(it.getString(0))
    }

    @Synchronized fun delete(id: String) {
        writableDatabase.delete("test_plan", "id=?", arrayOf(id))
        revisionState.value++
    }

    @Synchronized fun begin(taskId: String, plan: TestPlan) {
        val encrypted = encrypt(plan.toJson().toString()) ?: error("无法保存执行快照")
        writableDatabase.insertOrThrow("test_run", null, ContentValues().apply {
            put("task_id", taskId); put("name", plan.name); put("snapshot", encrypted)
            put("started_at", System.currentTimeMillis()); put("outcome", TestRunOutcome.Running.name); put("detail", "")
        })
        revisionState.value++
    }

    @Synchronized fun attempt(value: TestAttempt) {
        writableDatabase.insertWithOnConflict("test_attempt", null, ContentValues().apply {
            put("task_id", value.taskId); put("step_id", value.stepId); put("title", value.title)
            put("ordinal", value.ordinal); put("loop", value.loop); put("repeat", value.repeat)
            put("started_at", value.startedAt)
            if (value.outcome != TestRunOutcome.Running) put("ended_at", value.endedAt)
            put("outcome", value.outcome.name); put("detail", value.detail)
            put("upload", if (value.upload) 1 else 0)
            value.result?.let { put("bytes", it.bytes); put("seconds", it.seconds); put("peak", it.peak) }
        }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) { "无法保存测试结果" } }
        revisionState.value++
    }

    @Synchronized fun finish(taskId: String, outcome: TestRunOutcome, detail: String,
                             recordingOutcome: TestRecordingOutcome? = null) {
        writableDatabase.update("test_run", ContentValues().apply {
            put("ended_at", System.currentTimeMillis()); put("outcome", outcome.name); put("detail", detail)
            put("recording_outcome", recordingOutcome?.name)
        }, "task_id=? AND ended_at IS NULL", arrayOf(taskId))
        revisionState.value++
    }

    @Synchronized fun deleteRun(taskId: String) {
        writableDatabase.delete("test_attempt", "task_id=?", arrayOf(taskId))
        writableDatabase.delete("test_run", "task_id=?", arrayOf(taskId))
        revisionState.value++
    }

    @Synchronized fun markSaveFailure(taskId: String, detail: String) {
        writableDatabase.update("test_run", ContentValues().apply {
            put("outcome", TestRunOutcome.Failed.name)
            put("recording_outcome", TestRecordingOutcome.Failed.name)
            put("detail", detail)
        }, "task_id=?", arrayOf(taskId))
        revisionState.value++
    }

    /** Called once by the new process, never by a screen recreating its composition. */
    @Synchronized fun interruptUnfinished(): List<String> {
        val ids = readableDatabase.rawQuery("SELECT task_id FROM test_run WHERE ended_at IS NULL", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { id ->
                val end = ContentValues().apply {
                    put("ended_at", System.currentTimeMillis()); put("outcome", TestRunOutcome.Interrupted.name)
                    put("detail", "应用进程中断，未自动恢复流量测试")
                }
                db.update("test_run", end, "task_id=? AND ended_at IS NULL", arrayOf(id))
                db.update("test_attempt", end, "task_id=? AND ended_at IS NULL", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (ids.isNotEmpty()) revisionState.value++
        return ids
    }

    fun runs(): List<TestRunSummary> = readableDatabase.rawQuery(
        "SELECT task_id,name,started_at,ended_at,outcome,detail,recording_outcome FROM test_run ORDER BY started_at DESC LIMIT 50", null,
    ).use { c -> buildList {
        while (c.moveToNext()) add(TestRunSummary(c.getString(0), c.getString(1), c.getLong(2),
            if (c.isNull(3)) null else c.getLong(3), TestRunOutcome.valueOf(c.getString(4)), c.getString(5),
            c.getString(6)?.let { value -> TestRecordingOutcome.entries.firstOrNull { it.name == value } }))
    } }

    fun attempts(taskId: String): List<TestAttempt> = readableDatabase.rawQuery(
        "SELECT * FROM test_attempt WHERE task_id=? ORDER BY ordinal", arrayOf(taskId),
    ).use { c -> buildList {
        fun text(key: String) = c.getString(c.getColumnIndexOrThrow(key))
        fun long(key: String) = c.getLong(c.getColumnIndexOrThrow(key))
        while (c.moveToNext()) add(TestAttempt(taskId, text("step_id"), text("title"), long("ordinal").toInt(),
            long("loop").toInt(), long("repeat").toInt(), long("started_at"), long("ended_at"),
            TestRunOutcome.valueOf(text("outcome")), if (c.isNull(c.getColumnIndexOrThrow("bytes"))) null else
                SpeedResult(long("bytes"), c.getDouble(c.getColumnIndexOrThrow("seconds")), long("peak")), text("detail"), long("upload") != 0L))
    } }

    /** Export execution settings and results without server credentials or raw endpoint paths. */
    fun taskExport(taskId: String): JSONObject? = readableDatabase.rawQuery(
        "SELECT name,snapshot,started_at,ended_at,outcome,detail,recording_outcome FROM test_run WHERE task_id=?",
        arrayOf(taskId),
    ).use { c ->
        if (!c.moveToFirst()) return null
        val plan = testPlanFromJson(JSONObject(decrypt(c.getString(1)) ?: error("无法解密测试计划")))
        val stepNames = plan.steps.associate { it.id to it.title }
        JSONObject().put("task_id", taskId).put("name", c.getString(0))
            .put("started_at_ms", c.getLong(2))
            .put("ended_at_ms", if (c.isNull(3)) JSONObject.NULL else c.getLong(3))
            .put("outcome", c.getString(4)).put("detail", archiveSafeText(c.getString(5)))
            .put("recording_outcome", c.getString(6) ?: JSONObject.NULL)
            .put("plan", plan.toArchiveJson())
            .put("attempts", JSONArray(attempts(taskId).map { attempt ->
                JSONObject().put("step_id", attempt.stepId).put("title", stepNames[attempt.stepId] ?: attempt.title)
                    .put("ordinal", attempt.ordinal).put("loop", attempt.loop).put("repeat", attempt.repeat)
                    .put("started_at_ms", attempt.startedAt).put("ended_at_ms", attempt.endedAt)
                    .put("outcome", attempt.outcome.name).put("upload", attempt.upload)
                    .put("bytes", attempt.result?.bytes ?: JSONObject.NULL)
                    .put("seconds", attempt.result?.seconds ?: JSONObject.NULL)
                    .put("peak_bps", attempt.result?.peak ?: JSONObject.NULL)
                    .put("detail", archiveSafeText(attempt.detail))
            })).put("secrets_exported", false)
    }

    private fun decode(value: String): TestPlan = testPlanFromJson(JSONObject(decrypt(value) ?: error("无法解密测试计划")))

    companion object {
        @Volatile private var instance: TestPlanStore? = null
        fun get(context: Context): TestPlanStore = instance ?: synchronized(this) {
            instance ?: CryptoManager().let { crypto ->
                TestPlanStore(context, crypto::encrypt, crypto::decrypt).also { instance = it }
            }
        }
    }
}

private fun TestPlan.toArchiveJson(): JSONObject = JSONObject()
    .put("id", id).put("name", name).put("loops", loops).put("stop_on_failure", stopOnFailure)
    .put("recording_only", recordingOnly)
    .put("keep_recording_until_stopped", keepRecordingUntilStopped)
    .put("need_log", needLog).put("recording", recording.name)
    .put("recording_format", recording.diagFormat?.name ?: JSONObject.NULL)
    .put("csv_fields", if (recording == TaskRecordingFormat.Csv) SignalCsvFormat.serializeFields(csvFields) else JSONObject.NULL)
    .put("csv_interval_ms", if (recording == TaskRecordingFormat.Csv) csvIntervalMs else JSONObject.NULL)
    .put("location_mode", locationMode.name)
    .put("volume_mib", volumeMiB).put("volume_minutes", volumeMinutes)
    .put("steps", JSONArray(steps.map { step ->
        JSONObject().put("id", step.id).put("name", step.title).put("enabled", step.enabled)
            .put("protocol", step.server.protocol.name).put("upload", step.upload)
            .put("seconds", step.seconds).put("streams", step.streams)
            .put("upload_megabytes", step.uploadMegabytes).put("repeats", step.repeats)
            .put("interval_seconds", step.intervalSeconds)
    }))

private fun archiveSafeText(value: String): String =
    value.replace(Regex("(?i)(https?://)[^/@\\s]+:[^/@\\s]+@"), "$1[redacted]@")
        .replace(Regex("(?i)([?&](?:token|key|password|passwd|secret|auth|user)=)[^&#\\s]*"), "$1[redacted]")
        .take(2_000)

/**
 * `recording` is the task recording (None, Csv, Qmdl, Dlf). `need_log` and `recording_format` are still
 * written in their old meaning (a QMDL/DLF recording) so an older app reads a CSV plan as not recording.
 */
internal fun TestPlan.toJson(): JSONObject = JSONObject().put("version", 1).put("id", id).put("name", name)
    .put("loops", loops).put("stop_on_failure", stopOnFailure)
    .put("recording_only", recordingOnly)
    .put("keep_recording_until_stopped", keepRecordingUntilStopped)
    .put("recording", recording.name).put("need_log", recording.diagFormat != null)
    .put("recording_format", (recording.diagFormat ?: DiagLogFormat.Qmdl).name)
    .put("csv_fields", SignalCsvFormat.serializeFields(csvFields)).put("csv_interval_ms", csvIntervalMs)
    .put("location_mode", locationMode.name)
    .put("volume_mib", volumeMiB).put("volume_minutes", volumeMinutes)
    .put("steps", JSONArray(steps.map { step -> JSONObject().put("id", step.id).put("name", step.name)
        .put("enabled", step.enabled).put("upload", step.upload).put("seconds", step.seconds)
        .put("streams", step.streams).put("upload_mb", step.uploadMegabytes).put("repeats", step.repeats)
        .put("interval", step.intervalSeconds).put("server", JSONObject().put("protocol", step.server.protocol.name)
            .put("address", step.server.address).put("download", step.server.downloadPath).put("upload", step.server.uploadPath)
            .put("user", step.server.user).put("password", step.server.password).put("passive", step.server.passive)
            .put("name", step.server.name).put("upload_mode", step.server.uploadMode)
            .put("timeout", step.server.timeoutSeconds).put("ip_family", step.server.ipFamily.name)) }))

internal fun testPlanFromJson(json: JSONObject): TestPlan {
    require(json.getInt("version") == 1) { "不支持的测试计划版本" }
    val steps = json.getJSONArray("steps")
    require(steps.length() <= 20)
    return TestPlan(json.getString("id"), json.getString("name"), List(steps.length()) { index ->
        val step = steps.getJSONObject(index)
        val server = step.getJSONObject("server")
        TestStep(step.getString("id"), step.getString("name"), step.getBoolean("enabled"), SpeedServer(
            SpeedProtocol.valueOf(server.getString("protocol")), server.getString("address"), server.getString("download"),
            server.getString("upload"), server.getString("user"), server.getString("password"), server.getBoolean("passive"),
            server.getString("name"), server.getBoolean("upload_mode"), server.getInt("timeout"),
            IpFamily.valueOf(server.getString("ip_family"))), step.getBoolean("upload"), step.getInt("seconds"),
            step.getInt("streams"), step.getInt("upload_mb"), step.getInt("repeats"), step.getInt("interval"))
    }, json.getInt("loops"), json.getBoolean("stop_on_failure"),
        TaskRecordingFormat.fromPlanJson(
            json.optString("recording").takeIf { json.has("recording") && !json.isNull("recording") },
            json.optBoolean("need_log", false),
            json.optString("recording_format").takeIf { json.has("recording_format") && !json.isNull("recording_format") },
        ),
        if (json.has("csv_fields") && !json.isNull("csv_fields")) SignalCsvFormat.parseFields(json.getString("csv_fields"))
        else com.craxiom.networksurvey.ui.rootdiag.SignalCsvField.DEFAULTS,
        SignalCsvFormat.clampInterval(json.optLong("csv_interval_ms", SignalCsvFormat.DEFAULT_INTERVAL_MS)),
        SurveyLocationMode.valueOf(json.getString("location_mode")),
        json.optInt("volume_mib", 128), json.optInt("volume_minutes", 0), json.optBoolean("recording_only", false),
        json.optBoolean("keep_recording_until_stopped", false))
}
