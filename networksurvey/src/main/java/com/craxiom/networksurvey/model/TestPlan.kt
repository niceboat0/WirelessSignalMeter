package com.craxiom.networksurvey.model

import com.craxiom.networksurvey.ui.rootdiag.SignalCsvField
import com.craxiom.networksurvey.ui.rootdiag.SignalCsvFormat
import com.craxiom.networksurvey.ui.rootdiag.TaskRecordingFormat
import com.craxiom.networksurvey.ui.speedtest.MAX_SPEED_SECONDS
import com.craxiom.networksurvey.ui.speedtest.MAX_SPEED_STREAMS
import com.craxiom.networksurvey.ui.speedtest.MIN_SPEED_SECONDS
import com.craxiom.networksurvey.ui.speedtest.SpeedProtocol
import com.craxiom.networksurvey.ui.speedtest.SpeedResult
import com.craxiom.networksurvey.ui.speedtest.SpeedServer
import java.util.UUID

internal data class TestStep(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val enabled: Boolean = true,
    val server: SpeedServer = SpeedServer(SpeedProtocol.HTTP),
    val upload: Boolean = false,
    val seconds: Int = 10,
    val streams: Int = 4,
    val uploadMegabytes: Int = 10,
    val repeats: Int = 1,
    val intervalSeconds: Int = 5,
) {
    val title: String get() = name.ifBlank { if (upload) "上传测速" else "下载测速" }

    fun validate() {
        require(id.isNotBlank() && name.length <= 80) { "测试项目名称无效" }
        require(seconds in MIN_SPEED_SECONDS..MAX_SPEED_SECONDS && streams in 1..MAX_SPEED_STREAMS &&
            uploadMegabytes in 1..500 && repeats in 1..20 && intervalSeconds in 0..120) { "请检查测试项目参数" }
        require(!upload || server.protocol != SpeedProtocol.HTTP) { "上传测速请选择 WebDAV 或 FTP" }
        server.endpoint(upload)
    }
}

internal data class TestPlan(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "测试计划",
    val steps: List<TestStep> = emptyList(),
    val loops: Int = 1,
    val stopOnFailure: Boolean = false,
    val recording: TaskRecordingFormat = TaskRecordingFormat.None,
    val csvFields: List<SignalCsvField> = SignalCsvField.DEFAULTS,
    val csvIntervalMs: Long = SignalCsvFormat.DEFAULT_INTERVAL_MS,
    val locationMode: SurveyLocationMode = SurveyLocationMode.DT,
    val volumeMiB: Int = 128,
    val volumeMinutes: Int = 0,
    val recordingOnly: Boolean = false,
    val keepRecordingUntilStopped: Boolean = false,
) {
    val attempts: Int get() = steps.filter { it.enabled }.sumOf { it.repeats } * loops

    /** The task records something (CSV, QMDL or DLF). */
    val needLog: Boolean get() = recording.records

    fun validate() {
        require(id.isNotBlank() && name.isNotBlank() && name.length <= 80) { "请输入计划名称" }
        require(loops in 1..20 && steps.size <= 20 && (recordingOnly || steps.isNotEmpty()) &&
            steps.map { it.id }.distinct().size == steps.size) {
            "计划最多包含 20 个项目、循环 20 次"
        }
        val enabled = steps.filter { it.enabled }
        require(recordingOnly || enabled.isNotEmpty()) { "请启用至少一个测试项目" }
        require(!recordingOnly || recording.records) { "请选择录制格式" }
        enabled.forEach { it.validate() }
        require(attempts <= 400) { "计划最多执行 400 次测试" }
        // volumeMiB / volumeMinutes are legacy fields kept only so old plans load;
        // recordings are unlimited and these values no longer constrain a plan.
        require(recording != TaskRecordingFormat.Csv || (csvFields.isNotEmpty() &&
            csvIntervalMs in SignalCsvFormat.MIN_INTERVAL_MS..SignalCsvFormat.MAX_INTERVAL_MS)) { "请检查 CSV 字段和采集频率" }
        val seconds = enabled.sumOf { (it.seconds + it.intervalSeconds).toLong() * it.repeats } * loops
        require(seconds <= 4 * 60 * 60) { "计划测试时长不能超过 4 小时" }
    }

    fun snapshot(): TestPlan = copy(steps = steps.map { it.copy(server = it.server.copy()) }, csvFields = csvFields.toList())
}

internal enum class TestRunOutcome(val label: String) {
    Running("进行中"), Completed("已完成"), Failed("失败"), Cancelled("已停止"), Interrupted("意外中断"),
}

internal enum class TestRecordingOutcome(val label: String) {
    Completed("完成录制"), Failed("录制保存失败"), Interrupted("录制中断"),
}

internal data class TestAttempt(
    val taskId: String,
    val stepId: String,
    val title: String,
    val ordinal: Int,
    val loop: Int,
    val repeat: Int,
    val startedAt: Long,
    val endedAt: Long,
    val outcome: TestRunOutcome,
    val result: SpeedResult? = null,
    val detail: String = "",
    val upload: Boolean = false,
)

internal data class TestRunSummary(
    val taskId: String,
    val name: String,
    val startedAt: Long,
    val endedAt: Long?,
    val outcome: TestRunOutcome,
    val detail: String,
    val recordingOutcome: TestRecordingOutcome? = null,
)
