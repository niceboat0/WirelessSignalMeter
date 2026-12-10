package com.craxiom.networksurvey.db

import android.content.Context
import android.content.Intent
import com.craxiom.networksurvey.services.NetworkSurveyService
import com.craxiom.networksurvey.model.CellularRecordWrapper
import com.craxiom.networksurvey.model.NetworkTechnologyInfo
import com.craxiom.networksurvey.ui.rootdiag.CqtFloorPlanLibrary
import com.craxiom.networksurvey.ui.rootdiag.RecordingLocationCoordinator
import com.craxiom.networksurvey.ui.rootdiag.RecordingLocationFeed
import com.craxiom.networksurvey.ui.rootdiag.RecordingLocationSidecar
import com.craxiom.networksurvey.ui.rootdiag.RecordedFix
import java.io.File
import java.util.UUID

/** Task ownership is independent of collector availability and raw recording preferences. */
internal object TaskLocationCapture {
    private var coordinator: RecordingLocationCoordinator? = null
    private var activeId: String? = null
    private var appContext: Context? = null
    private var serviceRequested = false

    @Synchronized fun start(context: Context, taskId: String) {
        if (activeId == taskId) return
        activeId?.let(::finish)
        val app = context.applicationContext
        appContext = app
        val directory = File(TaskDiagnosticArchive.directory(app, taskId), "location/${UUID.randomUUID()}")
        coordinator = RecordingLocationCoordinator(
            RecordingLocationSidecar(directory), RecordingLocationFeed(app),
            { recallSurveyLocationMode(app, it) }, { SurveyTaskStore.CLOCK_ID },
            CqtFloorPlanLibrary(File(app.noBackupFilesDir, "qmdl/floor-plans")),
        ).also { it.onTaskStarted(taskId, directory) }
        activeId = taskId
        if (app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            runCatching { androidx.core.content.ContextCompat.startForegroundService(app,
                Intent(app, NetworkSurveyService::class.java).setAction(NetworkSurveyService.ACTION_TASK_CAPTURE_START)
                    .putExtra("task_id", taskId)) }
                .onSuccess { serviceRequested = true }
                .onFailure { timber.log.Timber.w(it, "Could not maintain task Android measurements") }
        }
    }

    @Synchronized fun finish(taskId: String) {
        if (activeId != taskId) return
        try { coordinator?.onTaskFinished(taskId) }
        finally {
            if (serviceRequested) runCatching { appContext?.startService(Intent(appContext, NetworkSurveyService::class.java)
                .setAction(NetworkSurveyService.ACTION_TASK_CAPTURE_STOP).putExtra("task_id", taskId)) }
                .onFailure { timber.log.Timber.w(it, "Could not release task Android measurements") }
            coordinator = null; activeId = null; appContext = null; serviceRequested = false
        }
    }

    /** The newest fix of [taskId]'s location feed (or a qualified cached one); null for any other task. */
    @Synchronized fun latestFix(taskId: String): RecordedFix? =
        if (taskId == activeId) coordinator?.latestFix(taskId) else null

    @JvmStatic @Synchronized fun recordCellularBatch(taskId: String?, records: List<CellularRecordWrapper>, subscriptionId: Int) {
        if (taskId != null && taskId == activeId)
            coordinator?.recordCellularBatch(taskId, records, subscriptionId)
    }

    @JvmStatic @Synchronized fun recordNetworkType(taskId: String?, state: NetworkTechnologyInfo, subscriptionId: Int) {
        if (taskId != null && taskId == activeId)
            coordinator?.recordNetworkType(taskId, state, subscriptionId)
    }
}
