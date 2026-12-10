package com.craxiom.networksurvey.db

import android.content.Context
import com.craxiom.networksurvey.ui.rootdiag.SignalCsvConfig

internal const val SURVEY_RECORDING_FORMAT_PREFS = "survey_recording_format"
internal const val TASK_CSV_CONFIG_PREFS = "task_csv_config"

/**
 * The recording chosen for one task: QMDL, DLF or Csv (see TaskRecordingFormat.storageName).
 * Missing means do not start a file automatically.
 */
internal fun rememberSurveyRecordingFormat(context: Context, taskId: String, formatName: String): Boolean {
    val id = taskId.trim()
    val name = formatName.trim()
    if (id.isEmpty() || name.isEmpty()) return false
    return context.applicationContext
        .getSharedPreferences(SURVEY_RECORDING_FORMAT_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(id, name)
        .commit()
}

internal fun recallSurveyRecordingFormat(context: Context, taskId: String): String? =
    context.applicationContext
        .getSharedPreferences(SURVEY_RECORDING_FORMAT_PREFS, Context.MODE_PRIVATE)
        .getString(taskId, null)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

/** Fields and interval of one task's CSV recording, fixed when the task is created. */
internal fun rememberTaskCsvConfig(context: Context, taskId: String, config: SignalCsvConfig): Boolean {
    val id = taskId.trim()
    if (id.isEmpty()) return false
    return context.applicationContext
        .getSharedPreferences(TASK_CSV_CONFIG_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(id, config.serialize())
        .commit()
}

internal fun recallTaskCsvConfig(context: Context, taskId: String): SignalCsvConfig? =
    SignalCsvConfig.parse(
        context.applicationContext
            .getSharedPreferences(TASK_CSV_CONFIG_PREFS, Context.MODE_PRIVATE)
            .getString(taskId, null),
    )
