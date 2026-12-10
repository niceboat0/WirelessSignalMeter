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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.craxiom.networksurvey.services.TaskDatasetPackage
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
    var exportTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var shareTask by remember { mutableStateOf<TaskDatasetStore.Summary?>(null) }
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

    val export = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val taskId = exportTaskId
        exportTaskId = null
        if (uri != null && taskId != null) scope.launch {
            operation = true
            runCatching {
                withContext(Dispatchers.IO) { TaskDatasetPackage.export(context, taskId, uri) }
                Toast.makeText(context, "数据包已导出", Toast.LENGTH_SHORT).show()
            }.onFailure {
                if (it is CancellationException) throw it
                Toast.makeText(context, "导出失败", Toast.LENGTH_SHORT).show()
            }
            operation = false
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
                        onExport = {
                            exportTaskId = row.task.id
                            export.launch("wireless-task-${row.task.id.take(8)}.zip")
                        },
                        onShare = { shareTask = row },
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

    shareTask?.let { row ->
        AppDialog(
            show = true,
            onDismissRequest = { shareTask = null },
            title = "分享数据",
            confirmText = "生成并分享",
            dismissText = "取消",
            onConfirm = {
                shareTask = null
                operation = true
                scope.launch {
                    runCatching {
                        val file = withContext(Dispatchers.IO) {
                            File(context.cacheDir, "share/task-${row.task.id.take(8)}-${System.currentTimeMillis()}.zip").also {
                                TaskDatasetPackage.exportToFile(context, row.task.id, it)
                            }
                        }
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                            type = "application/zip"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }, "分享测试数据"))
                    }.onFailure {
                        if (it is CancellationException) throw it
                        Toast.makeText(context, "分享失败", Toast.LENGTH_SHORT).show()
                    }
                    operation = false
                }
            },
        ) {
            Text("将生成包含事件、地图点、诊断记录和录制文件的任务包。")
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
        AppDialog(true, row.task.name, { details = null }, "关闭", { details = null }, scrollContent = false) {
            LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { Text("时长 ${durationText((row.task.endedAt ?: row.task.startedAt) - row.task.startedAt)} · ${row.volumes} 卷 · ${row.decodedRows} 条诊断记录") }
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
    onExport: () -> Unit,
    onShare: () -> Unit,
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
                            "${row.mode?.label ?: "-"} · ${row.format ?: "仅测量"}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(enabled = enabled, onClick = onReplay) { Icon(Icons.Rounded.PlayArrow, "回放") }
                androidx.compose.foundation.layout.Box {
                    IconButton(onClick = { menu = true }, enabled = enabled) { Icon(Icons.Rounded.MoreVert, "数据操作") }
                    com.craxiom.networksurvey.ui.common.AppMenu(menu, { menu = false }) {
                        com.craxiom.networksurvey.ui.common.AppMenuItem(title = "文件与统计", onClick = { menu = false; onDetails() })
                        com.craxiom.networksurvey.ui.common.AppMenuItem(title = "导出录制文件", onClick = { menu = false; onRecordings() })
                        if (row.recordings.any { it.extension in setOf("qmdl", "dlf") }) {
                            com.craxiom.networksurvey.ui.common.AppMenuItem(title = "导出 CU（测试）", onClick = { menu = false; onCu() })
                        }
                        com.craxiom.networksurvey.ui.common.AppMenuItem(title = "分享任务包", onClick = { menu = false; onShare() })
                        com.craxiom.networksurvey.ui.common.AppMenuItem(title = "导出任务包", onClick = { menu = false; onExport() })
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

private fun captureFileName(taskName: String, file: File): String {
    val name = taskName.filter { it.code >= 32 && it !in "\\/:*?\"<>|" }.trim().take(60).ifBlank { "wireless" }
    val session = file.parentFile?.name?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }?.take(8)
    return listOfNotNull(name, session, file.name).joinToString("-")
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 * 1024 -> "%.1f GB".format(bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
