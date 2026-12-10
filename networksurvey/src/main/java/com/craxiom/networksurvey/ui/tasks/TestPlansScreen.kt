package com.craxiom.networksurvey.ui.tasks

import android.content.Intent
import android.text.format.DateFormat
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ListAlt
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craxiom.networksurvey.db.*
import com.craxiom.networksurvey.model.*
import com.craxiom.networksurvey.services.*
import com.craxiom.networksurvey.ui.common.AppDialog
import com.craxiom.networksurvey.ui.main.appbar.TitleBar
import androidx.compose.ui.res.stringResource
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.rootdiag.RootDiagPrefs
import com.craxiom.networksurvey.ui.rootdiag.SignalCsvConfig
import com.craxiom.networksurvey.ui.rootdiag.SignalCsvSettingsDialog
import com.craxiom.networksurvey.ui.rootdiag.TaskRecordingFormat
import com.craxiom.networksurvey.ui.rootdiag.signalCsvSummary
import com.craxiom.networksurvey.ui.speedtest.*
import com.craxiom.networksurvey.ui.theme.LocalInterfaceStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card as MiuixCard
import top.yukonga.miuix.kmp.basic.CardDefaults as MiuixCardDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale
import java.util.UUID

@Composable
internal fun TestPlansScreen(onBack: () -> Unit, onOpenTaskMap: (SurveyLocationMode) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val execution by TestPlanService.state.collectAsStateWithLifecycle()
    var store by remember { mutableStateOf<TestPlanStore?>(null) }
    var plans by remember { mutableStateOf(emptyList<TestPlan>()) }
    var runs by remember { mutableStateOf(emptyList<TestRunSummary>()) }
    var profiles by remember { mutableStateOf(emptyList<SpeedServer>()) }
    var current by remember { mutableStateOf<SpeedServer?>(null) }
    var editing by remember { mutableStateOf<TestPlan?>(null) }
    var starting by remember { mutableStateOf(false) }
    var selectedPlanIds by remember { mutableStateOf(emptySet<String>()) }
    var startName by remember { mutableStateOf("") }
    var startLoops by remember { mutableStateOf("1") }
    var startInterval by remember { mutableStateOf("5") }
    var startRecording by remember { mutableStateOf(TaskRecordingFormat.Qmdl) }
    var startLocation by remember { mutableStateOf(SurveyLocationMode.DT) }
    var startCsv by remember { mutableStateOf(RootDiagPrefs.signalCsvConfig(context)) }
    var startCsvSettings by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<TestPlan?>(null) }
    var selectedRun by remember { mutableStateOf<TestRunSummary?>(null) }
    var results by remember { mutableStateOf(emptyList<TestAttempt>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var showOverlayPermission by rememberSaveable { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }

    LaunchedEffect(context) {
        try {
            val setup = withContext(Dispatchers.IO) {
                TestTaskRecovery.recover(context)
                val speed = SpeedProfiles(context)
                Triple(TestPlanStore.get(context), speed.saved(), speed.current())
            }
            val repository = setup.first
            profiles = setup.second
            current = setup.third
            store = repository
            repository.revision.collect {
                val data = withContext(Dispatchers.IO) { repository.plans() to repository.runs() }
                plans = data.first
                runs = data.second
                loaded = true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loaded = true
            error = "无法读取测试计划，请检查存储空间"
        }
    }
    LaunchedEffect(selectedRun?.taskId, execution.busy) {
        results = emptyList()
        selectedRun?.let { run ->
            try { results = withContext(Dispatchers.IO) { store?.attempts(run.taskId).orEmpty() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "无法读取测试结果" }
        }
    }

    val colors = MaterialTheme.colorScheme
    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = { TitleBar("测试任务", compact = true, onBackClick = onBack) },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (execution.phase != TestExecutionPhase.Idle) item("execution") {
                PlanCard {
                    Text(execution.planName, style = MaterialTheme.typography.titleMedium)
                    Text(if (execution.busy) execution.phase.label else
                        execution.recordingOutcome?.label ?: execution.outcome?.label.orEmpty())
                    if (execution.total > 0) Text("${execution.ordinal} / ${execution.total} · ${execution.stepTitle}",
                        color = colors.onSurfaceVariant)
                    if (execution.phase == TestExecutionPhase.Waiting) Text("${execution.waitSeconds} 秒")
                    execution.sample?.let { Text(rate(it.bitsPerSecond), style = MaterialTheme.typography.titleLarge,
                        color = colors.primary) }
                    if (execution.busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        FilledTonalButton(
                            onClick = { TestPlanService.stop(context) },
                            enabled = execution.phase !in setOf(TestExecutionPhase.Stopping, TestExecutionPhase.Finalizing),
                        ) { Icon(Icons.Rounded.Stop, null); Spacer(Modifier.width(6.dp)); Text("停止测试") }
                    }
                    if (execution.detail.isNotBlank()) Text(execution.detail, color = colors.error)
                }
            }
            item("start") {
                PlanCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("开始测试", style = MaterialTheme.typography.titleMedium)
                        }
                        Button(enabled = loaded && !execution.busy, onClick = {
                            selectedPlanIds = plans.take(1).map { it.id }.toSet()
                            val first = plans.firstOrNull()
                            startName = first?.name ?: "采集 ${DateFormat.format("MM-dd HH:mm:ss", System.currentTimeMillis())}"
                            startLoops = first?.loops?.toString() ?: "1"
                            startInterval = first?.steps?.firstOrNull()?.intervalSeconds?.toString() ?: "5"
                            startRecording = first?.recording?.takeIf { it.records } ?: TaskRecordingFormat.Qmdl
                            startLocation = first?.locationMode ?: SurveyLocationMode.DT
                            startCsv = first?.let { SignalCsvConfig(it.csvFields, it.csvIntervalMs) }
                                ?: RootDiagPrefs.signalCsvConfig(context)
                            starting = true
                        }) {
                            Icon(Icons.Rounded.PlayArrow, null)
                            Spacer(Modifier.width(6.dp))
                            Text("开始测试")
                        }
                    }
                }
            }
            item("new") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("已保存计划", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    FilledTonalButton(enabled = loaded && store != null, onClick = {
                        editing = TestPlan(steps = current?.let {
                            listOf(TestStep(server = it, upload = it.uploadMode && it.protocol != SpeedProtocol.HTTP))
                        }.orEmpty())
                    }) { Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(4.dp)); Text("新建") }
                }
            }
            items(plans, key = { "plan:${it.id}" }) { plan ->
                PlanCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(plan.name, style = MaterialTheme.typography.titleMedium)
                            Text("${plan.steps.count { it.enabled }} 项 · ${plan.steps.filter { it.enabled }.sumOf { it.repeats }} 次",
                                color = colors.onSurfaceVariant)
                        }
                        IconButton(onClick = { editing = plan }) { Icon(Icons.Rounded.Edit, "编辑计划") }
                        IconButton(onClick = { deleting = plan }) { Icon(Icons.Rounded.DeleteOutline, "删除计划") }
                    }
                }
            }
            if (loaded && plans.isEmpty()) item("empty") { Text("暂无测试计划", color = colors.onSurfaceVariant) }
            if (!loaded) item("loading") { CircularProgressIndicator() }
            if (runs.isNotEmpty()) item("history") { Text("执行记录", style = MaterialTheme.typography.titleMedium) }
            items(runs, key = { "run:${it.taskId}" }) { run ->
                PlanCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(run.name, style = MaterialTheme.typography.titleMedium)
                            Text("${DateFormat.format("MM-dd HH:mm", run.startedAt)} · ${run.recordingOutcome?.label ?: run.outcome.label}",
                                color = colors.onSurfaceVariant)
                        }
                        IconButton(onClick = { selectedRun = run }) { Icon(Icons.AutoMirrored.Rounded.ListAlt, "查看结果") }
                    }
                    if (run.detail.isNotBlank()) Text(run.detail, color = colors.onSurfaceVariant)
                }
            }
        }
    }

    editing?.let { initial -> PlanEditor(initial, profiles, onDismiss = { editing = null }, onSave = {
        withContext(Dispatchers.IO) { requireNotNull(store).save(it) }
        editing = null
    }) }
    if (starting) AppDialog(true, "开始测试", { starting = false }, "确定", {
        if (!Settings.canDrawOverlays(context)) {
            showOverlayPermission = true
        } else {
            try {
                val selected = plans.filter { it.id in selectedPlanIds }
                check(!TaskReplayController.state.value.active) { "请先退出数据回放" }
                val loops = startLoops.toIntOrNull() ?: 0
                val interval = startInterval.toIntOrNull() ?: -1
                require(loops in 1..20 && interval in 0..120) { "循环次数为 1–20，业务间隔为 0–120 秒" }
                val steps = selected.flatMap { plan ->
                    plan.steps.filter { it.enabled }.map { step ->
                        step.copy(id = UUID.randomUUID().toString(), intervalSeconds = interval)
                    }
                }
                val base = selected.firstOrNull() ?: TestPlan()
                val combined = TestPlan(
                    name = startName.trim().take(80),
                    steps = steps,
                    loops = loops,
                    stopOnFailure = false,
                    recording = startRecording,
                    csvFields = startCsv.fields,
                    csvIntervalMs = startCsv.intervalMs,
                    locationMode = startLocation,
                    volumeMiB = base.volumeMiB,
                    volumeMinutes = 0,
                    recordingOnly = selected.isEmpty(),
                    keepRecordingUntilStopped = true,
                )
                combined.validate()
                if (!TestPlanService.start(context, combined)) error = "已有测试正在运行，或测试服务启动失败"
                else {
                    RootDiagPrefs.setOverlayWanted(context, true)
                    RootDiagCollectorService.refreshOverlay(context)
                    starting = false
                    onOpenTaskMap(startLocation)
                }
            } catch (failure: IllegalArgumentException) { error = failure.message }
            catch (failure: IllegalStateException) { error = failure.message }
        }
    }, dismissText = "取消", confirmEnabled = !execution.busy, scrollContent = false) {
        LazyColumn(
            Modifier.heightIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("选择测试计划（可多选）", style = MaterialTheme.typography.titleSmall)
                FilterChip(selectedPlanIds.isEmpty(), { selectedPlanIds = emptySet() }, label = { Text("仅录制数据") })
            }
            items(plans, key = { "start:${it.id}" }) { plan ->
                FilterChip(
                    selected = plan.id in selectedPlanIds,
                    onClick = {
                        selectedPlanIds = if (plan.id in selectedPlanIds) {
                            selectedPlanIds - plan.id
                        } else {
                            selectedPlanIds + plan.id
                        }
                    },
                    label = {
                        Column {
                            Text(plan.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${plan.steps.count { it.enabled }} 项 · ${plan.attempts} 次",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    leadingIcon = if (plan.id in selectedPlanIds) {
                        { Icon(Icons.Rounded.Check, null) }
                    } else null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                OutlinedTextField(startName, { startName = it.take(80) },
                    label = { Text("数据名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(startLoops, { startLoops = it.filter(Char::isDigit).take(2) },
                        label = { Text("循环次数") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(startInterval, { startInterval = it.filter(Char::isDigit).take(3) },
                        label = { Text("业务间隔（秒）") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true, modifier = Modifier.weight(1f))
                }
            }
            item {
                Text("数据格式", style = MaterialTheme.typography.titleSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TaskRecordingFormat.entries.filter { it.records }.forEach { format ->
                        FilterChip(format == startRecording, { startRecording = format },
                            label = { Text(format.label) })
                    }
                }
                if (startRecording == TaskRecordingFormat.Csv) TextButton(onClick = { startCsvSettings = true }) {
                    Icon(Icons.Rounded.Tune, null); Text("CSV 参数")
                }
            }
            item {
                Text("定位模式", style = MaterialTheme.typography.titleSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SurveyLocationMode.entries.forEach { mode ->
                        FilterChip(mode == startLocation, { startLocation = mode },
                            label = { Text(mode.label) })
                    }
                }
            }
        }
    }
    SignalCsvSettingsDialog(startCsvSettings, startCsv, { startCsvSettings = false }) { chosen ->
        startCsv = chosen
        RootDiagPrefs.setSignalCsvConfig(context, chosen)
        startCsvSettings = false
    }
    AppDialog(
        show = showOverlayPermission,
        onDismissRequest = { showOverlayPermission = false },
        title = "需要悬浮窗权限",
        confirmText = "打开设置",
        dismissText = "取消",
        onConfirm = {
            showOverlayPermission = false
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        },
    ) {
        Text("开始测试会自动显示采集悬浮窗。请先允许“显示在其他应用上层”，返回后再次点击开始测试。")
    }
    deleting?.let { plan -> AppDialog(true, "删除 ${plan.name}？", { deleting = null }, "删除", {
        scope.launch {
            try { withContext(Dispatchers.IO) { store?.delete(plan.id) }; deleting = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "无法删除测试计划" }
        }
    }, dismissText = "取消") { } }
    selectedRun?.let { run -> AppDialog(true, run.name, { selectedRun = null }, "关闭", { selectedRun = null },
        scrollContent = false) {
        LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (results.isEmpty()) item("empty") { Text(run.detail.ifBlank { "没有测试项目结果" }) }
            items(results, key = { it.ordinal }) { attempt ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${attempt.ordinal}. ${attempt.title} · ${attempt.outcome.label}")
                    Text("第 ${attempt.loop} 组 · 第 ${attempt.repeat} 次 · ${if (attempt.upload) "上传" else "下载"}",
                        color = colors.onSurfaceVariant)
                    attempt.result?.let { Text("${rate(it.average)} · ${traffic(it.bytes)} · ${"%.1f".format(it.seconds)} s") }
                    if (attempt.detail.isNotBlank()) Text(attempt.detail, color = colors.error)
                }
            }
        }
    } }
    AppDialog(error != null, "测试任务", { error = null }, "确定", { error = null }) { Text(error.orEmpty()) }
}

@Composable
private fun PlanCard(content: @Composable ColumnScope.() -> Unit) {
    val style = LocalInterfaceStyle.current
    MiuixCard(Modifier.fillMaxWidth(), cornerRadius = style.cardRadius,
        colors = MiuixCardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface)) {
        Column(Modifier.padding(style.cardPadding), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun PlanEditor(initial: TestPlan, profiles: List<SpeedServer>, onDismiss: () -> Unit,
                       onSave: suspend (TestPlan) -> Unit) {
    val scope = rememberCoroutineScope()
    var plan by remember(initial.id) {
        mutableStateOf(initial.snapshot().let {
            if (it.recording == TaskRecordingFormat.None) it.copy(recording = TaskRecordingFormat.Qmdl) else it
        })
    }
    var step by remember { mutableStateOf<TestStep?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AppDialog(step == null, "测试计划", { if (!busy) onDismiss() }, "保存", {
        val next = plan.copy(name = plan.name.trim())
        try { next.validate() } catch (failure: IllegalArgumentException) { error = failure.message; return@AppDialog }
        busy = true
        scope.launch {
            try { onSave(next) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "无法保存测试计划" }
            finally { busy = false }
        }
    }, dismissText = "取消", onDismissAction = { if (!busy) onDismiss() }, confirmEnabled = !busy) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(plan.name, { plan = plan.copy(name = it.take(80)) }, label = { Text("计划名称") }, singleLine = true,
                enabled = !busy, modifier = Modifier.fillMaxWidth())
            plan.steps.forEachIndexed { index, item ->
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${index + 1}. ${item.title}", Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Switch(item.enabled, { checked -> plan = plan.copy(steps = plan.steps.map {
                            if (it.id == item.id) it.copy(enabled = checked) else it
                        }) }, enabled = !busy)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${item.seconds}s × ${item.repeats}", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        IconButton(onClick = { plan = plan.move(index, -1) }, enabled = !busy && index > 0) {
                            Icon(Icons.Rounded.ArrowUpward, "上移")
                        }
                        IconButton(onClick = { plan = plan.move(index, 1) }, enabled = !busy && index < plan.steps.lastIndex) {
                            Icon(Icons.Rounded.ArrowDownward, "下移")
                        }
                        IconButton(onClick = { step = item }, enabled = !busy) { Icon(Icons.Rounded.Edit, "编辑项目") }
                        IconButton(onClick = { plan = plan.copy(steps = plan.steps.filterNot { it.id == item.id }) }, enabled = !busy) {
                            Icon(Icons.Rounded.DeleteOutline, "删除项目")
                        }
                    }
                    HorizontalDivider()
                }
            }
            TextButton(onClick = { step = TestStep() }, enabled = !busy && plan.steps.size < 20) {
                Icon(Icons.Rounded.Add, null); Text("添加测试项目")
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    step?.let { draft -> StepEditor(draft, profiles, { step = null }) { updated ->
        plan = plan.copy(steps = if (plan.steps.any { it.id == updated.id }) plan.steps.map {
            if (it.id == updated.id) updated else it
        } else plan.steps + updated)
        step = null
        error = null
    } }
}

@Composable
private fun StepEditor(initial: TestStep, profiles: List<SpeedServer>, onDismiss: () -> Unit, onSave: (TestStep) -> Unit) {
    var step by remember(initial.id) { mutableStateOf(initial) }
    var seconds by remember(initial.id) { mutableStateOf(initial.seconds.toString()) }
    var streams by remember(initial.id) { mutableStateOf(initial.streams.toString()) }
    var repeats by remember(initial.id) { mutableStateOf(initial.repeats.toString()) }
    var interval by remember(initial.id) { mutableStateOf(initial.intervalSeconds.toString()) }
    var uploadSize by remember(initial.id) { mutableStateOf(initial.uploadMegabytes.toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    var chooseServer by remember { mutableStateOf(false) }
    val server = step.server
    AppDialog(!chooseServer, "测试项目", onDismiss, "确定", {
        val value = step.copy(seconds = seconds.toIntOrNull() ?: 0, streams = streams.toIntOrNull() ?: 0,
            repeats = repeats.toIntOrNull() ?: 0, intervalSeconds = interval.toIntOrNull() ?: -1,
            uploadMegabytes = uploadSize.toIntOrNull() ?: 0)
        try { value.validate(); onSave(value) } catch (failure: IllegalArgumentException) { error = failure.message }
    }, dismissText = "取消") {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(step.name, { step = step.copy(name = it.take(80)) }, label = { Text("名称") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            if (profiles.isNotEmpty()) TextButton(onClick = { chooseServer = true }) { Text("已保存测速配置") }
            ChoiceRow(SpeedProtocol.entries.map { it.label }, server.protocol.ordinal) { index ->
                val protocol = SpeedProtocol.entries[index]
                step = step.copy(server = server.copy(protocol = protocol), upload = step.upload && protocol != SpeedProtocol.HTTP)
            }
            if (server.protocol != SpeedProtocol.HTTP) ChoiceRow(listOf("下载", "上传"), if (step.upload) 1 else 0) {
                step = step.copy(upload = it == 1)
            }
            OutlinedTextField(server.address, { step = step.copy(server = server.copy(address = it.trim())) },
                label = { Text(if (server.protocol == SpeedProtocol.HTTP) "测速文件链接" else "服务器地址") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            if (server.protocol != SpeedProtocol.HTTP) {
                OutlinedTextField(if (step.upload) server.uploadPath else server.downloadPath, {
                    step = step.copy(server = if (step.upload) server.copy(uploadPath = it) else server.copy(downloadPath = it))
                }, label = { Text(if (step.upload) "上传目录" else "下载文件路径") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(server.user, { step = step.copy(server = server.copy(user = it)) },
                    label = { Text("用户名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(server.password, { step = step.copy(server = server.copy(password = it)) },
                    label = { Text("密码") }, visualTransformation = PasswordVisualTransformation(), singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                if (server.protocol == SpeedProtocol.FTP) ToggleRow("被动模式", server.passive) {
                    step = step.copy(server = server.copy(passive = it))
                }
            }
            ChoiceRow(IpFamily.entries.map { it.label }, server.ipFamily.ordinal) {
                step = step.copy(server = server.copy(ipFamily = IpFamily.entries[it]))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberField(seconds, { seconds = it }, "时长 3–300s", modifier = Modifier.weight(1f))
                NumberField(streams, { streams = it }, "连接 1–8", modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberField(repeats, { repeats = it }, "重复 1–20", modifier = Modifier.weight(1f))
                NumberField(interval, { interval = it }, "间隔 0–120s", modifier = Modifier.weight(1f))
            }
            if (step.upload) NumberField(uploadSize, { uploadSize = it }, "上传分段大小 1–500MB")
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    AppDialog(chooseServer, "测速配置", { chooseServer = false }, "取消", { chooseServer = false }, scrollContent = false) {
        LazyColumn(Modifier.heightIn(max = 400.dp)) {
            items(profiles.indices.toList(), key = { it }) { index ->
                val profile = profiles[index]
                TextButton(onClick = {
                    step = step.copy(server = profile.copy(), upload = profile.uploadMode && profile.protocol != SpeedProtocol.HTTP)
                    chooseServer = false
                }) { Text(profile.name.ifBlank { "${profile.protocol.label} · ${profile.address}" },
                    maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
}

@Composable
private fun NumberField(value: String, change: (String) -> Unit, label: String, enabled: Boolean = true,
                        modifier: Modifier = Modifier.fillMaxWidth()) {
    OutlinedTextField(value, { if (it.length <= 5 && it.all(Char::isDigit)) change(it) },
        label = { Text(label) }, singleLine = true, enabled = enabled, modifier = modifier,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, change, enabled = enabled)
    }
}

/** CSV / QMDL / DLF; CSV shows its fields and interval with a settings button. */
@Composable
private fun RecordingChoice(plan: TestPlan, enabled: Boolean, change: (TestPlan) -> Unit) {
    val context = LocalContext.current.applicationContext
    var csvSettings by remember { mutableStateOf(false) }
    val config = SignalCsvConfig(plan.csvFields, plan.csvIntervalMs)
    val formats = listOf(TaskRecordingFormat.Qmdl, TaskRecordingFormat.Dlf, TaskRecordingFormat.Csv)
    val selected = formats.indexOf(plan.recording).coerceAtLeast(0)
    Text("录制格式")
    ChoiceRow(formats.map { it.label }, selected, enabled, showIcon = false) {
        change(plan.copy(recording = formats[it]))
    }
    if (plan.recording == TaskRecordingFormat.Csv) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(signalCsvSummary(config), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(enabled = enabled, onClick = { csvSettings = true }) { Text(stringResource(R.string.signal_csv_settings)) }
        }
    }
    SignalCsvSettingsDialog(csvSettings, config, { csvSettings = false }) { chosen ->
        csvSettings = false
        RootDiagPrefs.setSignalCsvConfig(context, chosen)
        change(plan.copy(csvFields = chosen.fields, csvIntervalMs = chosen.intervalMs))
    }
}

@Composable
private fun ChoiceRow(labels: List<String>, selected: Int, enabled: Boolean = true, showIcon: Boolean = true,
                      change: (Int) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        labels.forEachIndexed { index, label -> SegmentedButton(index == selected, { change(index) },
            shape = SegmentedButtonDefaults.itemShape(index, labels.size), enabled = enabled,
            icon = { if (showIcon) SegmentedButtonDefaults.Icon(index == selected) }) { Text(label, maxLines = 1) } }
    }
}

private fun TestPlan.move(index: Int, offset: Int): TestPlan {
    val next = steps.toMutableList()
    val target = index + offset
    if (index !in next.indices || target !in next.indices) return this
    next.add(target, next.removeAt(index))
    return copy(steps = next)
}

private fun rate(bits: Long) = String.format(Locale.getDefault(), "%.1f Mbps", bits / 1_000_000.0)
private fun traffic(bytes: Long) = String.format(Locale.getDefault(), "%.1f MB", bytes / 1_000_000.0)
