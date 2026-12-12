package com.craxiom.networksurvey.ui.tasks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.services.TaskReplayState
import com.craxiom.networksurvey.ui.decodeFloorImage
import com.craxiom.networksurvey.ui.CqtTrackVertex
import com.craxiom.networksurvey.ui.drawCqtTrack
import com.craxiom.networksurvey.ui.rootdiag.CqtViewport
import com.craxiom.networksurvey.ui.cqtGestures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun CqtReplayCanvas(state: TaskReplayState, modifier: Modifier = Modifier) {
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(state.floorImage) {
        image = state.floorImage?.let { withContext(Dispatchers.Default) { decodeFloorImage(it) } }
    }
    val floor = state.indoor?.first
    val marks = state.indoor?.second.orEmpty()
    val viewport = remember(state.taskId, floor?.optString("floor_id"), floor?.optInt("revision")) {
        mutableStateOf(CqtViewport())
    }
    val track = remember(marks) {
        marks.map { CqtTrackVertex(it.optDouble("x_px"), it.optDouble("y_px"),
            it.optDouble("rsrp_dbm").takeIf { rsrp -> rsrp in -160.0..-20.0 }) }
    }
    val colors = MaterialTheme.colorScheme
    Column(modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(listOfNotNull(floor?.optString("building"), floor?.optString("floor_name"), "${marks.size} 个点")
            .filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.titleSmall)
        Canvas(Modifier.fillMaxWidth().weight(1f).cqtGestures(viewport)) {
            val width = floor?.optDouble("width_px", 1000.0)?.toFloat() ?: 1000f
            val height = floor?.optDouble("height_px", 1000.0)?.toFloat() ?: 1000f
            val fit = viewport.value.fit(size.width, size.height, width, height) ?: return@Canvas
            drawRect(colors.surfaceContainerHigh, Offset(fit.left, fit.top), Size(fit.width, fit.height))
            image?.let {
                drawImage(it, dstOffset = IntOffset(fit.left.toInt(), fit.top.toInt()),
                    dstSize = IntSize(fit.width.toInt().coerceAtLeast(1), fit.height.toInt().coerceAtLeast(1)))
            }
            drawCqtTrack(track, fit, width.toDouble(), height.toDouble())
        }
    }
}
