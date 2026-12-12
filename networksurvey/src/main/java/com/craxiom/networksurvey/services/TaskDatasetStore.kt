package com.craxiom.networksurvey.services

import android.content.Context
import com.craxiom.networksurvey.db.MapPointDbHelper
import com.craxiom.networksurvey.db.SurveyTaskStore
import com.craxiom.networksurvey.db.TaskDiagnosticArchive
import com.craxiom.networksurvey.db.TestPlanStore
import com.craxiom.networksurvey.db.SpeedTestDbHelper
import com.craxiom.networksurvey.db.recallSurveyLocationMode
import com.craxiom.networksurvey.db.recallSurveyRecordingFormat
import com.craxiom.networksurvey.model.SurveyTask
import com.craxiom.networksurvey.model.MapPointRecord
import com.craxiom.networksurvey.model.SurveyLocationMode
import com.craxiom.networksurvey.ui.rootdiag.SignalCsvCapture
import com.craxiom.networksurvey.ui.rootdiag.CqtFloorPlanLibrary
import com.craxiom.networksurvey.ui.rootdiag.sanitizeTaskId
import java.io.File
import org.json.JSONObject

/** Deletes one finished task and every local file owned by it. */
internal object TaskDatasetStore {
    data class Summary(
        val task: SurveyTask,
        val mode: SurveyLocationMode?,
        val format: String?,
        val files: List<File>,
        val points: Long,
        val events: Long,
        val decodedRows: Long,
        val indoorSamples: List<MapPointRecord>? = null,
    ) {
        val bytes: Long = files.sumOf { it.length() }
        val recordings: List<File> = files.filter { it.extension in setOf("qmdl", "dlf", "csv") && it.length() > 0 }
        val exportableLogs: List<File> = recordings + files.filter {
            it.name.startsWith("diagnostics-") && it.extension == "jsonl" && it.length() > 0
        }
        val volumes: Int = recordings.size
    }

    fun recordingFiles(context: Context, taskId: String): List<File> {
        require(taskId.matches(Regex("[A-Za-z0-9_-]{1,100}"))) { "任务标识无效" }
        val app = context.applicationContext
        val task = checkNotNull(SurveyTaskStore.get(app).task(taskId)) { "测试任务不存在" }
        check(task.endedAt != null && !TaskDiagnosticArchive.isWriting(taskId) &&
            SignalCsvCapture.runningTaskId() != taskId) { "任务数据仍在收尾" }
        TaskDatasetPackage.requireRawStopped(app, taskId)
        val root = File(app.noBackupFilesDir, "qmdl")
        val legacy = Regex("${Regex.escape(sanitizeTaskId(taskId))}(?:-[0-9]+)?\\.(?:qmdl|dlf|csv)")
        val sessions = File(root, "sessions").listFiles().orEmpty().filter { session ->
            session.isDirectory && runCatching {
                JSONObject(File(session, "session.json").readText()).optString("task_id") == taskId
            }.getOrDefault(false)
        }
        return (root.listFiles().orEmpty().filter { it.isFile && legacy.matches(it.name) } +
            sessions.flatMap { session -> session.listFiles().orEmpty().filter {
                it.isFile && it.name.matches(Regex("part-[0-9]{6,10}\\.(?:qmdl|dlf)"))
            } }).filter {
                check(it.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "录制文件路径无效" }
                it.length() > 0
            }.sortedBy(File::getAbsolutePath)
    }

    /** Re-resolve ownership after the document picker returns; never export an arbitrary UI path. */
    fun recordingFile(context: Context, taskId: String, path: String): File {
        val raw = recordingFiles(context, taskId)
        val directory = TaskDiagnosticArchive.directory(context, taskId)
        val structured = directory.listFiles().orEmpty().filter {
            it.isFile && it.name.matches(Regex("diagnostics-[a-f0-9-]+\\.jsonl")) && it.length() > 0 &&
                it.canonicalFile.parentFile == directory.canonicalFile
        }
        return (raw + structured).firstOrNull { it.absolutePath == path }
            ?: error("未找到有效录制文件，录制可能未收到数据或文件已删除")
    }

    fun list(context: Context): List<Summary> {
        val app = context.applicationContext
        val tasks = SurveyTaskStore.get(app)
        val rawRoot = File(app.noBackupFilesDir, "qmdl")
        val sessions = File(rawRoot, "sessions").listFiles().orEmpty().filter { it.isDirectory }
            .groupBy { session -> runCatching { JSONObject(File(session, "session.json").readText()).optString("task_id") }.getOrNull() }
        val legacy = rawRoot.listFiles().orEmpty().filter { it.isFile }
        return tasks.recentTasks().filter { it.endedAt != null }.map { task ->
            val archive = TaskDiagnosticArchive.directory(app, task.id)
            val safe = Regex.escape(sanitizeTaskId(task.id))
            val pattern = Regex("$safe(?:-[0-9]+)?\\.(?:qmdl|dlf|csv)(?:\\.(?:gpx|cqt\\.json|cqt\\.jsonl|cqt-plan))?")
            val files = archive.walkTopDown().filter { it.isFile }.toList() +
                sessions[task.id].orEmpty().flatMap { it.walkTopDown().filter(File::isFile).toList() } +
                legacy.filter { pattern.matches(it.name) }
            val rows = files.filter { it.name.startsWith("archive-") && it.extension == "json" }.sumOf {
                runCatching { JSONObject(it.readText()).optLong("written_rows") }.getOrDefault(0L)
            }
            val distinct = files.distinctBy(File::getAbsolutePath)
            val mode = recallSurveyLocationMode(app, task.id)
            val indoor = if (mode == SurveyLocationMode.CQT || distinct.any { it.name.endsWith(".cqt.jsonl") || it.name.endsWith(".cqt.json") }) {
                readCqtSamples(distinct, task.id)
            } else null
            Summary(task, mode, recallSurveyRecordingFormat(app, task.id), distinct,
                indoor?.size?.toLong() ?: MapPointDbHelper.getInstance(app).countByTask(task.id),
                tasks.eventCount(task.id), rows, indoor)
        }
    }

    fun delete(context: Context, taskId: String) {
        val app = context.applicationContext
        require(taskId.matches(Regex("[A-Za-z0-9_-]{1,100}"))) { "任务标识无效" }
        val tasks = SurveyTaskStore.get(app)
        check(tasks.observationTask()?.id != taskId) { "当前任务正在运行" }
        check(!TaskDiagnosticArchive.isWriting(taskId)) { "任务数据仍在收尾" }
        check(SignalCsvCapture.runningTaskId() != taskId) { "CSV 录制仍在收尾" }
        check(!TestPlanService.state.value.busy || TestPlanService.state.value.taskId != taskId) { "测试数据仍在保存" }
        val task = checkNotNull(tasks.task(taskId)) { "测试任务不存在" }
        check(task.endedAt != null) { "请先结束当前测试" }
        TaskDatasetPackage.requireRawStopped(app, taskId)
        val archive = TaskDiagnosticArchive.directory(app, taskId)
        deleteOwned(app, archive)
        CqtFloorPlanLibrary(File(app.noBackupFilesDir, "qmdl/floor-plans")).saveBlank(taskId)
        deleteRawFiles(app, taskId)
        MapPointDbHelper.getInstance(app).deleteByTask(taskId)
        SpeedTestDbHelper.getInstance(app).deleteByTask(taskId)
        TestPlanStore.get(app).deleteRun(taskId)
        tasks.deleteFinished(taskId)
        for (name in listOf("survey_recording_format", "task_csv_config", "survey_location_mode")) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().remove(taskId).apply()
        }
        app.getSharedPreferences("task-volume-policy", Context.MODE_PRIVATE).edit()
            .remove("$taskId.size").remove("$taskId.minutes").apply()
    }

    private fun deleteRawFiles(context: Context, taskId: String) {
        val root = File(context.noBackupFilesDir, "qmdl")
        val sessions = File(root, "sessions")
        sessions.listFiles().orEmpty().filter { it.isDirectory }.forEach { session ->
            val owner = File(session, "session.json")
            val owned = runCatching {
                owner.isFile && JSONObject(owner.readText()).optString("task_id") == taskId
            }.getOrDefault(false)
            if (owned) deleteOwned(context, session)
        }
        val safe = sanitizeTaskId(taskId)
        val legacy = Regex("${Regex.escape(safe)}(?:-[0-9]+)?\\.(?:qmdl|dlf|csv)(?:\\.(?:gpx|cqt\\.json|cqt\\.jsonl|cqt-plan))?")
        root.listFiles().orEmpty().filter { it.isFile && legacy.matches(it.name) }.forEach { deleteOwned(context, it) }
    }

    private fun deleteOwned(context: Context, file: File) {
        check(file.canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath + File.separator)) { "文件路径无效" }
        if (file.exists()) check(file.deleteRecursively()) { "部分文件无法删除，请稍后重试" }
    }
}
