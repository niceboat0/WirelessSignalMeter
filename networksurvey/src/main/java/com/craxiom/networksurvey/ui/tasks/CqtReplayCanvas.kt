package com.craxiom.networksurvey.ui.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.indoor.CqtReader
import com.craxiom.networksurvey.indoor.IndoorAnchor
import com.craxiom.networksurvey.indoor.IndoorSample
import com.craxiom.networksurvey.indoor.IndoorTrack
import com.craxiom.networksurvey.services.TaskReplayState
import com.craxiom.networksurvey.ui.decodeFloorImage
import com.craxiom.networksurvey.ui.indoor.IndoorCanvas
import com.craxiom.networksurvey.ui.indoor.IndoorPlanImage
import com.craxiom.networksurvey.ui.indoor.indoorContentBounds
import com.craxiom.networksurvey.ui.indoor.rememberIndoorCanvasState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Replay of the floor at the cursor on the shared [IndoorCanvas]. v1 marks (pixels only) and
 * v2 marks (world metres) both go through [CqtReader], so old recordings draw in metres too
 * (at the assumed scale when the floor never had one, which the scale bar says).
 */
@Composable
internal fun CqtReplayCanvas(state: TaskReplayState, modifier: Modifier = Modifier) {
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(state.floorImage) {
        image = state.floorImage?.let { withContext(Dispatchers.Default) { decodeFloorImage(it) } }
    }
    val floorJson = state.indoor?.first
    val marks = state.indoor?.second.orEmpty()
    val floor = remember(floorJson?.toString()) { floorJson?.let(CqtReader::floor) }
    val canvas = rememberIndoorCanvasState(state.taskId, floor?.floorId, floorJson?.optInt("revision"))
    val track = remember(marks, state.indoorSamples, floor) {
        val segment = floor?.floorId.orEmpty()
        val anchors = marks.mapNotNull { json ->
            val point = CqtReader.point(json)
            val x = floor?.worldX(point) ?: point.xM
            val y = floor?.worldY(point) ?: point.yM
            if (!x.isFinite() || !y.isFinite()) return@mapNotNull null
            IndoorAnchor(x, y, json.optLong("wall_time_ms"),
                json.optDouble("rsrp_dbm", Double.NaN).takeIf { it in -160.0..-20.0 },
                segment + ":" + json.optInt("floor_revision", floorJson?.optInt("revision", 1) ?: 1))
        }
        val samples = state.indoorSamples.mapNotNull { sample ->
            val rsrp = sample.optDouble("rsrp_dbm", Double.NaN)
            if (rsrp !in -160.0..-20.0) null else IndoorSample(sample.optLong("time_ms"), rsrp)
        }
        IndoorTrack.build(anchors, samples)
    }
    val plan = floor?.let { IndoorPlanImage(image, it.widthPx.toInt(), it.heightPx.toInt(), it.layer) }
    LaunchedEffect(track, image, canvas) {
        if (!canvas.touched) canvas.fit(indoorContentBounds(track, plan))
    }
    Column(modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(listOfNotNull(floorJson?.optString("building"), floorJson?.optString("floor_name"), "${marks.size} 个点")
            .filter { it.isNotBlank() && it != "null" }.joinToString(" · "), style = MaterialTheme.typography.titleSmall)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            IndoorCanvas(canvas, track, Modifier.matchParentSize(), plan = plan,
                scaleAssumed = floor?.scaleAssumed == true && (floor.file.isNotBlank() || floor.schema < 2))
            TextButton(onClick = { canvas.fit(indoorContentBounds(track, plan)) }, modifier = Modifier.align(Alignment.TopEnd)) {
                Text("适配")
            }
        }
    }
}
