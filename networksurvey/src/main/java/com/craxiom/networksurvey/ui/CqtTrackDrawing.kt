package com.craxiom.networksurvey.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.ui.rootdiag.CanvasFit
import com.craxiom.networksurvey.util.SignalGrade
import kotlin.math.roundToInt

internal data class CqtTrackVertex(val x: Double, val y: Double, val rsrpDbm: Double?)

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
        drawCircle(Color.White, 11.dp.toPx(), position)
        drawCircle(Color(cqtRsrpColor(point.rsrpDbm)), 9.dp.toPx(), position)
        drawContext.canvas.nativeCanvas.drawText("${index + 1}", position.x,
            position.y - (label.ascent() + label.descent()) / 2, label)
    }
}
