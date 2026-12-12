package com.craxiom.networksurvey.ui.rootdiag

import java.io.File

/**
 * What a test task records while it runs. The user picks one when creating the task.
 * QMDL and DLF are raw DIAG recordings; CSV is the signal-page parameter capture.
 */
internal enum class TaskRecordingFormat(val label: String, val diagFormat: DiagLogFormat?) {
    None("不录制", null),
    Csv("CSV", null),
    Qmdl("QMDL", DiagLogFormat.Qmdl),
    Dlf("DLF", DiagLogFormat.Dlf);

    val records: Boolean get() = this != None

    /**
     * Name stored per task id (survey recording format preference). QMDL and DLF keep the
     * DiagLogFormat names older tasks already used, so their automatic DIAG recording is unchanged.
     */
    val storageName: String? get() = when (this) {
        None -> null
        Csv -> CSV_STORAGE_NAME
        Qmdl -> DiagLogFormat.Qmdl.name
        Dlf -> DiagLogFormat.Dlf.name
    }

    companion object {
        const val CSV_STORAGE_NAME = "Csv"

        /** Root DIAG was reachable in this process (it is running, starting, or ran and was stopped). */
        fun diagAvailable(status: RootDiagStatus?): Boolean =
            status == RootDiagStatus.Running || status == RootDiagStatus.Starting || status == RootDiagStatus.Stopped

        /**
         * Format preselected in the start dialog: the plan's own recording when DIAG
         * can record it, otherwise CSV (no root / no DIAG means QMDL/DLF cannot start).
         */
        fun startDefault(planChoice: TaskRecordingFormat?, diagAvailable: Boolean): TaskRecordingFormat {
            val saved = planChoice?.takeIf { it.records } ?: if (diagAvailable) Qmdl else Csv
            val chosen = if (saved == Dlf) Qmdl else saved
            return if (chosen.diagFormat != null && !diagAvailable) Csv else chosen
        }

        /** Exact stored names only; anything else is not a known recording. */
        fun fromStorage(name: String?): TaskRecordingFormat? = when (name) {
            CSV_STORAGE_NAME -> Csv
            DiagLogFormat.Qmdl.name -> Qmdl
            DiagLogFormat.Dlf.name -> Dlf
            else -> null
        }

        /**
         * Test plans saved before the recording choice had `need_log` plus `recording_format`
         * (QMDL or DLF). A plan that did not record stays off even if a format was left selected.
         */
        fun fromLegacyPlan(needLog: Boolean, recordingFormat: String?): TaskRecordingFormat = when {
            !needLog -> None
            recordingFormat == DiagLogFormat.Dlf.name -> Dlf
            else -> Qmdl
        }

        /** New plans write `recording`; a missing or unknown value falls back to the legacy keys. */
        fun fromPlanJson(recording: String?, needLog: Boolean, recordingFormat: String?): TaskRecordingFormat =
            entries.firstOrNull { it.name == recording } ?: fromLegacyPlan(needLog, recordingFormat)
    }
}

/** Fields and interval of one CSV recording. */
internal data class SignalCsvConfig(
    val fields: List<SignalCsvField> = SignalCsvField.DEFAULTS,
    val intervalMs: Long = SignalCsvFormat.DEFAULT_INTERVAL_MS,
) {
    /** `interval_ms;key,key,...`, kept per task id. */
    fun serialize(): String = "${SignalCsvFormat.clampInterval(intervalMs)};${SignalCsvFormat.serializeFields(fields)}"

    companion object {
        fun parse(value: String?): SignalCsvConfig? {
            if (value.isNullOrBlank()) return null
            val interval = value.substringBefore(';').trim().toLongOrNull() ?: return null
            val fields = value.substringAfter(';', "")
            return SignalCsvConfig(SignalCsvFormat.parseFields(fields), SignalCsvFormat.clampInterval(interval))
        }
    }
}

/**
 * Task CSV files sit beside the raw recordings and follow their committed naming:
 * `<task id>.csv`, then `<task id>-2.csv` if the task resumes after a process restart.
 */
internal object TaskCsvFiles {
    const val EXTENSION = "csv"

    fun next(root: File, taskId: String): File {
        val safe = taskId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "task" }
        var file = File(root, "$safe.$EXTENSION")
        var index = 2
        while (file.exists()) {
            file = File(root, "$safe-$index.$EXTENSION")
            index++
        }
        return file
    }

    fun forTask(root: File, taskId: String): List<File> {
        val safe = Regex.escape(taskId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "task" })
        val name = Regex("$safe(?:-[0-9]+)?\\.$EXTENSION")
        return root.listFiles().orEmpty().filter { it.isFile && name.matches(it.name) }.sortedBy { it.name }
    }
}
