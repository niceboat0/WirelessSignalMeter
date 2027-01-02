package com.craxiom.networksurvey.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.indoor.IndoorAnchor
import com.craxiom.networksurvey.indoor.IndoorPlanLayer
import com.craxiom.networksurvey.indoor.IndoorSample
import com.craxiom.networksurvey.indoor.IndoorTrack
import com.craxiom.networksurvey.ui.indoor.IndoorCanvas
import com.craxiom.networksurvey.ui.indoor.IndoorPlanImage
import com.craxiom.networksurvey.ui.indoor.indoorContentBounds
import com.craxiom.networksurvey.ui.indoor.rememberIndoorCanvasState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import com.craxiom.networksurvey.db.SurveyTaskStore
import com.craxiom.networksurvey.ui.rootdiag.CQT_FLOOR_IMAGE_MAX_BYTES
import com.craxiom.networksurvey.ui.rootdiag.CQT_FLOOR_IMPORT_MAX_BYTES
import com.craxiom.networksurvey.ui.rootdiag.CQT_FLOOR_MAX_EDGE_PX
import com.craxiom.networksurvey.ui.rootdiag.floorPlanSampleSize
import com.craxiom.networksurvey.ui.rootdiag.readAtMost
import com.craxiom.networksurvey.ui.rootdiag.CqtCanvasPoint
import com.craxiom.networksurvey.ui.rootdiag.CqtFloorKind
import com.craxiom.networksurvey.ui.rootdiag.CqtFloorMarks
import com.craxiom.networksurvey.ui.rootdiag.CqtFloorPlan
import com.craxiom.networksurvey.ui.rootdiag.CqtFloorPlanLibrary
import com.craxiom.networksurvey.ui.rootdiag.StoredCqtFloor
import com.craxiom.networksurvey.ui.rootdiag.CqtSignalSample
import com.craxiom.networksurvey.ui.rootdiag.floorSourceName
import com.craxiom.networksurvey.ui.common.AppDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun CqtFloorPlanPanel(
    modifier: Modifier = Modifier,
    onShowReplay: () -> Unit = {},
    showReplayButton: Boolean = true,
    station: () -> Pair<com.craxiom.networksurvey.model.StationInfo, String>? = { null },
    signalSource: () -> String? = { null },
    signalSamples: () -> List<CqtSignalSample> = { emptyList() },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var taskId by remember { mutableStateOf<String?>(null) }
    var libraryFloor by remember { mutableStateOf(CqtFloorPlan.blank()) }
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var editFloor by remember { mutableStateOf(false) }
    var editLayer by remember { mutableStateOf(false) }
    var building by remember { mutableStateOf("") }
    var floorName by remember { mutableStateOf("") }
    var scale by remember { mutableStateOf("") }
    var writeBusy by remember { mutableStateOf(false) }
    /** Alignment: gestures move / scale the plan image instead of the view. */
    var aligning by remember { mutableStateOf(false) }
    /** Two-point calibration: image pixels picked so far. */
    var calibrating by remember { mutableStateOf(false) }
    var calibrationPoints by remember { mutableStateOf<List<Pair<Double, Double>>>(emptyList()) }
    var calibrationMeters by remember { mutableStateOf("") }
    /** Layer shown while a gesture or slider is still moving (not yet written). */
    var previewLayer by remember { mutableStateOf<IndoorPlanLayer?>(null) }
    val sessionActive by CqtFloorMarks.sessionActive.collectAsState()
    val sessionFloor by CqtFloorMarks.floor.collectAsState()
    val points by CqtFloorMarks.points.collectAsState()
    val floor = if (sessionActive) sessionFloor else libraryFloor
    val library = remember(context) { CqtFloorPlanLibrary(cqtFloorDirectory(context)) }
    val currentStation by androidx.compose.runtime.rememberUpdatedState(station)
    val currentSignalSource by androidx.compose.runtime.rememberUpdatedState(signalSource)
    val currentSamples by androidx.compose.runtime.rememberUpdatedState(signalSamples)
    val canvas = rememberIndoorCanvasState(taskId, floor.floorId)
    val samples = currentSamples()
    val floorPoints = remember(points, floor.floorId) { points.filter { it.floorId == floor.floorId } }
    val track = remember(floorPoints, samples) {
        IndoorTrack.build(
            floorPoints.mapNotNull { p ->
                val placed = p.placedOn(floor) ?: return@mapNotNull null
                IndoorAnchor(placed.xM, placed.yM, p.elapsedRealtimeMs, p.rsrpDbm, "${p.floorId}:${p.floorRevision}")
            },
            samples.map { IndoorSample(it.elapsedRealtimeMs, it.rsrpDbm) },
        )
    }
    val layer = previewLayer ?: floor.planLayer
    val plan = if (floor.kind == CqtFloorKind.IMAGE) IndoorPlanImage(bitmap, floor.widthPx, floor.heightPx, layer) else null

    LaunchedEffect(context) {
        val store = withContext(Dispatchers.IO) { SurveyTaskStore.get(context) }
        store.active.collect { task ->
            taskId = task?.id
            val stored = withContext(Dispatchers.IO) {
                if (task == null) StoredCqtFloor(CqtFloorPlan.blank(), null) else library.recall(task.id)
            }
            libraryFloor = stored.plan
            bitmap = stored.image?.let { decodeFloorImage(it) }
        }
    }
    // Until the user moves the view, keep the floor and every mark in sight.
    LaunchedEffect(track, bitmap, floor.floorId, floor.revision) {
        if (!canvas.touched) canvas.fit(indoorContentBounds(track, plan))
    }

    /**
     * Save a new plan placement: into the open recording as a `layer` row (marks stay put) and
     * into the task's library copy so the next recording starts aligned. A calibration on a
     * floor with no marks yet becomes the floor's own scale (a new floor revision), so the CU
     * export can use it; with marks already placed it only changes the image (see PR notes).
     */
    fun commitLayer(next: IndoorPlanLayer, calibration: Boolean = false) {
        val id = taskId ?: return
        writeBusy = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val current = if (CqtFloorMarks.sessionActive.value) CqtFloorMarks.floor.value else libraryFloor
                    val asFloorScale = calibration && next.calibrated &&
                        CqtFloorMarks.points.value.none { it.floorId == current.floorId }
                    val updated = if (asFloorScale) current.copy(metersPerPixel = next.metersPerPixel, layer = next,
                        revision = current.revision + 1) else current.copy(layer = next)
                    if (CqtFloorMarks.sessionActive.value) {
                        val ok = if (asFloorScale) CqtFloorMarks.replaceFloor(updated, library.recall(id).image)
                        else CqtFloorMarks.updateLayer(next)
                        if (!ok) throw java.io.IOException("layer")
                    }
                    library.saveMetadata(id, updated)
                    updated to (calibration && !asFloorScale)
                }
                libraryFloor = saved.first
                if (saved.second) Toast.makeText(context, "已标定图片。本楼层已有点，CU 导出仍按原比例尺处理；新开楼层后标定可用于导出。", Toast.LENGTH_LONG).show()
            } catch (_: java.io.IOException) {
                Toast.makeText(context, R.string.cqt_floor_image_failed, Toast.LENGTH_SHORT).show()
            } finally { previewLayer = null; writeBusy = false }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = taskId
        if (uri == null || id == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { importFloorPlan(context, library, id, uri) }
            }
            saved.onSuccess { (plan, image) ->
                libraryFloor = plan
                bitmap = image
                canvas.touched = false
            }.onFailure {
                val message = when {
                    it is IllegalArgumentException && it.message == "large" -> R.string.cqt_floor_image_large
                    else -> R.string.cqt_floor_image_failed
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    Column(modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { picker.launch(arrayOf("image/png", "image/jpeg", "image/webp")) }) {
                Text(stringResource(R.string.cqt_floor_import))
            }
            TextButton(onClick = {
                val id = taskId ?: return@TextButton
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        if (CqtFloorMarks.sessionActive.value &&
                            !CqtFloorMarks.replaceFloor(CqtFloorPlan.blank(), null)
                        ) {
                            false
                        } else {
                            if (!CqtFloorMarks.sessionActive.value) CqtFloorMarks.noteFloorEdited()
                            library.saveBlank(id)
                            true
                        }
                    }
                    if (!saved) {
                        Toast.makeText(context, R.string.cqt_floor_image_failed, Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    libraryFloor = CqtFloorPlan.blank()
                    bitmap = null
                    aligning = false; calibrating = false
                }
            }) { Text(stringResource(R.string.cqt_floor_blank)) }
            TextButton(enabled = sessionActive && points.isNotEmpty() && !writeBusy, onClick = {
                writeBusy = true
                scope.launch {
                    try { withContext(Dispatchers.IO) { CqtFloorMarks.undo() } }
                    catch (_: java.io.IOException) { Toast.makeText(context, R.string.cqt_floor_image_failed, Toast.LENGTH_SHORT).show() }
                    finally { writeBusy = false }
                }
            }) {
                Text(stringResource(R.string.cqt_floor_undo))
            }
            TextButton(onClick = { canvas.fit(indoorContentBounds(track, plan)) }) { Text("适配") }
            TextButton(onClick = { canvas.zoomBy(1.5f) }) { Text("放大") }
            TextButton(onClick = { canvas.zoomBy(1f / 1.5f) }) { Text("缩小") }
            if (floor.kind == CqtFloorKind.IMAGE) {
                TextButton(enabled = taskId != null && !writeBusy, onClick = { editLayer = true }) { Text("平面图") }
            }
            TextButton(enabled = taskId != null && !writeBusy, onClick = {
                building = floor.building; floorName = floor.floorName
                scale = if (floor.kind == CqtFloorKind.IMAGE) floor.metersPerPixel?.toString().orEmpty() else ""
                editFloor = true
            }) { Text("楼层") }
            if (showReplayButton) {
                TextButton(onClick = onShowReplay) { Text(stringResource(R.string.cqt_show_replay)) }
            }
        }
        val hint = when {
            calibrating -> when (calibrationPoints.size) {
                0 -> "两点标定：在平面图上点第一个点 A"
                1 -> "两点标定：再点第二个点 B"
                else -> "输入 A、B 之间的实际距离"
            }
            aligning -> if (layer.locked) "平面图已锁定，先在「平面图」里解锁再对齐" else
                "对齐平面图：拖动移动图片" + (if (layer.calibrated) "（已标定，不可缩放）" else "，双指缩放") + "。已打的点不随图片移动"
            else -> stringResource(if (sessionActive) R.string.cqt_floor_hint_live else R.string.cqt_floor_hint_idle)
        }
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cqt_floor_count, points.size), style = MaterialTheme.typography.labelMedium)
            if (aligning || calibrating) {
                TextButton(onClick = { aligning = false; calibrating = false; calibrationPoints = emptyList(); previewLayer = null }) {
                    Text("完成")
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            IndoorCanvas(
                canvas, track, Modifier.matchParentSize(), plan = plan,
                scaleAssumed = floor.scaleAssumed,
                alignPlan = aligning && !calibrating,
                onPlanPreview = { previewLayer = it },
                onPlanCommit = { commitLayer(it) },
                onTap = tap@{ worldX, worldY ->
                    if (calibrating) {
                        if (calibrationPoints.size < 2) calibrationPoints = calibrationPoints + (layer.imageX(worldX) to layer.imageY(worldY))
                        return@tap
                    }
                    if (!sessionActive || writeBusy || aligning) return@tap
                    val id = taskId ?: return@tap
                    val sample = currentStation()?.takeIf { it.first.rsrp in -160..-20 }
                    val station = sample?.first
                    val scaleNow = floor.frameMetersPerPixel
                    val point = CqtCanvasPoint(
                        xPx = worldX / scaleNow,
                        yPx = worldY / scaleNow,
                        canvasWidthPx = floor.widthPx,
                        canvasHeightPx = floor.heightPx,
                        elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                        wallTimeMs = System.currentTimeMillis(),
                        clockId = "",
                        taskId = id,
                        gnss = null,
                        rsrpDbm = station?.rsrp?.toDouble(), rat = station?.networkType,
                        rsrqDb = station?.rsrq?.takeIf { it in -45..10 },
                        sinrDb = station?.sinr?.takeIf { it in -40..50 },
                        signalSource = sample?.second ?: currentSignalSource(),
                        xM = worldX, yM = worldY,
                    )
                    writeBusy = true
                    scope.launch {
                        try { withContext(Dispatchers.IO) { CqtFloorMarks.mark(point) } }
                        catch (_: java.io.IOException) { Toast.makeText(context, R.string.cqt_floor_image_failed, Toast.LENGTH_SHORT).show() }
                        finally { writeBusy = false }
                    }
                },
            )
        }
    }
    if (calibrating && calibrationPoints.size == 2) AppDialog(true, "两点标定", {
        calibrationPoints = emptyList()
    }, "标定", {
        val meters = calibrationMeters.trim().toDoubleOrNull() ?: return@AppDialog
        val (a, b) = calibrationPoints
        val next = layer.calibrate(a.first, a.second, b.first, b.second, meters) ?: return@AppDialog
        calibrating = false; calibrationPoints = emptyList()
        commitLayer(next, calibration = true)
    }, dismissText = "重选", confirmEnabled = !writeBusy && (calibrationMeters.trim().toDoubleOrNull() ?: 0.0) > 0) {
        Text("A、B 在图上相距 %.0f 像素".format(java.util.Locale.US,
            kotlin.math.hypot(calibrationPoints[1].first - calibrationPoints[0].first, calibrationPoints[1].second - calibrationPoints[0].second)),
            style = MaterialTheme.typography.bodySmall)
        androidx.compose.material3.OutlinedTextField(calibrationMeters, { calibrationMeters = it }, label = { Text("实际距离（米）") })
    }
    if (editLayer) AppDialog(true, "平面图", { editLayer = false }, "关闭", { editLayer = false }) {
        Text("透明度 ${(layer.opacity * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
        Slider(layer.opacity, { previewLayer = layer.copy(opacity = it) }, valueRange = 0.1f..1f,
            onValueChangeFinished = { previewLayer?.let { commitLayer(it) } })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("显示平面图", Modifier.weight(1f))
            Switch(layer.visible, { commitLayer(layer.copy(visible = it)) }, enabled = !writeBusy)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("锁定位置", Modifier.weight(1f))
            Switch(layer.locked, { commitLayer(layer.copy(locked = it)); if (it) aligning = false }, enabled = !writeBusy)
        }
        Text(if (layer.calibrated) "比例尺：%.4f 米/像素".format(java.util.Locale.US, layer.metersPerPixel) else "比例尺未标定（按 0.05 米/像素假设显示）",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = !layer.locked, onClick = { editLayer = false; calibrating = false; aligning = true }) { Text("拖动对齐") }
            TextButton(enabled = !layer.locked, onClick = {
                editLayer = false; aligning = false; calibrating = true; calibrationPoints = emptyList(); calibrationMeters = ""
            }) { Text("两点标定") }
        }
    }
    if (editFloor) AppDialog(true, "楼层", { editFloor = false }, "保存", {
        val id = taskId ?: return@AppDialog
        val meters = scale.trim().takeIf(String::isNotBlank)?.toDoubleOrNull()
        if (scale.isNotBlank() && (meters == null || !meters.isFinite() || meters <= 0)) return@AppDialog
        val isImage = floor.kind == CqtFloorKind.IMAGE
        // A blank floor is metres already; only an image takes a typed scale.
        val nextScale = if (isImage) meters else floor.metersPerPixel
        val nextLayer = if (isImage && meters != null && meters != floor.metersPerPixel)
            floor.planLayer.copy(metersPerPixel = meters, calibrated = true) else floor.layer
        val next = floor.copy(building = building.trim().take(80), floorName = floorName.trim().take(80),
            metersPerPixel = nextScale, layer = nextLayer, revision = floor.revision + 1,
            floorId = if (floor.floorName != floorName.trim()) java.util.UUID.randomUUID().toString() else floor.floorId)
        writeBusy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val image = library.recall(id).image
                    if (CqtFloorMarks.sessionActive.value && !CqtFloorMarks.replaceFloor(next, image))
                        throw java.io.IOException("Unable to change floor")
                    library.saveMetadata(id, next)
                }
                libraryFloor = next; editFloor = false
            } catch (_: java.io.IOException) { Toast.makeText(context, R.string.cqt_floor_image_failed, Toast.LENGTH_SHORT).show() }
            finally { writeBusy = false }
        }
    }, dismissText = "取消", confirmEnabled = !writeBusy) {
        androidx.compose.material3.OutlinedTextField(building, { building = it }, label = { Text("楼宇") })
        androidx.compose.material3.OutlinedTextField(floorName, { floorName = it }, label = { Text("楼层") })
        if (floor.kind == CqtFloorKind.IMAGE) {
            androidx.compose.material3.OutlinedTextField(scale, { scale = it }, label = { Text("米 / 像素（可选）") })
        }
        Text("换楼层会开始新的一层；画布本身没有边界，空白画布按米绘制。", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun cqtFloorDirectory(context: android.content.Context): File =
    File(context.applicationContext.noBackupFilesDir, "qmdl/floor-plans")

private fun importFloorPlan(
    context: android.content.Context,
    library: CqtFloorPlanLibrary,
    taskId: String,
    uri: Uri,
): Pair<CqtFloorPlan, ImageBitmap?> {
    val stream = context.contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("image")
    val raw = stream.use { readAtMost(it, CQT_FLOOR_IMPORT_MAX_BYTES) } ?: throw IllegalArgumentException("large")
    val image = decodeFloorImage(raw) ?: throw IllegalArgumentException("image")
    val bytes = encodeFloorImage(image)
    val plan = CqtFloorPlan(
        CqtFloorKind.IMAGE,
        image.width,
        image.height,
        floorSourceName(displayName(context, uri)),
        floorId = java.util.UUID.randomUUID().toString(),
    )
    if (CqtFloorMarks.sessionActive.value) {
        if (!CqtFloorMarks.replaceFloor(plan, bytes)) throw java.io.IOException("floor")
    } else {
        CqtFloorMarks.noteFloorEdited()
    }
    library.saveImage(taskId, plan.sourceName, plan.widthPx, plan.heightPx, bytes)
    library.saveMetadata(taskId, plan)
    return plan to image
}

private fun displayName(context: android.content.Context, uri: Uri): String? =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

internal fun decodeFloorImage(bytes: ByteArray): ImageBitmap? {
    if (bytes.isEmpty() || bytes.size > CQT_FLOOR_IMPORT_MAX_BYTES) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val sample = floorPlanSampleSize(bounds.outWidth, bounds.outHeight, CQT_FLOOR_MAX_EDGE_PX)
    val options = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    if (decoded.width <= CQT_FLOOR_MAX_EDGE_PX && decoded.height <= CQT_FLOOR_MAX_EDGE_PX) {
        return decoded.asImageBitmap()
    }
    // inSampleSize can round up. Do not scale a bitmap that is still a full-resolution photo.
    if (decoded.width > CQT_FLOOR_MAX_EDGE_PX * 2 || decoded.height > CQT_FLOOR_MAX_EDGE_PX * 2) {
        decoded.recycle()
        return null
    }
    val scale = CQT_FLOOR_MAX_EDGE_PX.toFloat() / maxOf(decoded.width, decoded.height)
    val scaled = Bitmap.createScaledBitmap(
        decoded,
        (decoded.width * scale).toInt().coerceAtLeast(1),
        (decoded.height * scale).toInt().coerceAtLeast(1),
        true,
    )
    if (scaled != decoded) decoded.recycle()
    return scaled.asImageBitmap()
}

private fun encodeFloorImage(image: ImageBitmap): ByteArray {
    val stream = java.io.ByteArrayOutputStream()
    if (!image.asAndroidBitmap().compress(Bitmap.CompressFormat.JPEG, 80, stream)) {
        throw IllegalArgumentException("image")
    }
    val bytes = stream.toByteArray()
    if (bytes.isEmpty() || bytes.size > CQT_FLOOR_IMAGE_MAX_BYTES) throw IllegalArgumentException("large")
    return bytes
}
