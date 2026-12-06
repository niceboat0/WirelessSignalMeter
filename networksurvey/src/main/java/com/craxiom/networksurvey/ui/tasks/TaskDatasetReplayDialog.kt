package com.craxiom.networksurvey.ui.tasks

import android.text.format.DateFormat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NavigateBefore
import androidx.compose.material.icons.automirrored.rounded.NavigateNext
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.services.TaskDatasetReplay
import com.craxiom.networksurvey.services.TaskReplayRow
import com.craxiom.networksurvey.ui.common.AppDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.craxiom.networksurvey.ui.rootdiag.fitContent
import com.craxiom.networksurvey.ui.decodeFloorImage
import top.yukonga.miuix.kmp.basic.Slider

@Composable
internal fun TaskDatasetReplayDialog(replay: TaskDatasetReplay, initialTime: Long? = null,
                                     onTimeChanged: (Long) -> Unit = {}, onDismiss: () -> Unit) {
    var time by remember(replay) { mutableLongStateOf((initialTime ?: replay.startTime).coerceIn(replay.startTime, replay.endTime.coerceAtLeast(replay.startTime))) }
    var category by remember { mutableStateOf("all") }
    var cursor by remember { mutableStateOf(replay.startTime to 0L) }
    var previous by remember { mutableStateOf<List<Pair<Long, Long>>>(emptyList()) }
    var rows by remember { mutableStateOf<List<TaskReplayRow>>(emptyList()) }
    var snapshots by remember { mutableStateOf<List<TaskReplayRow>>(emptyList()) }
    var position by remember { mutableStateOf<JSONObject?>(null) }
    var indoor by remember { mutableStateOf<Pair<JSONObject, List<JSONObject>>?>(null) }
    var floorImage by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var detail by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var execution by remember(replay) { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(replay) {
        try { execution = withContext(Dispatchers.IO) { replay.execution } }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { error = "测试结果不可读" }
    }
    LaunchedEffect(time) { onTimeChanged(time) }
    LaunchedEffect(replay, cursor, category, time) {
        loading = true
        try {
            val result = withContext(Dispatchers.IO) {
                Triple(replay.page(cursor.first, category, cursor.second), replay.positionAt(time), replay.indoorAt(time))
            }
            rows = result.first; position = result.second; indoor = result.third
            snapshots = withContext(Dispatchers.IO) { replay.parametersAt(time) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { error = "无法读取任务数据" }
        finally { loading = false }
    }
    LaunchedEffect(replay, indoor) {
        val floor = indoor?.first
        try {
            floorImage = if (floor == null) null else withContext(Dispatchers.IO) {
                replay.indoorImage(floor)?.let(::decodeFloorImage)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { floorImage = null; error = "底图不可读" }
    }
    AppDialog(true, replay.source.task.optString("name", "任务数据回放"), onDismiss, "关闭", onDismiss,
        scrollContent = false) {
        Column(Modifier.fillMaxWidth().heightIn(max = 620.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(DateFormat.format("MM-dd HH:mm:ss", time).toString(), Modifier.weight(1f))
                TextButton(onClick = { detail = execution ?: replay.source.task }) { Text("测试结果") }
            }
            Slider(value = (time - replay.startTime).toFloat(), onValueChange = {
                time = replay.startTime + it.toLong(); cursor = time to 0L; previous = emptyList()
            }, valueRange = 0f..(replay.endTime - replay.startTime).coerceAtLeast(1).toFloat())
            if (indoor != null) {
                val (floor, points) = indoor!!
                Text(listOfNotNull(floor.optString("building").takeIf(String::isNotBlank),
                    floor.optString("floor_name").takeIf(String::isNotBlank), "${points.size} 点").joinToString(" · "))
                Canvas(Modifier.fillMaxWidth().height(100.dp)) {
                    val width = floor.optDouble("width_px", 1000.0).coerceAtLeast(1.0)
                    val height = floor.optDouble("height_px", 1000.0).coerceAtLeast(1.0)
                    val fit = fitContent(size.width, size.height, width.toFloat(), height.toFloat())
                    if (fit != null && floorImage != null) drawImage(floorImage!!, dstOffset =
                        androidx.compose.ui.unit.IntOffset(fit.left.toInt(), fit.top.toInt()),
                        dstSize = androidx.compose.ui.unit.IntSize(fit.width.toInt().coerceAtLeast(1),
                            fit.height.toInt().coerceAtLeast(1)))
                    points.forEachIndexed { index, point ->
                        val left = fit?.left ?: 0f; val top = fit?.top ?: 0f
                        val drawWidth = fit?.width ?: size.width; val drawHeight = fit?.height ?: size.height
                        val at = Offset(left + (point.optDouble("x_px") / width * drawWidth).toFloat(),
                            top + (point.optDouble("y_px") / height * drawHeight).toFloat())
                        if (index > 0) {
                            val prior = points[index - 1]
                            drawLine(Color.Gray, Offset(left + (prior.optDouble("x_px") / width * drawWidth).toFloat(),
                                top + (prior.optDouble("y_px") / height * drawHeight).toFloat()), at, 2f)
                        }
                        drawCircle(Color(0xff1976d2), 5.dp.toPx(), at)
                    }
                }
            }
            position?.let { point ->
                Text("${point.optDouble("latitude")} / ${point.optDouble("longitude")} · ${point.optString("rat")} " +
                    "${point.opt("rsrp_dbm") ?: "-"} dBm")
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("all" to "全部", "parameters" to "参数", "signaling" to "信令", "events" to "事件",
                    "positions" to "轨迹", "indoor" to "室内").forEach { (key, label) ->
                    FilterChip(category == key, { category = key; cursor = time to 0L; previous = emptyList() }, { Text(label) })
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            LazyColumn(Modifier.weight(1f, fill = false).heightIn(min = 100.dp, max = 300.dp)) {
                items(if (category == "parameters") snapshots else rows, key = { it.id }) { row ->
                    val value = row.data
                    Column(Modifier.fillMaxWidth().clickable { time = row.time; detail = value }.padding(vertical = 8.dp)) {
                        Text("${DateFormat.format("HH:mm:ss.SSS", row.time)} · ${value.optString("type")}", style = MaterialTheme.typography.labelMedium)
                        Text(value.optString("title").ifBlank { value.optString("msg").ifBlank {
                            listOf(value.optString("rat"), value.optString("event"), value.optString("state"),
                                value.optString("method")).filter(String::isNotBlank).joinToString(" · ")
                        } }.ifBlank {
                            listOf("rat", "sim", "pci", "arfcn", "rsrp", "rsrq", "sinr", "mbps")
                                .filter(value::has).joinToString(" · ") { "$it ${value.opt(it)}" }.ifBlank { row.category }
                        }, maxLines = 2)
                    }
                    HorizontalDivider()
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton(enabled = previous.isNotEmpty() && !loading, onClick = {
                    cursor = previous.last(); previous = previous.dropLast(1)
                }) { Icon(Icons.AutoMirrored.Rounded.NavigateBefore, "上一页") }
                IconButton(enabled = category != "parameters" && rows.size == 100 && !loading, onClick = {
                    previous += cursor; cursor = rows.last().time to rows.last().id
                }) { Icon(Icons.AutoMirrored.Rounded.NavigateNext, "下一页") }
            }
        }
    }
    detail?.let { value -> AppDialog(true, value.optString("title").ifBlank { value.optString("type", "详情") },
        { detail = null }, "关闭", { detail = null }) { Text(value.toString(2)) } }
}
