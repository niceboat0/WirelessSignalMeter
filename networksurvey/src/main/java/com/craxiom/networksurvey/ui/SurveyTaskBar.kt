package com.craxiom.networksurvey.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.db.SurveyTaskStore
import com.craxiom.networksurvey.model.SurveyTask
import com.craxiom.networksurvey.services.TestPlanService
import com.craxiom.networksurvey.db.TestTaskRecovery
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@Composable
internal fun SurveyTaskBar(onTestPlans: () -> Unit = {}) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var store by remember { mutableStateOf<SurveyTaskStore?>(null) }
    var task by remember { mutableStateOf<SurveyTask?>(null) }
    val execution by TestPlanService.state.collectAsStateWithLifecycle()
    LaunchedEffect(context) {
        try {
            val repository = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                TestTaskRecovery.recover(context)
                SurveyTaskStore.get(context)
            }
            store = repository
            repository.active.collect { task = it }
        } catch (_: android.database.SQLException) { task = null }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.weight(1f)) {
                Text(task?.name ?: stringResource(R.string.road_task_idle),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (task == null) "从测试计划开始测试，或直接开始录制"
                    else stringResource(R.string.road_task_running),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onTestPlans) { Text("测试计划") }
            if (execution.busy) OutlinedButton(enabled = execution.phase !in setOf(
                com.craxiom.networksurvey.services.TestExecutionPhase.Stopping,
                com.craxiom.networksurvey.services.TestExecutionPhase.Finalizing),
                onClick = { TestPlanService.stop(context) }) { Text("停止测试") }
            else if (task != null) OutlinedButton(onClick = {
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { store?.finish() }
                }
            }) { Text(stringResource(R.string.road_task_finish)) }
        }
    }
}
