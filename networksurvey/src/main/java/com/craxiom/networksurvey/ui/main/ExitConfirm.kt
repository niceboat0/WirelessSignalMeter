package com.craxiom.networksurvey.ui.main

import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.services.RootDiagCollectorService
import com.craxiom.networksurvey.services.SpeedTestService
import com.craxiom.networksurvey.services.TestPlanService
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import com.craxiom.networksurvey.ui.theme.LocalUiTokens
import kotlinx.coroutines.launch
import timber.log.Timber
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * #138: on the home tabs' root, a first back press shows a hint and a second one within
 * [ExitBackPolicy.DOUBLE_PRESS_WINDOW_MS] asks whether to exit or keep running in the background.
 *
 * Uses the OnBackPressedDispatcher through [BackHandler], so it also works with Android 13+
 * predictive back (targetSdk 37 never calls Activity.onBackPressed). Compose it before the home
 * content: callbacks registered later (sheets, dialogs, sub-pages) keep priority over this one.
 * When the setting is off the callback is disabled and the system default applies.
 */
@Composable
internal fun HomeExitBackHandler(mainNavController: NavHostController, rootDiag: RootDiagViewModel) {
    val context = LocalContext.current
    val confirmEnabled by ExitConfirmPref.state(context)
    val entry by mainNavController.currentBackStackEntryAsState()
    val atRoot = ExitBackPolicy.isAtHomeRoot(
        entry?.destination?.route,
        hasPreviousEntry = mainNavController.previousBackStackEntry != null,
    )
    var lastBackAt by remember { mutableStateOf<Long?>(null) }
    var showDialog by remember { mutableStateOf(false) }
    var surveyLogging by remember { mutableStateOf(false) }

    BackHandler(enabled = confirmEnabled && atRoot && !showDialog) {
        val now = SystemClock.elapsedRealtime()
        when (ExitBackPolicy.onBack(now, lastBackAt)) {
            ExitBackPolicy.Action.Hint -> {
                lastBackAt = now
                Timber.i("app_exit back_hint")
                Toast.makeText(context, R.string.exit_confirm_press_again, Toast.LENGTH_SHORT).show()
            }
            ExitBackPolicy.Action.Confirm -> {
                lastBackAt = null
                surveyLogging = (context.findActivity() as? AppExitHost)?.isSurveyLoggingActive() == true
                Timber.i("app_exit dialog_shown")
                showDialog = true
            }
        }
    }

    if (showDialog) {
        val testPlan by TestPlanService.state.collectAsStateWithLifecycle()
        val speedTest by SpeedTestService.state.collectAsStateWithLifecycle()
        val diagService by RootDiagCollectorService.state.collectAsStateWithLifecycle()
        val qmdl by rootDiag.qmdl.collectAsStateWithLifecycle()
        val tasks = ExitBackPolicy.runningTasks(
            diagServiceActive = diagService != RootDiagCollectorService.Companion.State.Idle,
            recordingPhase = qmdl.phase,
            testPlanBusy = testPlan.busy,
            speedTestBusy = speedTest.busy,
            surveyLogging = surveyLogging,
        )
        var exiting by remember { mutableStateOf(false) }
        ExitConfirmDialog(
            tasks = tasks,
            exiting = exiting,
            onExit = {
                val activity = context.findActivity() ?: return@ExitConfirmDialog
                exiting = true
                val scope = (activity as? ComponentActivity)?.lifecycleScope ?: return@ExitConfirmDialog
                scope.launch {
                    AppExitCoordinator.exit(activity, rootDiag, activity as? AppExitHost, tasks)
                }
            },
            onBackground = {
                Timber.i("app_exit move_to_background tasks=%s", tasks.joinToString(",") { it.trace }.ifEmpty { "none" })
                showDialog = false
                context.findActivity()?.moveTaskToBack(true)
            },
            onCancel = {
                Timber.i("app_exit cancelled")
                showDialog = false
            },
        )
    }
}

@Composable
private fun ExitConfirmDialog(
    tasks: List<RunningTask>,
    exiting: Boolean,
    onExit: () -> Unit,
    onBackground: () -> Unit,
    onCancel: () -> Unit,
) {
    val spacing = LocalUiTokens.current.cardContentSpacing
    WindowDialog(
        show = true,
        title = stringResource(R.string.exit_confirm_title),
        onDismissRequest = { if (!exiting) onCancel() },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(spacing)) {
                    Text(
                        stringResource(if (tasks.isEmpty()) R.string.exit_confirm_no_tasks else R.string.exit_confirm_running),
                        letterSpacing = 0.sp,
                    )
                    tasks.forEach { task ->
                        Text(
                            stringResource(R.string.exit_confirm_task_item, stringResource(task.label)),
                            style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = 0.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (exiting) {
                        Text(
                            stringResource(R.string.exit_confirm_stopping),
                            style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = 0.sp),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(
                    stringResource(R.string.exit_confirm_exit),
                    onExit,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    enabled = !exiting,
                )
                TextButton(
                    stringResource(R.string.exit_confirm_background),
                    onBackground,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !exiting,
                )
                TextButton(
                    stringResource(R.string.exit_confirm_cancel),
                    onCancel,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !exiting,
                )
            }
        }
    }
}
