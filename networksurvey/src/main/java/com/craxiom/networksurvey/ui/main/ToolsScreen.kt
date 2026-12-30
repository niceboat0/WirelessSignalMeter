package com.craxiom.networksurvey.ui.main

import android.app.Application
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craxiom.networksurvey.db.SpeedTestDbHelper
import com.craxiom.networksurvey.model.SpeedTestRecord
import com.craxiom.networksurvey.services.SpeedTestService
import com.craxiom.networksurvey.services.TestPlanService
import com.craxiom.networksurvey.ui.rootdiag.QmdlPhase
import com.craxiom.networksurvey.ui.rootdiag.RootDiagStatus
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModelStore
import com.craxiom.networksurvey.ui.speedtest.formatRate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Assignment
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.theme.LocalUiTokens
import com.craxiom.networksurvey.ui.common.PreferenceDivider
import com.craxiom.networksurvey.ui.common.PreferenceGroup
import com.craxiom.networksurvey.ui.common.PreferenceLink

@Composable
internal fun ToolsScreen(
    bottomPadding: Dp,
    onOpenMap: () -> Unit,
    onOpenTestPlans: () -> Unit,
    onOpenDataManagement: () -> Unit,
    onOpenBandLock: () -> Unit,
    onOpenSpeedTest: () -> Unit,
    onOpenSignaling: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val status = rememberToolStatus()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
            contentPadding = PaddingValues(start = LocalUiTokens.current.screenMargin, end = LocalUiTokens.current.screenMargin,
                top = LocalUiTokens.current.cardSpacing, bottom = bottomPadding),
            verticalArrangement = Arrangement.spacedBy(LocalUiTokens.current.cardSpacing * 2),
        ) {
            item("field-tests") {
                PreferenceGroup(stringResource(R.string.tools_field_tests)) {
                    PreferenceLink(
                        Icons.Rounded.Map, stringResource(R.string.tool_tower_map_title),
                        onClick = onOpenMap,
                    )
                    PreferenceDivider()
                    PreferenceLink(
                        Icons.Rounded.Assignment, stringResource(R.string.tool_test_plans_title),
                        summary = status.testPlan,
                        onClick = onOpenTestPlans,
                    )
                    PreferenceDivider()
                    PreferenceLink(
                        Icons.Rounded.Speed, stringResource(R.string.tool_speed_test_title),
                        summary = status.speedTest,
                        onClick = onOpenSpeedTest,
                    )
                    PreferenceDivider()
                    PreferenceLink(
                        Icons.Rounded.Folder, stringResource(R.string.tool_data_management_title),
                        onClick = onOpenDataManagement,
                    )
                }
            }
            item("diagnostics") {
                PreferenceGroup(stringResource(R.string.tools_diagnostics)) {
                    PreferenceLink(
                        Icons.Rounded.Sensors, stringResource(R.string.tool_signaling_title),
                        summary = status.signaling,
                        iconTint = colors.tertiary,
                        onClick = onOpenSignaling,
                    )
                    PreferenceDivider()
                    PreferenceLink(
                        Icons.Rounded.Lock, stringResource(R.string.tool_band_lock_title),
                        iconTint = colors.tertiary,
                        onClick = onOpenBandLock,
                    )
                }
            }
        }
    }
}

/** One status line per tool entry; null hides the line when the state is idle or unknown. */
private data class ToolStatus(val signaling: String?, val testPlan: String?, val speedTest: String?)

@Composable
private fun rememberToolStatus(): ToolStatus {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val diag = remember(application) { RootDiagViewModelStore.get(application) }
    val signal by diag.signal.collectAsStateWithLifecycle()
    val qmdl by diag.qmdl.collectAsStateWithLifecycle()
    val plan by TestPlanService.state.collectAsStateWithLifecycle()
    val speed by SpeedTestService.state.collectAsStateWithLifecycle()
    var lastSpeed by remember { mutableStateOf<SpeedTestRecord?>(null) }
    LaunchedEffect(speed.revision) {
        lastSpeed = runCatching {
            withContext(Dispatchers.IO) { SpeedTestDbHelper.getInstance(application).getRecent(1).firstOrNull() }
        }.getOrNull()
    }
    val diagRunning = signal.status == RootDiagStatus.Running
    val recording = qmdl.phase == QmdlPhase.Recording
    val signaling = listOfNotNull(
        stringResource(R.string.tool_status_diag_running).takeIf { diagRunning },
        if (recording) stringResource(R.string.tool_status_recording,
            Formatter.formatShortFileSize(context, qmdl.bytes)) else null,
    ).joinToString(" · ").ifBlank { null }
    val testPlan = if (plan.busy) {
        if (plan.total > 0) stringResource(R.string.tool_status_test_running_step, plan.ordinal, plan.total)
        else stringResource(R.string.tool_status_test_running)
    } else null
    val speedTest = when {
        speed.busy -> stringResource(R.string.tool_status_speed_running)
        else -> lastSpeed?.let { record ->
            val bits = maxOf(record.downloadSpeed, record.uploadSpeed)
            if (bits <= 0L || record.time <= 0L) null else stringResource(R.string.tool_status_last_speed,
                formatRate(bits), DateUtils.getRelativeTimeSpanString(record.time, System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString())
        }
    }
    return ToolStatus(signaling, testPlan, speedTest)
}
