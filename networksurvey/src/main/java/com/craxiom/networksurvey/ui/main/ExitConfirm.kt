package com.craxiom.networksurvey.ui.main

import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * #138: on the home tabs' root, a first back press shows a hint and a second one within
 * [ExitBackPolicy.DOUBLE_PRESS_WINDOW_MS] exits the app directly.
 *
 * Uses the OnBackPressedDispatcher through [BackHandler], so it also works with Android 13+
 * predictive back (targetSdk 37 never calls Activity.onBackPressed). Compose it before the home
 * content: callbacks registered later (sheets, dialogs, sub-pages) keep priority over this one.
 * The second press skips confirmation; cleanup still runs through [AppExitCoordinator].
 */
@Composable
internal fun HomeExitBackHandler(mainNavController: NavHostController, rootDiag: RootDiagViewModel) {
    val context = LocalContext.current
    val entry by mainNavController.currentBackStackEntryAsState()
    val atRoot = ExitBackPolicy.isAtHomeRoot(
        entry?.destination?.route,
        hasPreviousEntry = mainNavController.previousBackStackEntry != null,
    )
    var lastBackAt by remember { mutableStateOf<Long?>(null) }
    var exiting by remember { mutableStateOf(false) }

    BackHandler(enabled = atRoot && !exiting) {
        val now = SystemClock.elapsedRealtime()
        when (ExitBackPolicy.onBack(now, lastBackAt)) {
            ExitBackPolicy.Action.Hint -> {
                lastBackAt = now
                Timber.i("app_exit back_hint")
                Toast.makeText(context, R.string.exit_confirm_press_again, Toast.LENGTH_SHORT).show()
            }
            ExitBackPolicy.Action.Confirm -> {
                lastBackAt = null
                val activity = context.findActivity()
                if (activity == null) {
                    Timber.w("app_exit direct_exit_missing_activity")
                    return@BackHandler
                }
                val host = activity as? AppExitHost
                val tasks = ExitBackPolicy.runningTasks(
                    diagServiceActive = com.craxiom.networksurvey.services.RootDiagCollectorService.state.value !=
                        com.craxiom.networksurvey.services.RootDiagCollectorService.Companion.State.Idle,
                    recordingPhase = rootDiag.qmdl.value.phase,
                    testPlanBusy = com.craxiom.networksurvey.services.TestPlanService.state.value.busy,
                    speedTestBusy = com.craxiom.networksurvey.services.SpeedTestService.state.value.busy,
                    surveyLogging = host?.isSurveyLoggingActive() == true,
                )
                val scope = (activity as? ComponentActivity)?.lifecycleScope
                if (scope == null) {
                    Timber.w("app_exit direct_exit_missing_lifecycle_scope")
                    return@BackHandler
                }
                exiting = true
                Timber.i("app_exit direct_exit tasks=%s", tasks.joinToString(",") { it.trace }.ifEmpty { "none" })
                scope.launch { AppExitCoordinator.exit(activity, rootDiag, host, tasks) }
            }
        }
    }

}
