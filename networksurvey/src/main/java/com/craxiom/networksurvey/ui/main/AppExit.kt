package com.craxiom.networksurvey.ui.main

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.preference.PreferenceManager
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.services.RootDiagCollectorService
import com.craxiom.networksurvey.services.SpeedTestService
import com.craxiom.networksurvey.services.TestPlanService
import com.craxiom.networksurvey.ui.cellular.baidumap.MapTrack
import com.craxiom.networksurvey.ui.rootdiag.QmdlPhase
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Work that keeps running after the UI leaves the screen (#138). Shown in the exit dialog so the
 * user knows what "退出" will stop.
 */
internal enum class RunningTask(@StringRes val label: Int, val trace: String) {
    DiagCollection(R.string.exit_task_diag, "diag"),
    Recording(R.string.exit_task_recording, "recording"),
    TestPlan(R.string.exit_task_test_plan, "test_plan"),
    SpeedTest(R.string.exit_task_speed_test, "speed_test"),
    SurveyLogging(R.string.exit_task_survey_logging, "survey_logging"),
}

/** Implemented by the activity: the parts of exiting that only it can reach. */
interface AppExitHost {
    /** True while the Network Survey service writes any of its file logs. */
    fun isSurveyLoggingActive(): Boolean

    /** Stops the Network Survey service; its onDestroy closes logs and releases its wake lock. */
    fun stopSurveyServiceForExit()
}

/** Pure decisions behind the home-root back handling, kept free of Android for unit tests. */
internal object ExitBackPolicy {
    /** A second back press within this window opens the exit dialog. */
    const val DOUBLE_PRESS_WINDOW_MS = 2_000L

    enum class Action { Hint, Confirm }

    fun onBack(nowElapsedMs: Long, lastBackElapsedMs: Long?): Action {
        val last = lastBackElapsedMs ?: return Action.Hint
        val gap = nowElapsedMs - last
        return if (gap in 0..DOUBLE_PRESS_WINDOW_MS) Action.Confirm else Action.Hint
    }

    /**
     * Back is only intercepted on the home tabs' root (Signal / Tools / Settings) when nothing is
     * left to pop; every sub-page keeps its normal back behaviour.
     */
    fun isAtHomeRoot(currentRoute: String?, hasPreviousEntry: Boolean): Boolean =
        currentRoute == NavDrawerOption.None.name && !hasPreviousEntry

    fun runningTasks(
        diagServiceActive: Boolean,
        recordingPhase: QmdlPhase,
        testPlanBusy: Boolean,
        speedTestBusy: Boolean,
        surveyLogging: Boolean,
    ): List<RunningTask> = buildList {
        if (diagServiceActive) add(RunningTask.DiagCollection)
        if (recordingPhase != QmdlPhase.Idle) add(RunningTask.Recording)
        if (testPlanBusy) add(RunningTask.TestPlan)
        if (speedTestBusy) add(RunningTask.SpeedTest)
        if (surveyLogging) add(RunningTask.SurveyLogging)
    }
}

/** Settings › 常用 › 返回时确认退出 (default on). */
internal object ExitConfirmPref {
    const val KEY = "confirm_exit_on_back"
    const val DEFAULT = true
    private var cached: MutableState<Boolean>? = null

    /** Compose-observable state; created on first read from the stored preference. */
    fun state(context: Context): MutableState<Boolean> = cached ?: mutableStateOf(read(context)).also { cached = it }

    fun isEnabled(context: Context): Boolean = state(context).value

    fun setEnabled(context: Context, enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .edit().putBoolean(KEY, enabled).apply()
        state(context).value = enabled
        Timber.i("app_exit confirm_pref enabled=%s", enabled)
    }

    private fun read(context: Context): Boolean = try {
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext).getBoolean(KEY, DEFAULT)
    } catch (_: ClassCastException) {
        DEFAULT
    }

    internal fun resetCacheForTest() {
        cached = null
    }
}

/**
 * Stops every piece of background work and removes the task (#138). Ordered so that each owner
 * finalises its own files: the test plan and speed test stop first (a plan closes its own
 * recording), then a manual recording, then DIAG collection, and only then are any foreground
 * services that are still alive stopped outright. Each service releases its wake lock in onDestroy.
 */
internal object AppExitCoordinator {
    private const val TRAFFIC_STOP_TIMEOUT_MS = 6_000L
    private const val RECORDING_STOP_TIMEOUT_MS = 5_000L
    private const val COLLECTOR_STOP_TIMEOUT_MS = 3_000L
    private const val POLL_MS = 100L

    /** Set once the user exits; the next activity start resumes the DIAG collection paused here. */
    @Volatile
    private var exitedInProcess = false

    fun consumeExitedInProcess(): Boolean {
        val exited = exitedInProcess
        exitedInProcess = false
        return exited
    }

    suspend fun exit(activity: Activity, rootDiag: RootDiagViewModel, host: AppExitHost?, tasks: List<RunningTask>) {
        val context = activity.applicationContext
        val started = android.os.SystemClock.elapsedRealtime()
        Timber.i("app_exit start tasks=%s", tasks.joinToString(",") { it.trace }.ifEmpty { "none" })

        if (TestPlanService.state.value.busy) TestPlanService.stop(context)
        if (SpeedTestService.state.value.busy) SpeedTestService.stop(context)
        val trafficStopped = awaitTrue(TRAFFIC_STOP_TIMEOUT_MS) {
            !TestPlanService.state.value.busy && !SpeedTestService.state.value.busy
        }

        rootDiag.stopRecordingForAppExit()
        val recordingStopped = awaitTrue(RECORDING_STOP_TIMEOUT_MS) { rootDiag.recordingIdleForAppExit() }

        rootDiag.pauseForAppExit()
        val collectorStopped = awaitTrue(COLLECTOR_STOP_TIMEOUT_MS) { rootDiag.collectorStoppedForAppExit() }

        host?.let { runCatching { it.stopSurveyServiceForExit() }.onFailure { e -> Timber.w(e, "app_exit survey_stop_failed") } }
        forceStop(context, TestPlanService::class.java)
        forceStop(context, SpeedTestService::class.java)
        RootDiagCollectorService.stop(context)
        forceStop(context, RootDiagCollectorService::class.java)

        val mapPointsCleared = runCatching { MapTrack.clearTransient(context) }
            .onFailure { Timber.w(it, "app_exit map_transient_clear_failed") }
            .isSuccess

        Timber.i(
            "app_exit finish traffic_stopped=%s recording_stopped=%s collector_stopped=%s map_transient_cleared=%s elapsed_ms=%d",
            trafficStopped, recordingStopped, collectorStopped, mapPointsCleared,
            android.os.SystemClock.elapsedRealtime() - started,
        )
        exitedInProcess = true
        activity.finishAndRemoveTask()
    }

    private suspend fun awaitTrue(timeoutMs: Long, condition: () -> Boolean): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (!condition()) delay(POLL_MS)
            true
        } == true

    private fun forceStop(context: Context, service: Class<*>) {
        runCatching { context.stopService(Intent(context, service)) }
            .onFailure { Timber.w(it, "app_exit stop_service_failed service=%s", service.simpleName) }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
