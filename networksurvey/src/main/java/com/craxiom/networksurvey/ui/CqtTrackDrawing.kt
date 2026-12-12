package com.craxiom.networksurvey.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import com.craxiom.networksurvey.ui.rootdiag.CqtViewport
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.ui.rootdiag.CanvasFit
import com.craxiom.networksurvey.util.SignalGrade
import kotlin.math.roundToInt

internal data class CqtTrackVertex(val x: Double, val y: Double, val rsrpDbm: Double?)

internal fun Modifier.cqtGestures(viewport: MutableState<CqtViewport>) = clipToBounds().pointerInput(viewport) {
    detectTransformGestures { focus, pan, zoom, _ ->
        viewport.value = viewport.value.transform(focus.x, focus.y, pan.x, pan.y, zoom,
            size.width.toFloat(), size.height.toFloat())
    }
}

internal fun cqtRsrpColor(rsrpDbm: Double?): Int =
    if (rsrpDbm != null && rsrpDbm in -160.0..-20.0) {
        android.graphics.Color.parseColor(SignalGrade.hexOf(SignalGrade.fromRsrp(rsrpDbm.roundToInt())))
    } else 0xFF9E9E9E.toInt()

/** Each segment takes its destination point's measured RSRP; missing samples stay neutral. */
internal fun DrawScope.drawCqtTrack(points: List<CqtTrackVertex>, fit: CanvasFit, width: Double, height: Double) {
    fun at(point: CqtTrackVertex) = Offset(
        fit.left + (point.x / width * fit.width).toFloat(),
        fit.top + (point.y / height * fit.height).toFloat(),
    )
    var previous: Offset? = null
    for (point in points) {
        if (point.x !in 0.0..width || point.y !in 0.0..height) { previous = null; continue }
        val position = at(point)
        previous?.let {
            drawLine(Color(cqtRsrpColor(point.rsrpDbm)), it, position, 4.dp.toPx(), StrokeCap.Round)
        }
        previous = position
    }
    val label = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textAlign = android.graphics.Paint.Align.CENTER
        textSize = 11.dp.toPx()
    }
    points.forEachIndexed { index, point ->
        if (point.x !in 0.0..width || point.y !in 0.0..height) return@forEachIndexed
        val position = at(point)
        if (position.x !in -40f..size.width + 40f || position.y !in -40f..size.height + 40f) return@forEachIndexed
        drawCircle(Color.White, 11.dp.toPx(), position)
        drawCircle(Color(cqtRsrpColor(point.rsrpDbm)), 9.dp.toPx(), position)
        drawContext.canvas.nativeCanvas.drawText("${index + 1}", position.x,
            position.y - (label.ascent() + label.descent()) / 2, label)
        point.rsrpDbm?.takeIf { it in -160.0..-20.0 }?.let { value ->
            val text = value.roundToInt().toString()
            val half = label.measureText(text) / 2 + 4.dp.toPx()
            val x = position.x.coerceIn(half, maxOf(half, size.width - half))
            val y = position.y + (if (position.y < 32.dp.toPx()) 22.dp else (-22).dp).toPx()
            drawRoundRect(Color(0xDA202124), Offset(x - half, y - 8.dp.toPx()),
                androidx.compose.ui.geometry.Size(2 * half, 16.dp.toPx()), androidx.compose.ui.geometry.CornerRadius(4.dp.toPx()))
            drawContext.canvas.nativeCanvas.drawText(text, x, y - (label.ascent() + label.descent()) / 2, label)
        }
    }
}
