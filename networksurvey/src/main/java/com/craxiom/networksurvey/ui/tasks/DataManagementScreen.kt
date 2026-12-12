package com.craxiom.networksurvey.ui.tasks

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.db.MapPointDbHelper
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.craxiom.networksurvey.services.TaskDatasetStore
import com.craxiom.networksurvey.services.TaskReplayController
import com.craxiom.networksurvey.services.TaskRecordingExport
import com.craxiom.networksurvey.services.CuTaskExport
import com.craxiom.networksurvey.ui.common.AppDialog
import com.craxiom.networksurvey.ui.main.appbar.TitleBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.text.DateFormat
import java.util.Date

@Composable
internal fun DataManagementScreen(
    onBack: () -> Unit,
    onOpenReplay: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<TaskDatasetStore.Summary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var operation by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var details by remember { mutableStateOf<TaskDatasetStore.Summary?>(null) }
    var deleteRow by remember { mutableStateOf<TaskDatasetStore.Summary?>(null) }
    var recordingTask by remember { mutableStateOf<TaskDatasetStore.Summary?>(null) }
    var exportRecordingTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var exportRecordingPath by rememberSaveable { mutableStateOf<String?>(null) }
    var exportCuTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var exportCuSim by rememberSaveable { mutableStateOf(0) }
    var cuSelection by remember { mutableStateOf<Pair<TaskDatasetStore.Summary, List<CuTaskExport.Source>>?>(null) }

    LaunchedEffect(context, refresh) {
        loading = true
        try { rows = withContext(Dispatchers.IO) { TaskDatasetStore.list(context) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "无法读取数据列表" }
        finally { loading = false }
    }

    fun openReplay(taskId: String) {
        if (operation) return
        operation = true
        scope.launch {
            try { TaskReplayController.openTask(context, taskId); onOpenReplay() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "无法打开录制数据" }
            finally { operation = false }
        }
    }

    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !operation) {
            operation = true
            scope.launch {
                try { TaskReplayController.openFile(context, uri); onOpenReplay() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure.message ?: "无法读取数据文件" }
                finally { operation = false }
            }
        }
    }
    val saveRecording = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val taskId = exportRecordingTaskId
        val path = exportRecordingPath
        exportRecordingTaskId = null
        exportRecordingPath = null
        if (uri != null && taskId != null && path != null) scope.launch {
            operation = true
            try {
                TaskRecordingExport.export(context, taskId, path, uri)
                Toast.makeText(context, "录制文件已保存", Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "录制文件导出失败" }
            finally { operation = false }
        }
    }
    val saveCu = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val taskId = exportCuTaskId
        val sim = exportCuSim
        exportCuTaskId = null
        if (uri != null && taskId != null) scope.launch {
            operation = true
            try {
                CuTaskExport.export(context, taskId, sim, uri)
                Toast.makeText(context, "CU 文件已导出", Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "CU 导出失败" }
            finally { operation = false }
        }
    }

    fun exportCu(row: TaskDatasetStore.Summary, sim: Int) {
        exportCuTaskId = row.task.id
        exportCuSim = sim
        saveCu.launch(CuTaskExport.fileName(row.task.name, row.mode?.name, row.task.startedAt, sim))
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = { TitleBar(stringResource(R.string.tool_data_management_title), compact = true, onBackClick = onBack) },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("open-file") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !operation, onClick = {
                        openFile.launch(arrayOf(
                            "application/zip", "application/x-zip-compressed", "text/csv",
                            "text/comma-separated-values", "application/gpx+xml", "application/json",
                            "application/octet-stream",
                        ))
                    }) { Icon(Icons.Rounded.FileOpen, null); Text("选择录制数据文件") }
                    if (operation) CircularProgressIndicator(Modifier.size(22.dp))
                }
            }
            item("summary") {
                val total = rows.sumOf { it.bytes }
                Text(
                    "共 ${rows.size} 个数据集 · ${formatBytes(total)} · ${rows.sumOf { it.points }} 个地图点 · ${rows.sumOf { it.events }} 个事件",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (loading) item("loading") {
                CircularProgressIndicator(Modifier.size(28.dp))
            } else if (rows.isEmpty()) item("empty") {
                Text("暂无已完成的数据录制", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                items(rows, key = { it.task.id }) { row ->
                    DatasetCard(
                        row = row,
                        onReplay = { openReplay(row.task.id) },
                        onRecordings = { recordingTask = row },
                        onCu = {
                            operation = true
                            scope.launch {
                                try {
                                    val sources = CuTaskExport.sources(context, row.task.id)
                                    if (sources.size == 1) exportCu(row, sources.single().sim)
                                    else cuSelection = row to sources
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) { error = failure.message ?: "无法读取 CU 录制来源" }
                                finally { operation = false }
                            }
                        },
                        onDelete = { deleteRow = row },
                        onDetails = { details = row },
                        enabled = !operation,
                    )
                }
            }
        }
    }

    cuSelection?.let { (row, sources) ->
        AppDialog(true, "选择 CU 数据来源", { cuSelection = null }, "取消", { cuSelection = null }) {
            sources.forEach { source ->
                TextButton(onClick = { cuSelection = null; exportCu(row, source.sim) }) { Text(source.label) }
            }
        }
    }

    recordingTask?.let { row ->
        AppDialog(true, "录制文件", { recordingTask = null }, "关闭", { recordingTask = null }, scrollContent = false) {
            LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (row.exportableLogs.isEmpty()) item {
                    Text("没有有效的录制文件，录制可能未收到基带数据。")
                }
                items(row.exportableLogs, key = { it.absolutePath }) { file ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(file.name)
                            Text("${file.parentFile?.name} · ${formatBytes(file.length())}",
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(enabled = !operation, onClick = {
                            exportRecordingTaskId = row.task.id
                            exportRecordingPath = file.absolutePath
                            saveRecording.launch(captureFileName(row.task.name, file))
                        }) { Icon(Icons.Rounded.SaveAlt, "保存录制文件") }
                        IconButton(enabled = !operation, onClick = {
                            operation = true
                            scope.launch {
                                try {
                                    val shared = withContext(Dispatchers.IO) {
                                        val original = TaskDatasetStore.recordingFile(context, row.task.id, file.absolutePath)
                                        val directory = kotlin.io.path.createTempDirectory(File(context.cacheDir, "share").apply { mkdirs() }.toPath(), "recording-").toFile()
                                        File(directory, captureFileName(row.task.name, original)).also { destination ->
                                            destination.outputStream().buffered().use { TaskRecordingExport.copy(original, it) }
                                        }
                                    }
                                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shared)
                                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                        type = when (file.extension) {
                                            "csv" -> "text/csv"
                                            "jsonl" -> "application/x-ndjson"
                                            else -> "application/octet-stream"
                                        }
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }, "分享录制文件"))
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) { error = failure.message ?: "分享录制文件失败" }
                                finally { operation = false }
                            }
                        }) { Icon(Icons.Rounded.Share, "分享录制文件") }
                    }
                }
            }
        }
    }

    deleteRow?.let { row ->
        AppDialog(
            show = true,
            onDismissRequest = { deleteRow = null },
            title = "删除 ${row.task.name}？",
            confirmText = "删除",
            dismissText = "取消",
            onConfirm = {
                deleteRow = null
                operation = true
                scope.launch {
                    try {
                        if (TaskReplayController.state.value.taskId == row.task.id) TaskReplayController.close()
                        withContext(Dispatchers.IO) { TaskDatasetStore.delete(context, row.task.id) }
                        refresh++
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        Toast.makeText(context, failure.message ?: "删除失败", Toast.LENGTH_SHORT).show()
                    } finally { operation = false }
                }
            },
        ) {
            Text("会删除该任务的事件、地图点、录制文件和测速结果，无法恢复。")
        }
    }
    details?.let { row ->
        var signalStats by remember(row.task.id) { mutableStateOf<DataSignalStats?>(null) }
        LaunchedEffect(row.task.id) {
            signalStats = withContext(Dispatchers.IO) { loadDataSignalStats(context, row) }
        }
        AppDialog(true, "数据统计 · ${row.task.name}", { details = null }, "关闭", { details = null }, scrollContent = false) {
            LazyColumn(Modifier.heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("基本信息", style = MaterialTheme.typography.titleSmall)
                    Text("任务 ID：${row.task.id}")
                    Text("开始：${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(row.task.startedAt))}")
                    row.task.endedAt?.let { end ->
                        Text("结束：${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(end))}")
                    }
                    Text("时长：${durationText((row.task.endedAt ?: row.task.startedAt) - row.task.startedAt)} · 模式：${row.mode?.label ?: "-"}")
                    Text("录制：${row.format ?: "仅测量"} · ${row.volumes} 卷 · ${formatBytes(row.bytes)}")
                    Text("诊断记录：${row.decodedRows} · 事件：${row.events} · 地图点：${row.points}")
                }
                item {
                    Text("信号统计", style = MaterialTheme.typography.titleSmall)
                    val stats = signalStats
                    if (stats == null) {
                        Text("正在计算…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text("总样本 ${stats.total} · 4G ${stats.lte} · 5G ${stats.nr}")
                        Text("有效 RSRP ${stats.rsrpValid} · RSRQ ${stats.rsrqValid} · SINR ${stats.sinrValid}")
                        stats.rsrpRange?.let { Text(it) }
                        Text("4G 覆盖：${stats.lteCoverage}")
                        Text("5G 覆盖：${stats.nrCoverage}")
                    }
                }
                item {
                    Text("覆盖率定义", style = MaterialTheme.typography.titleSmall)
                    Text("覆盖率 = 对应制式中该等级的有效 RSRP 采样点数 ÷ 该制式有效 RSRP 采样点总数。")
                    Text("4G：优秀 ≥ -85 dBm，良好 -85~-100，一般 -100~-110，差 < -110。")
                    Text("5G：优秀 ≥ -80 dBm，良好 -80~-95，一般 -95~-105，差 < -105。")
                }
                item { Text("数据文件", style = MaterialTheme.typography.titleSmall) }
                items(row.files, key = { it.absolutePath }) { file ->
                    Column { Text(file.name); Text(formatBytes(file.length()), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
    AppDialog(error != null, stringResource(R.string.tool_data_management_title), { error = null }, "确定", { error = null }) { Text(error.orEmpty()) }
}

@Composable
private fun DatasetCard(
    row: TaskDatasetStore.Summary,
    onReplay: () -> Unit,
    onRecordings: () -> Unit,
    onCu: () -> Unit,
    onDelete: () -> Unit,
    onDetails: () -> Unit,
    enabled: Boolean,
) {
    var menu by remember { mutableStateOf(false) }
    Card(
        Modifier.fillMaxWidth(),
        cornerRadius = com.craxiom.networksurvey.ui.theme.LocalInterfaceStyle.current.cardRadius,
        colors = CardDefaults.defaultColors(
            color = MiuixTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(row.task.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(row.task.startedAt))} · " +
                            "${row.mode?.label ?: "-"} · ${displayRecordingFormat(row.format)}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(enabled = enabled, onClick = onReplay) { Icon(Icons.Rounded.PlayArrow, "回放") }
                androidx.compose.foundation.layout.Box {
                    IconButton(onClick = { menu = true }, enabled = enabled) { Icon(Icons.Rounded.MoreVert, "数据操作") }
                    com.craxiom.networksurvey.ui.common.AppMenu(menu, { menu = false }) {
                        com.craxiom.networksurvey.ui.common.AppMenuItem(title = "数据统计", onClick = { menu = false; onDetails() })
                        com.craxiom.networksurvey.ui.common.AppMenuItem(title = "导出录制文件", onClick = { menu = false; onRecordings() })
                        if (row.recordings.any { it.extension == "qmdl" || it.extension == "dlf" }) {
                            com.craxiom.networksurvey.ui.common.AppMenuItem(title = "导出 CU", onClick = { menu = false; onCu() })
                        }
                        com.craxiom.networksurvey.ui.common.AppMenuItem(title = "删除", onClick = { menu = false; onDelete() })
                    }
                }
            }
            Text(
                "${formatBytes(row.bytes)} · ${row.volumes} 卷 · ${row.points} 个地图点 · ${row.events} 个事件",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun displayRecordingFormat(format: String?): String = when (format?.lowercase()) {
    "qmdl", "dlf" -> "QMDL"
    "csv" -> "CSV"
    else -> format ?: "仅测量"
}

private fun captureFileName(taskName: String, file: File): String {
    val name = taskName.filter { it.code >= 32 && it !in "\\/:*?\"<>|" }.trim().take(60).ifBlank { "wireless" }
    val session = file.parentFile?.name?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }?.take(8)
    return listOfNotNull(name, session, file.name).joinToString("-")
}

private data class DataSignalStats(
    val total: Int,
    val lte: Int,
    val nr: Int,
    val rsrpValid: Int,
    val rsrqValid: Int,
    val sinrValid: Int,
    val lteCoverage: String,
    val nrCoverage: String,
    val rsrpRange: String?,
)

private fun loadDataSignalStats(context: android.content.Context, row: TaskDatasetStore.Summary): DataSignalStats {
    val points = row.indoorSamples ?: MapPointDbHelper.getInstance(context).getByTask(row.task.id)
    val lte = points.filter { it.netType?.equals("LTE", true) == true || it.netType?.equals("4G", true) == true }
    val nr = points.filter { it.netType?.equals("NR", true) == true || it.netType?.equals("5G", true) == true }
    fun validRsrp(value: Int) = value in -160..-20
    fun validRsrq(value: Int) = value in -45..10
    fun validSinr(value: Int) = value in -40..50
    fun coverage(samples: List<com.craxiom.networksurvey.model.MapPointRecord>, nrMode: Boolean): String {
        val valid = samples.filter { validRsrp(it.rsrp) }
        if (valid.isEmpty()) return "暂无有效 RSRP"
        val thresholds = if (nrMode) intArrayOf(-80, -95, -105) else intArrayOf(-85, -100, -110)
        val excellent = valid.count { it.rsrp >= thresholds[0] }
        val good = valid.count { it.rsrp < thresholds[0] && it.rsrp >= thresholds[1] }
        val fair = valid.count { it.rsrp < thresholds[1] && it.rsrp >= thresholds[2] }
        val poor = valid.size - excellent - good - fair
        fun pct(value: Int) = "${String.format(java.util.Locale.ROOT, "%.1f", value * 100.0 / valid.size)}%"
        return "优秀 ${pct(excellent)} · 良好 ${pct(good)} · 一般 ${pct(fair)} · 差 ${pct(poor)}"
    }
    return DataSignalStats(
        total = points.size,
        lte = lte.size,
        nr = nr.size,
        rsrpValid = points.count { validRsrp(it.rsrp) },
        rsrqValid = points.count { validRsrq(it.rsrq) },
        sinrValid = points.count { validSinr(it.sinr) },
        lteCoverage = coverage(lte, false),
        nrCoverage = coverage(nr, true),
        rsrpRange = row.indoorSamples?.map { it.rsrp }?.filter(::validRsrp)?.takeIf { it.isNotEmpty() }?.let {
            "RSRP ${it.min()} 至 ${it.max()} dBm · 平均 %.1f dBm".format(java.util.Locale.ROOT, it.average())
        },
    )
}
private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 * 1024 -> "%.1f GB".format(bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
