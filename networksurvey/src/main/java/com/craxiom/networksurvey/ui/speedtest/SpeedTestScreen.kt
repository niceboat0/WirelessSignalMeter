package com.craxiom.networksurvey.ui.speedtest

import com.craxiom.networksurvey.ui.common.SelectionChip
import com.craxiom.networksurvey.ui.common.selectionSegmentColors
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.*
import top.yukonga.miuix.kmp.basic.Scaffold
import com.craxiom.networksurvey.ui.common.StyledCard
import com.craxiom.networksurvey.ui.rootdiag.CompactSignalLine
import com.craxiom.networksurvey.ui.rootdiag.rememberCompactServingSignal
import top.yukonga.miuix.kmp.basic.Switch
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.db.SpeedTestDbHelper
import com.craxiom.networksurvey.model.SpeedTestRecord
import com.craxiom.networksurvey.services.SpeedRunPhase
import com.craxiom.networksurvey.services.SpeedRunRequest
import com.craxiom.networksurvey.services.SpeedTestService
import com.craxiom.networksurvey.ui.common.AppBottomSheet
import com.craxiom.networksurvey.ui.dashboard.DashboardCardDefaults
import com.craxiom.networksurvey.ui.dashboard.DashboardCardHeader
import com.craxiom.networksurvey.ui.main.appbar.TitleBar
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import com.craxiom.networksurvey.update.SpeedNode
import com.craxiom.networksurvey.update.SpeedNodeRepository
import com.craxiom.networksurvey.util.CryptoManager
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

private data class ServerBrowser(val path: String, val upload: Boolean)

@Composable
private fun SwipeToDeleteSpeedRecord(
    record: SpeedTestRecord,
    onDelete: () -> Unit,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val maxOffset = with(density) { 160.dp.toPx() }
    val threshold = with(density) { 84.dp.toPx() }
    val offset = remember(record.id) { androidx.compose.animation.core.Animatable(0f) }
    Box(Modifier.fillMaxWidth()) {
        Box(
            Modifier.matchParentSize().background(MaterialTheme.colorScheme.errorContainer),
            contentAlignment = Alignment.CenterEnd,
        ) {
            IconButton(onClick = {
                scope.launch {
                    offset.animateTo(-maxOffset)
                    onDelete()
                }
            }) { Icon(Icons.Rounded.Delete, "删除") }
        }
        Box(
            Modifier.fillMaxWidth()
                .graphicsLayer { translationX = offset.value }
                .pointerInput(record.id) {
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            scope.launch {
                                offset.snapTo((offset.value + dragAmount).coerceIn(-maxOffset, 0f))
                            }
                        },
                        onDragEnd = {
                            scope.launch {
                                if (offset.value <= -threshold) {
                                    offset.animateTo(-maxOffset)
                                    onDelete()
                                } else {
                                    offset.animateTo(0f)
                                }
                            }
                        },
                    )
                },
        ) { content() }
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpeedTestScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val db = remember(context) { SpeedTestDbHelper.getInstance(context) }
    val profiles = remember(context) { SpeedProfiles(context) }
    val scope = rememberCoroutineScope()
    val configs = remember { mutableStateMapOf<SpeedProtocol, SpeedServer>() }
    var protocol by remember { mutableStateOf(SpeedProtocol.HTTP) }
    val server = configs[protocol] ?: SpeedServer(protocol)
    fun edit(server: SpeedServer) { configs[server.protocol] = server }

    var loaded by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(emptyList<SpeedServer>()) }
    var records by remember { mutableStateOf(emptyList<SpeedTestRecord>()) }
    // The run lives in SpeedTestService (#117): leaving this screen no longer cancels it.
    val run by SpeedTestService.state.collectAsState()
    val running = run.busy
    var helper by remember { mutableStateOf<SpeedTransport?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val status = run.status.takeIf { run.phase != SpeedRunPhase.Idle } ?: "选择节点或输入服务器地址"
    val sample = run.sample
    val result = run.result
    val values = run.values
    val measureUpload = run.request?.upload == true
    var upload by rememberSaveable { mutableStateOf(false) }
    var advanced by rememberSaveable { mutableStateOf(true) }
    var seconds by rememberSaveable { mutableStateOf("10") }
    var ignoreSeconds by rememberSaveable { mutableStateOf("0") }
    var streams by rememberSaveable { mutableStateOf("4") }
    var size by rememberSaveable { mutableStateOf("10") }
    var uploadByTime by rememberSaveable { mutableStateOf(true) }
    var repeats by rememberSaveable { mutableStateOf("1") }
    var interval by rememberSaveable { mutableStateOf("5") }
    var showSaved by rememberSaveable { mutableStateOf(false) }
    var exportPasswords by rememberSaveable { mutableStateOf(false) }
    var showNodes by rememberSaveable { mutableStateOf(false) }
    var nodes by remember { mutableStateOf(emptyList<SpeedNode>()) }
    var browser by remember { mutableStateOf<ServerBrowser?>(null) }
    var entries by remember { mutableStateOf(emptyList<SpeedEntry>()) }
    var browsing by remember { mutableStateOf(false) }
    val busy = running || helper != null
    val isUpload = upload && protocol != SpeedProtocol.HTTP
    val latestServer by rememberUpdatedState(server)
    val latestLoaded by rememberUpdatedState(loaded)
    val latestStreams by rememberUpdatedState(streams)

    LaunchedEffect(profiles) {
        try {
            val (current, favorites, history) = withContext(Dispatchers.IO) {
                Triple(profiles.current(), profiles.saved(), db.getRecent(15))
            }
            current?.let {
                edit(it)
                protocol = it.protocol
            }
            saved = favorites
            streams = profiles.streams()
            // Re-entering during a background run: show the settings that run is using.
            SpeedTestService.state.value.takeIf { it.busy }?.request?.let { active ->
                edit(active.server)
                protocol = active.server.protocol
                upload = active.upload
                uploadByTime = active.timed
                active.seconds?.let { seconds = it.toString() }
                active.uploadMegabytes?.let { size = it.toString() }
                streams = active.streams.toString()
                repeats = active.repeats.toString()
                interval = active.intervalSeconds.toString()
                ignoreSeconds = active.ignoreSeconds.toString()
            }
            records = history
            nodes = withContext(Dispatchers.IO) { SpeedNodeRepository.cached(context) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = "无法读取本地测速设置"
        } finally {
            loaded = true
        }
    }
    DisposableEffect(profiles) {
        onDispose {
            val operation = helper
            val config = latestServer
            val connectionCount = latestStreams
            if (operation != null || latestLoaded) {
                val save = latestLoaded
                Thread {
                    operation?.close()
                    if (save) profiles.saveCurrent(config, connectionCount)
                }.start()
            }
        }
    }
    LaunchedEffect(run.revision) {
        if (run.revision == 0) return@LaunchedEffect
        try {
            records = withContext(Dispatchers.IO) { db.getRecent(15) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = "无法读取测速记录"
        }
    }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        message?.let { snackbar.showSnackbar(it); message = null }
    }

    fun browse(target: ServerBrowser) {
        if (busy || !loaded) return
        browser = target
        entries = emptyList()
        browsing = true
        scope.launch {
            try {
                SpeedTransport(server).use { client ->
                    helper = client
                    val found = client.list(target.path)
                    if (browser == target) entries = found
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (browser == target) {
                    browser = null
                    message = speedError(error)
                }
            } finally {
                helper = null
                browsing = false
            }
        }
    }

    fun openLink(target: ServerBrowser, entry: SpeedEntry) {
        if (busy || !loaded) return
        browsing = true
        scope.launch {
            val isDirectory = try {
                SpeedTransport(server).use { client ->
                    helper = client
                    client.isFtpDirectory(entry.path)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (browser == target) message = speedError(error)
                return@launch
            } finally {
                helper = null
                browsing = false
            }
            when {
                browser != target -> Unit
                isDirectory -> browse(target.copy(path = entry.path.trimEnd('/') + "/"))
                target.upload -> message = "${entry.name} 不是目录"
                else -> { edit(server.copy(downloadPath = entry.path)); browser = null }
            }
        }
    }

    fun check() {
        if (busy || !loaded) return
        scope.launch {
            try {
                SpeedTransport(server).use { client ->
                    helper = client
                    message = client.check(isUpload)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = speedError(error)
            } finally {
                helper = null
            }
        }
    }

    fun start() {
        if (busy || !loaded) return
        try { server.endpoint(isUpload) } catch (error: Exception) {
            message = speedError(error)
            return
        }
        val count = repeats.toIntOrNull()?.takeIf { it in 1..20 }
        val wait = interval.toIntOrNull()?.takeIf { it in 1..120 }
        val connections = streams.toIntOrNull()?.takeIf { it in 1..MAX_SPEED_STREAMS }
        val duration = seconds.toIntOrNull()?.takeIf { it in MIN_SPEED_SECONDS..MAX_SPEED_SECONDS }
        val uploadSize = size.toIntOrNull()?.takeIf { it in 1..500 }
        val timed = !isUpload || uploadByTime
        val ignored = ignoreSeconds.toIntOrNull()?.takeIf {
            it in 0 until MAX_SPEED_SECONDS && (!timed || duration != null && it < duration)
        }
        if (ignored == null || count == null || wait == null || connections == null || (isUpload && uploadSize == null) ||
            (timed && duration == null)) {
            message = "请检查测速参数的取值范围"
            advanced = true
            return
        }
        val request = SpeedRunRequest(server, isUpload, timed, duration, uploadSize, connections, count, wait, ignored)
        val config = server
        val connectionCount = streams
        // Persist now so coming back to this screen mid-run shows the server being tested.
        scope.launch(Dispatchers.IO) { runCatching { profiles.saveCurrent(config, connectionCount) } }
        SpeedTestService.start(context, request)?.let { message = it }
    }

    val colors = MaterialTheme.colorScheme
    val scrollBehavior = MiuixScrollBehavior()
    fun deleteRecentRecord(id: Long) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { db.delete(id) }
                records = withContext(Dispatchers.IO) { db.getRecent(15) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "无法删除测速记录"
            }
        }
    }
    val compactSignal = rememberCompactServingSignal()
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TitleBar(
                stringResource(R.string.tool_speed_test_title),
                scrollBehavior = scrollBehavior,
                onBackClick = onBack,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                Modifier.widthIn(max = 600.dp).fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(
                    start = DashboardCardDefaults.margin, end = DashboardCardDefaults.margin,
                    top = 8.dp, bottom = 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // The serving cell under test, so a rate can be read against RSRP / SINR / CQI / MCS.
                if (compactSignal != null) item("signal") {
                    StyledCard(horizontalMargin = 0.dp) { CompactSignalLine(compactSignal) }
                }
                item("measurement") {
                    SpeedPanel(
                        title = if (running || result != null) {
                            if (measureUpload) "上传速度" else "下载速度"
                        } else if (isUpload) "上传测速" else "下载测速",
                        icon = R.drawable.ic_speed_test,
                        action = {
                            Surface(
                                shape = DashboardCardDefaults.smallShape,
                                color = colors.secondaryContainer,
                                contentColor = colors.onSecondaryContainer,
                            ) {
                                Text(protocol.label, Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    style = MaterialTheme.typography.labelMedium)
                            }
                        },
                    ) {
                        val value = result?.average ?: if (running) sample?.bitsPerSecond else null
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            Text(
                                value?.let(::formatRateValue) ?: "—",
                                style = MaterialTheme.typography.headlineLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.primary,
                            )
                            Text("Mbps", Modifier.padding(bottom = 5.dp), style = MaterialTheme.typography.titleSmall,
                                color = colors.onSurfaceVariant)
                        }
                        Text(status, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        if (values.size >= 2) SpeedPlot(values)
                        if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
                        HorizontalDivider(color = DashboardCardDefaults.outlineVariant())
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            SpeedStat("峰值", (result?.peak ?: values.maxOrNull())?.let(::formatRate) ?: "—", Modifier.weight(1f))
                            SpeedStat("流量", (result?.totalBytes ?: if (running) sample?.bytes else null)
                                ?.let(::formatTraffic) ?: "—", Modifier.weight(1f))
                        }
                        Button(
                            onClick = { if (!running) start() else SpeedTestService.stop(context) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                            enabled = loaded && helper == null && run.phase != SpeedRunPhase.Stopping,
                            colors = if (running) ButtonDefaults.buttonColors(containerColor = colors.error)
                                else ButtonDefaults.buttonColors(),
                        ) { Text(if (running) "停止测速" else "开始测速") }
                    }
                }
                item("server") {
                    SpeedPanel("测速服务器", icon = R.drawable.ic_cloud_connection) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (nodes.isNotEmpty()) {
                                FilledTonalButton(onClick = { showNodes = true }, enabled = !busy && loaded) { Text("预设节点") }
                            }
                            OutlinedButton(onClick = { showSaved = true }, enabled = !busy && loaded) { Text("已保存") }
                        }
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            SpeedProtocol.entries.forEachIndexed { index, option ->
                                SegmentedButton(
                                    selected = protocol == option, onClick = { protocol = option },
                                    colors = selectionSegmentColors(), shape = SegmentedButtonDefaults.itemShape(index, SpeedProtocol.entries.size), enabled = !busy,
                                ) { Text(option.label) }
                            }
                        }
                        SpeedField(server.name, { edit(server.copy(name = it)) }, "名称（选填）", !busy,
                            "如：上传账号，同名会覆盖")
                        SpeedField(server.address, { edit(server.copy(address = it)) },
                            if (protocol == SpeedProtocol.HTTP) "测速文件链接" else "服务器地址",
                            !busy, if (protocol == SpeedProtocol.FTP) "ftp://服务器:21 或 [IPv6]:21" else "https://服务器/路径")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("域名解析", style = MaterialTheme.typography.bodyMedium)
                            IpFamily.entries.forEach { family ->
                                SelectionChip(server.ipFamily == family, { edit(server.copy(ipFamily = family)) },
                                    { Text(family.label) }, enabled = !busy)
                            }
                        }
                        if (protocol != SpeedProtocol.HTTP) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SelectionChip(!isUpload, { upload = false }, { Text("下载") }, enabled = !busy)
                                SelectionChip(isUpload, { upload = true }, { Text("上传") }, enabled = !busy)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (isUpload) SpeedField(server.uploadPath, { edit(server.copy(uploadPath = it)) },
                                    "上传目录", !busy, "默认使用下载文件所在目录", Modifier.weight(1f))
                                else SpeedField(server.downloadPath, { edit(server.copy(downloadPath = it)) },
                                    "下载文件路径", !busy, "默认使用地址中的文件路径", Modifier.weight(1f))
                                FilledTonalButton(onClick = {
                                    val path = runCatching { if (isUpload) server.upload() else server.download().let {
                                        if (it.endsWith('/')) it else parentDirectory(it)
                                    } }.getOrElse { message = speedError(it); return@FilledTonalButton }
                                    browse(ServerBrowser(path, isUpload))
                                }, enabled = !busy && loaded) { Text("浏览") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SpeedField(server.user, { edit(server.copy(user = it)) }, "用户名", !busy, "", Modifier.weight(1f))
                                OutlinedTextField(server.password, { edit(server.copy(password = it)) },
                                    Modifier.weight(1f), enabled = !busy, label = { Text("密码") }, singleLine = true,
                                    shape = DashboardCardDefaults.smallShape, visualTransformation = PasswordVisualTransformation())
                            }
                            if (protocol == SpeedProtocol.FTP) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("使用 FTP 被动模式", style = MaterialTheme.typography.bodyMedium)
                                    Switch(server.passive, { edit(server.copy(passive = it)) }, enabled = !busy)
                                }
                            }
                        }
                        NumericSpeedField(if (server.timeoutSeconds > 0) server.timeoutSeconds.toString() else "",
                            { edit(server.copy(timeoutSeconds = it.toIntOrNull() ?: 0)) },
                            "超时秒数 · $MIN_SPEED_TIMEOUT_SECONDS–$MAX_SPEED_TIMEOUT_SECONDS，留空为 $DEFAULT_SPEED_TIMEOUT_SECONDS",
                            !busy, Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = ::check, enabled = !busy && loaded) { Text("检查连接") }
                            TextButton(onClick = {
                                if (server.address.isBlank()) { message = "请先输入服务器地址"; return@TextButton }
                                val snapshot = server.copy(uploadMode = isUpload)
                                scope.launch {
                                    try {
                                        saved = withContext(Dispatchers.IO) { profiles.add(snapshot) }
                                        message = "服务器已保存"
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        message = "无法保存服务器"
                                    }
                                }
                            }, enabled = !busy && loaded) { Text("保存服务器") }
                        }
                    }
                }
                item("options") {
                    SpeedPanel("测速参数", icon = R.drawable.ic_settings, action = {
                        TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起" else "调整") }
                    }) {
                        Text(when {
                            !isUpload -> "$seconds 秒 · $streams 路并发"
                            uploadByTime -> "$seconds 秒 · 每个文件 $size MB · $streams 路并发"
                            else -> "$size MB · $streams 路并发"
                        }, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        if (advanced) {
                            NumericSpeedField(ignoreSeconds, { ignoreSeconds = it },
                                if (!isUpload || uploadByTime) "忽略秒数 · 0 至测速秒数减 1" else "忽略秒数 · 0–${MAX_SPEED_SECONDS - 1}",
                                !busy, Modifier.fillMaxWidth())
                            Text("从首个数据开始计时，忽略时段不计入平均和峰值速率，总测速时长不变。流量包含忽略时段。按大小上传若提前结束，将提示无有效统计数据。",
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            if (isUpload) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SelectionChip(uploadByTime, { uploadByTime = true }, { Text("按时长") }, enabled = !busy)
                                SelectionChip(!uploadByTime, { uploadByTime = false }, { Text("按大小") }, enabled = !busy)
                            }
                            val secondsLabel = "秒数 · $MIN_SPEED_SECONDS–$MAX_SPEED_SECONDS"
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!isUpload || uploadByTime) NumericSpeedField(seconds, { seconds = it }, secondsLabel, !busy, Modifier.weight(1f))
                                if (isUpload) NumericSpeedField(size, { size = it },
                                    if (uploadByTime) "每个文件 MB · 1–500" else "大小 MB · 1–500", !busy, Modifier.weight(1f))
                                NumericSpeedField(streams, { streams = it }, "并发 · 1–$MAX_SPEED_STREAMS", !busy, Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NumericSpeedField(repeats, { repeats = it }, "次数 · 1–20", !busy, Modifier.weight(1f))
                                NumericSpeedField(interval, { interval = it }, "间隔秒 · 1–120", !busy, Modifier.weight(1f))
                            }
                        }
                    }
                }
                item("historyHeading") {
                    Text("近期记录", Modifier.padding(start = 4.dp, top = 4.dp), style = MaterialTheme.typography.titleMedium)
                }
                if (records.isEmpty()) item("noHistory") { SpeedPanel("暂无测速记录") {} }
                items(records, key = { it.id }) { record ->
                    val upstream = record.uploadSpeed > 0
                    SwipeToDeleteSpeedRecord(record, onDelete = { deleteRecentRecord(record.id) }) {
                        SpeedPanel(if (upstream) "上传 · ${formatRate(record.uploadSpeed)}" else "下载 · ${formatRate(record.downloadSpeed)}") {
                            Text("${record.timeText}  ·  ${record.serverType}  ·  ${formatTraffic(record.dataSize)}",
                                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            Text(record.serverUrl.orEmpty().substringBefore('?'), color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            record.taskId?.let { Text("任务 $it", style = MaterialTheme.typography.labelSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                }
            }
    }
    }

    AppBottomSheet(
        show = showNodes,
        title = "预设测速节点",
        onDismissRequest = { showNodes = false },
    ) {
        Column(Modifier.fillMaxWidth()) {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(nodes) { node ->
                    TextButton(
                        onClick = {
                            edit(SpeedServer(SpeedProtocol.HTTP, node.url))
                            protocol = SpeedProtocol.HTTP
                            showNodes = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(node.name) }
                }
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = exportSpeedServers(saved, exportPasswords)
        scope.launch {
            message = try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: error("无法写入文件")
                }
                "已导出 ${saved.size} 个服务器" + if (exportPasswords) "（含密码，请妥善保管文件）" else "（不含密码）"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                "导出失败"
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            message = try {
                val (imported, merged) = withContext(Dispatchers.IO) {
                    val text = context.contentResolver.openInputStream(uri)?.use { input ->
                        readSpeedServerImport(input)
                    } ?: throw SpeedImportException("无法读取文件")
                    val servers = importSpeedServers(text)
                    servers to profiles.importAll(servers)
                }
                saved = merged
                "已导入 ${imported.size} 个服务器"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: SpeedImportException) {
                failure.message
            } catch (_: Exception) {
                "导入失败"
            }
        }
    }
    AppBottomSheet(show = showSaved, title = "已保存的服务器", onDismissRequest = { showSaved = false }) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                    enabled = !busy && loaded) { Text("导入") }
                OutlinedButton(onClick = { exportLauncher.launch("wsm-speed-servers.json") },
                    enabled = !busy && loaded && saved.isNotEmpty()) { Text("导出") }
                Spacer(Modifier.weight(1f))
                Text("含密码", style = MaterialTheme.typography.bodySmall)
                Switch(exportPasswords, { exportPasswords = it })
            }
            if (saved.isEmpty()) Text("暂无保存的服务器", Modifier.padding(vertical = 16.dp))
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(saved) { profile ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = {
                                edit(profile)
                                protocol = profile.protocol
                                upload = profile.uploadMode
                                showSaved = false
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            val mode = if (profile.protocol == SpeedProtocol.HTTP) "" else if (profile.uploadMode) " · 上传" else " · 下载"
                            Column(Modifier.fillMaxWidth()) {
                                Text(profile.name.ifBlank { profile.address.substringBefore('?') }, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text("${profile.protocol.label}$mode" +
                                    if (profile.name.isNotBlank()) " · ${profile.address.substringBefore('?')}" else "",
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                        IconButton(onClick = { scope.launch { saved = withContext(Dispatchers.IO) { profiles.remove(profile) } } }) {
                            Icon(Icons.Rounded.Delete, "删除保存的服务器")
                        }
                    }
                }
            }
        }
    }
    browser?.let { target ->
        AppBottomSheet(
            show = true,
            title = if (target.upload) "选择上传目录" else "选择测速文件",
            onDismissRequest = { browser = null },
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text(target.path, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (browsing) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (target.path != "/") TextButton(onClick = { browse(target.copy(path = parentDirectory(target.path))) }, enabled = !browsing) { Text("上一级") }
                    if (target.upload) TextButton(onClick = { edit(server.copy(uploadPath = target.path)); browser = null },
                        enabled = !browsing) { Text("使用当前目录") }
                }
                val shown = if (target.upload) entries.filter { it.directory || it.link } else entries
                if (!browsing && shown.isEmpty()) Text("此处没有可选项", Modifier.padding(vertical = 14.dp))
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    items(shown) { entry ->
                        TextButton(onClick = {
                            when {
                                entry.directory -> browse(target.copy(path = entry.path))
                                entry.link -> openLink(target, entry)
                                else -> { edit(server.copy(downloadPath = entry.path)); browser = null }
                            }
                        }, enabled = !browsing, modifier = Modifier.fillMaxWidth()) {
                            Text(entry.name + when { entry.directory -> "  ›"; entry.link -> "  ↪"; else -> "" })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeedPanel(
    title: String,
    icon: Int? = null,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = DashboardCardDefaults.shape,
        color = DashboardCardDefaults.cardContainerColor(),
        border = BorderStroke(1.dp, DashboardCardDefaults.outlineVariant()),
    ) {
        Column {
            if (icon != null) {
                DashboardCardHeader(icon = icon, title = title, action = action)
            }
            Column(
                Modifier.fillMaxWidth().padding(
                    start = 16.dp, end = 16.dp, top = if (icon == null) 14.dp else 0.dp, bottom = 14.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (icon == null) Text(title, style = MaterialTheme.typography.titleSmall)
                content()
            }
        }
    }
}

@Composable
private fun SpeedField(value: String, onValue: (String) -> Unit, title: String, enabled: Boolean, hint: String, modifier: Modifier = Modifier) {
    OutlinedTextField(value, onValue, modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text(title) }, placeholder = { Text(hint) }, shape = DashboardCardDefaults.smallShape)
}

@Composable
private fun NumericSpeedField(value: String, onValue: (String) -> Unit, title: String, enabled: Boolean, modifier: Modifier) {
    OutlinedTextField(value, { onValue(it.filter(Char::isDigit).take(3)) }, modifier, enabled = enabled, singleLine = true,
        label = { Text(title) }, shape = DashboardCardDefaults.smallShape, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

@Composable
private fun SpeedStat(label: String, value: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun SpeedPlot(values: List<Long>) {
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.fillMaxWidth().height(76.dp)) {
        val max = values.maxOrNull()?.coerceAtLeast(1) ?: 1
        val step = size.width / values.lastIndex
        val points = values.mapIndexed { index, rate -> Offset(index * step, size.height * (1 - rate.toFloat() / max) * 0.88f + size.height * 0.05f) }
        val line = Path().apply {
            moveTo(points.first().x, points.first().y)
            points.drop(1).forEach { lineTo(it.x, it.y) }
        }
        val fill = Path().apply {
            addPath(line)
            lineTo(size.width, size.height)
            lineTo(0f, size.height)
            close()
        }
        drawLine(colors.primary.copy(alpha = 0.2f), Offset(0f, size.height), Offset(size.width, size.height))
        drawPath(fill, Brush.verticalGradient(listOf(colors.primary.copy(alpha = 0.24f), colors.primary.copy(alpha = 0.02f))))
        drawPath(line, colors.primary, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

internal fun formatRateValue(bits: Long) = String.format(Locale.getDefault(), "%.1f", bits / 1_000_000.0)

internal fun formatRate(bits: Long) = "${formatRateValue(bits)} Mbps"

internal fun formatTraffic(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format(Locale.getDefault(), "%.2f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000 -> String.format(Locale.getDefault(), "%.1f MB", bytes / 1_000_000.0)
    else -> String.format(Locale.getDefault(), "%.0f KB", bytes / 1_000.0)
}

internal class SpeedProfiles(context: Context) {
    private val prefs = context.getSharedPreferences("speed_servers", Context.MODE_PRIVATE)
    private val crypto = CryptoManager()

    fun streams() = (prefs.getString("last_thread_count", "4")?.toIntOrNull() ?: 4).coerceIn(1, MAX_SPEED_STREAMS).toString()

    fun current(): SpeedServer? {
        decode(prefs.getString("profile_current", null))?.let { return it }
        val legacy = prefs.getString("last_type", null) ?: return null
        val protocol = parseProtocol(legacy)
        val host = prefs.getString("last_host", "").orEmpty()
        val port = prefs.getInt("last_port", -1)
        val address = prefs.getString("last_url", "").orEmpty().ifBlank { legacyAddress(protocol, host, port) }
        return SpeedServer(protocol, address, prefs.getString("last_path", "").orEmpty(),
            prefs.getString("last_up_dir", "").orEmpty(), prefs.getString("last_user", "").orEmpty(),
            prefs.getString("last_pass", "").orEmpty(), prefs.getBoolean("last_ftp_passive", true))
    }

    fun saved(): List<SpeedServer> {
        prefs.getString("profiles_v2", null)?.let {
            return runCatching {
                val array = JSONArray(it)
                List(array.length()) { index -> decode(array.getString(index)) }.filterNotNull()
            }.getOrDefault(emptyList())
        }
        return prefs.getStringSet("saved_servers", emptySet()).orEmpty().sorted().mapNotNull { entry ->
            val fields = entry.split('|')
            if (fields.size < 4) return@mapNotNull null
            val protocol = parseProtocol(fields[0])
            val address = fields.getOrNull(7).orEmpty().ifBlank { legacyAddress(protocol, fields[1], fields[2].toIntOrNull() ?: -1) }
            SpeedServer(protocol, address, fields[3], fields.getOrNull(8).orEmpty(),
                fields.getOrNull(4).orEmpty(), fields.getOrNull(5).orEmpty(), fields.getOrNull(6) != "false")
        }
    }

    fun saveCurrent(server: SpeedServer, streams: String) {
        val payload = encode(server) ?: return
        prefs.edit().putString("profile_current", payload).putString("last_thread_count", streams).remove("last_pass").apply()
    }

    @Synchronized
    fun add(server: SpeedServer): List<SpeedServer> = persist(mergeSavedServer(saved(), server))

    @Synchronized
    fun importAll(servers: List<SpeedServer>): List<SpeedServer> = persist(mergeImportedServers(saved(), servers).take(50))

    @Synchronized
    fun remove(server: SpeedServer): List<SpeedServer> = persist(saved().filterNot { it == server })

    private fun persist(profiles: List<SpeedServer>): List<SpeedServer> {
        val values = profiles.map { encode(it) ?: error("无法加密测速配置") }
        prefs.edit().putString("profiles_v2", JSONArray(values).toString()).remove("saved_servers").apply()
        return profiles
    }

    private fun parseProtocol(value: String) = SpeedProtocol.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: SpeedProtocol.HTTP

    private fun legacyAddress(protocol: SpeedProtocol, host: String, port: Int): String {
        if (host.isBlank() || "://" in host || protocol == SpeedProtocol.HTTP) return host
        val scheme = if (protocol == SpeedProtocol.FTP) "ftp" else if (port in setOf(80, 5005, 8080)) "http" else "https"
        return "$scheme://$host" + if (port > 0) ":$port" else ""
    }

    private fun encode(server: SpeedServer): String? = crypto.encrypt(JSONObject()
        .put("protocol", server.protocol.name).put("address", server.address)
        .put("download", server.downloadPath).put("upload", server.uploadPath)
        .put("user", server.user).put("password", server.password).put("passive", server.passive)
        .put("name", server.name).put("upload_mode", server.uploadMode)
        .put("timeout", server.timeoutSeconds).put("ip_family", server.ipFamily.name).toString())

    private fun decode(value: String?): SpeedServer? = runCatching {
        val json = JSONObject(crypto.decrypt(value) ?: return null)
        SpeedServer(parseProtocol(json.getString("protocol")), json.optString("address"), json.optString("download"),
            json.optString("upload"), json.optString("user"), json.optString("password"), json.optBoolean("passive", true),
            json.optString("name"), json.optBoolean("upload_mode", false),
            json.optInt("timeout", DEFAULT_SPEED_TIMEOUT_SECONDS),
            IpFamily.entries.firstOrNull { it.name == json.optString("ip_family") } ?: IpFamily.AUTO)
    }.getOrNull()
}
