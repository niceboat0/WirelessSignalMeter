package com.craxiom.networksurvey.ui.tasks

import android.content.SharedPreferences
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.services.TaskReplayController
import com.craxiom.networksurvey.services.TestPlanService
import com.craxiom.networksurvey.services.TestExecutionPhase
import com.craxiom.networksurvey.ui.rootdiag.*
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

internal object PanelState {
    val position = mutableStateOf(Offset.Zero)
    val offset get() = position.value
    val collapsed = mutableStateOf(false)
    var started = 0L
    var pendingMap by mutableStateOf<Boolean?>(null)

    fun open(context: android.content.Context, map: Boolean) {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        pendingMap = map
        runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { pendingMap = null }
    }
}

/** App-wide panel stays above navigation while the user inspects signal, signaling and map pages. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun TaskFloatingPanel(onMove: (() -> Unit)? = null, onOpenMap: () -> Unit) {
    val external = onMove != null
    val context = LocalContext.current
    val replay by TaskReplayController.state.collectAsStateWithLifecycle()
    val execution by TestPlanService.state.collectAsStateWithLifecycle()
    val diag by DiagOverlayState.snapshot.collectAsStateWithLifecycle()
    val csv by SignalCsvCapture.status.collectAsStateWithLifecycle()
    var fields by remember { mutableStateOf(RootDiagPrefs.overlayFields(context)) }
    var collapsed by PanelState.collapsed
    var showFields by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    var testOverlay by remember { mutableStateOf(false) }
    var offset by PanelState.position
    var panelHeight by remember { mutableIntStateOf(0) }
    val rawDrag = remember { FloatArray(4) }
    var elapsed by remember { mutableLongStateOf(0L) }
    var scrubPosition by remember(replay.taskId) { mutableStateOf<Float?>(null) }
    LaunchedEffect(execution.busy) {
        if (external) return@LaunchedEffect
        if (execution.busy) testOverlay = true
        else if (testOverlay) {
            testOverlay = false
            RootDiagPrefs.setOverlayWanted(context, false)
            com.craxiom.networksurvey.services.RootDiagCollectorService.refreshOverlay(context)
        }
    }
    val active = replay.active || execution.busy || testOverlay || diag.recording ||
        RootDiagPrefs.overlayWanted(context) && diag.collecting || csv is SignalCsvCaptureStatus.Running
    DisposableEffect(context) {
        val prefs = RootDiagPrefs.store(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == RootDiagPrefs.OVERLAY_FIELDS) fields = RootDiagPrefs.overlayFields(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(active) {
        if (!active) {
            if (!external) PanelState.started = 0L
            return@LaunchedEffect
        }
        if (PanelState.started == 0L) PanelState.started = SystemClock.elapsedRealtime()
        val start = PanelState.started
        while (active) { elapsed = SystemClock.elapsedRealtime() - start; delay(1000) }
    }
    if (!active) return
    if (!external) {
        val visible by DiagOverlayState.appVisible.collectAsStateWithLifecycle()
        LaunchedEffect(visible, PanelState.pendingMap) {
            if (visible) PanelState.pendingMap?.let { map ->
                PanelState.pendingMap = null
                if (map) onOpenMap() else showFields = true
            }
        }
    }
    BoxWithConstraints(if (external) Modifier else Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        val density = androidx.compose.ui.platform.LocalDensity.current
        // The system overlay is measured with WRAP_CONTENT. Its constraints are
        // the panel size on some devices, so they cannot define its drag bounds.
        val configuration = LocalConfiguration.current
        val availableWidth = if (external) configuration.screenWidthDp.dp else maxWidth
        val availableHeight = if (external) configuration.screenHeightDp.dp else maxHeight
        val panelWidth = minOf(availableWidth - 24.dp, 320.dp)
        val maxX = with(density) { (availableWidth - panelWidth - 12.dp).toPx().coerceAtLeast(0f) }
        val maxY = with(density) { ((availableHeight - 64.dp).toPx() - panelHeight).coerceAtLeast(0f) }
        LaunchedEffect(maxX, maxY) {
            val bounded = panelDragOffset(offset, Offset.Zero, maxX, maxY)
            if (bounded != offset) {
                offset = bounded
                onMove?.invoke()
            }
        }
        val dragModifier = if (external) Modifier.pointerInteropFilter { event ->
            // WindowManager moves the event's local coordinate space during a
            // drag. Screen coordinates keep the gesture continuous on desktop.
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    rawDrag[0] = event.rawX; rawDrag[1] = event.rawY
                    rawDrag[2] = offset.x; rawDrag[3] = offset.y
                }
                MotionEvent.ACTION_MOVE -> {
                    offset = panelDragOffset(Offset(rawDrag[2], rawDrag[3]),
                        Offset(event.rawX - rawDrag[0], event.rawY - rawDrag[1]), maxX, maxY)
                    onMove?.invoke()
                }
            }
            true
        } else Modifier.pointerInput(maxX, maxY) {
            detectDragGestures { change, drag ->
                change.consume()
                offset = panelDragOffset(offset, drag, maxX, maxY)
            }
        }
        Surface(
            modifier = if (external) Modifier.width(panelWidth).onSizeChanged { panelHeight = it.height } else Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = 64.dp)
                .offset { IntOffset(offset.x.roundToInt(), offset.y.roundToInt()) }.width(panelWidth)
                .onSizeChanged { panelHeight = it.height },
            shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), shadowElevation = 8.dp,
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).heightIn(min = 44.dp).then(dragModifier),
                        contentAlignment = Alignment.CenterStart) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.DragHandle, "拖动悬浮窗", Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Icon(if (replay.active) Icons.Rounded.Replay else Icons.Rounded.FiberManualRecord,
                                null, Modifier.padding(start = 4.dp).size(16.dp), tint = if (replay.active) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.error)
                            Text(if (replay.active) replay.name.ifBlank { "数据回放" } else execution.planName.ifBlank { "正在录制" },
                                Modifier.weight(1f).padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleSmall)
                        }
                    }
                    IconButton(onClick = { collapsed = !collapsed }, modifier = Modifier.size(36.dp)) {
                        Icon(if (collapsed) Icons.Rounded.ExpandMore else Icons.Rounded.ExpandLess,
                            if (collapsed) "展开" else "收起")
                    }
                    IconButton(onClick = { if (external) PanelState.open(context, false) else showFields = true }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Rounded.Tune, "显示参数")
                    }
                }
                if (!collapsed) {
                    if (replay.loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                    val serving = replay.signal.records.lastOrNull { it.type == "serving" }?.data
                    val values = buildList {
                        fun field(key: OverlayField, label: String, value: String?) {
                            if (key in fields) add("$label ${value ?: "-"}")
                        }
                        field(OverlayField.Rat, "RAT", if (replay.active) serving?.optString("rat") else diag.rat)
                        field(OverlayField.Pci, "PCI", if (replay.active) serving?.optInt("pci", -1)?.takeIf { it >= 0 }?.toString() else diag.pci?.toString())
                        field(OverlayField.Arfcn, "频点", if (replay.active) serving?.optInt("arfcn", -1)?.takeIf { it >= 0 }?.toString() else diag.arfcn?.toString())
                        fun number(key: String, live: Double?, unit: String) =
                            (if (replay.active) serving?.optDouble(key) else live)?.takeIf { it.isFinite() }
                                ?.let { "%.1f %s".format(Locale.ROOT, it, unit) }
                        field(OverlayField.Rsrp, "RSRP", number("rsrp", diag.rsrp, "dBm"))
                        field(OverlayField.Rsrq, "RSRQ", number("rsrq", diag.rsrq, "dB"))
                        field(OverlayField.Sinr, "SINR", number("sinr", diag.sinr, "dB"))
                    }
                    if (values.isNotEmpty()) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            values.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                    if (!replay.active && OverlayField.TestProgress in fields) {
                        Text(listOf(execution.phase.label, "${execution.ordinal}/${execution.total}", execution.stepTitle)
                            .filter { it.isNotBlank() }.joinToString(" · "),
                            Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
                    }
                    if (!replay.active && OverlayField.TestRate in fields) execution.sample?.let {
                        Text("%.1f Mbps".format(Locale.ROOT, it.bitsPerSecond / 1_000_000.0),
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                    }
                    if (!replay.active && OverlayField.Ims in fields) {
                        Text(context.getString(imsHeadlineId(diag.imsReg)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!replay.active && OverlayField.Dropped in fields) {
                        Text(context.getString(R.string.diag_overlay_dropped, diag.decodeDropped),
                            style = MaterialTheme.typography.bodySmall)
                        diag.recordingDropCount()?.let {
                            Text(context.getString(R.string.diag_recording_dropped, it), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    replay.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (replay.active) "${durationText(replay.time - replay.start)} / ${durationText(replay.end - replay.start)}"
                        else durationText(elapsed), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                    IconButton(onClick = onOpenMap, modifier = Modifier.size(38.dp)) { Icon(Icons.Rounded.Map, "打开地图") }
                    if (replay.active) {
                        IconButton(onClick = TaskReplayController::togglePlayback,
                            enabled = !replay.loading && replay.end > replay.start, modifier = Modifier.size(38.dp)) {
                            Icon(if (replay.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                if (replay.playing) "暂停回放" else "播放")
                        }
                        IconButton(onClick = TaskReplayController::close, modifier = Modifier.size(38.dp)) {
                            Icon(Icons.Rounded.Close, "退出回放")
                        }
                    } else if (external && confirmStop) {
                        IconButton(onClick = { confirmStop = false }) { Icon(Icons.Rounded.Close, "\u53d6\u6d88") }
                        IconButton(onClick = {
                            confirmStop = false
                            if (execution.busy) TestPlanService.stop(context)
                            else com.craxiom.networksurvey.services.RootDiagCollectorService.stopRecordingRequested.value = true
                        }) { Icon(Icons.Rounded.Check, "\u786e\u8ba4\u505c\u6b62") }
                    } else {
                        IconButton(onClick = { confirmStop = true },
                            enabled = execution.phase !in setOf(TestExecutionPhase.Stopping, TestExecutionPhase.Finalizing),
                            modifier = Modifier.size(38.dp)) { Icon(Icons.Rounded.Stop, "停止测试") }
                    }
                }
                if (replay.active) {
                    Slider(value = scrubPosition ?: (replay.time - replay.start).toFloat(),
                        onValueChange = { TaskReplayController.pause(); scrubPosition = it },
                        onValueChangeFinished = {
                            scrubPosition?.let { TaskReplayController.seek(replay.start + it.toLong()) }
                            scrubPosition = null
                        },
                        valueRange = 0f..(replay.end - replay.start).coerceAtLeast(1).toFloat(), enabled = !replay.loading)
                } else if (execution.total > 0) {
                    LinearProgressIndicator(progress = { (execution.ordinal.toFloat() / execution.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
                } else if (diag.recording || csv is SignalCsvCaptureStatus.Running || testOverlay) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp))
                }
            }
        }
    }
    if (showFields) OverlayFieldsDialog { showFields = false }
    if (!external && confirmStop) com.craxiom.networksurvey.ui.common.AppDialog(true, "停止测试？", { confirmStop = false }, "停止", {
        confirmStop = false
        if (execution.busy) TestPlanService.stop(context)
        else com.craxiom.networksurvey.services.RootDiagCollectorService.stopRecordingRequested.value = true
    }, dismissText = "取消") { Text("停止本次测试并保存录制数据。") }
}

internal fun durationText(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "%02d:%02d:%02d".format(Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60)
}

/** Both hosts use the same screen-relative panel position. */
internal fun panelDragOffset(origin: Offset, delta: Offset, maxX: Float, maxY: Float): Offset =
    Offset((origin.x + delta.x).coerceIn(0f, maxX.coerceAtLeast(0f)),
        (origin.y + delta.y).coerceIn(0f, maxY.coerceAtLeast(0f)))
