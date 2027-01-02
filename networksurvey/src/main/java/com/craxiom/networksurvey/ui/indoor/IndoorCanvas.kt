package com.craxiom.networksurvey.ui.indoor

import android.graphics.Paint
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.indoor.IndoorCamera
import com.craxiom.networksurvey.indoor.IndoorPlanLayer
import com.craxiom.networksurvey.indoor.IndoorScale
import com.craxiom.networksurvey.indoor.IndoorTrack
import com.craxiom.networksurvey.indoor.WorldRect
import com.craxiom.networksurvey.ui.cqtRsrpColor
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Camera and view size of one [IndoorCanvas]. The camera lives in snapshot state read only
 * in the draw phase, so panning redraws without recomposing the page.
 */
@Stable
class IndoorCanvasState(camera: IndoorCamera) {
    var camera by mutableStateOf(camera)
    /** False until the user pans or zooms; until then the canvas keeps fitting new content. */
    var touched by mutableStateOf(false)
    internal var viewWidth = 0f
    internal var viewHeight = 0f
    internal var flingJob: Job? = null
    /** A fit asked for before the first layout, applied once the size is known. */
    private var pendingFit: WorldRect? = null
    private var hasPendingFit = false

    internal fun onSize(width: Float, height: Float) {
        val first = viewWidth <= 0f
        viewWidth = width; viewHeight = height
        if (first && hasPendingFit) { hasPendingFit = false; fit(pendingFit) }
    }

    /** Screen point -> world metres, or null before the first layout. */
    fun toWorld(x: Float, y: Float): Pair<Double, Double>? =
        if (viewWidth <= 0f) null else camera.toWorldX(x, viewWidth) to camera.toWorldY(y, viewHeight)

    /** Fit [bounds] (or the default view when null). Cancels a running fling. */
    fun fit(bounds: WorldRect?, paddingPx: Float = 48f) {
        flingJob?.cancel()
        if (viewWidth <= 0f) { pendingFit = bounds; hasPendingFit = true; return }
        camera = IndoorCamera.fit(bounds, viewWidth, viewHeight, paddingPx)
        touched = false
    }

    fun zoomBy(factor: Float) {
        flingJob?.cancel()
        camera = camera.zoomAbout(viewWidth / 2f, viewHeight / 2f, factor, viewWidth, viewHeight)
        touched = true
    }

    companion object {
        /** Keeps centre and zoom across rotation and process death. */
        val Saver: Saver<IndoorCanvasState, List<Any>> = Saver(
            save = { listOf(it.camera.centerX, it.camera.centerY, it.camera.pxPerMeter, it.touched) },
            restore = {
                IndoorCanvasState(IndoorCamera(it[0] as Double, it[1] as Double, it[2] as Float)).apply { touched = it[3] as Boolean }
            },
        )
    }
}

@Composable
fun rememberIndoorCanvasState(vararg keys: Any?): IndoorCanvasState =
    rememberSaveable(*keys, saver = IndoorCanvasState.Saver) { IndoorCanvasState(IndoorCamera()) }

/** The plan image as the canvas draws it. [image] null = no image layer (blank floor or not decoded yet). */
data class IndoorPlanImage(val image: ImageBitmap?, val widthPx: Int, val heightPx: Int, val layer: IndoorPlanLayer)

/**
 * The one indoor canvas, used by the live marking page and by replay: unbounded world metres,
 * pan / pinch with fling, a grid and scale bar that follow the zoom, an optional plan image
 * layer, and the track drawn in batches from a spatial index.
 *
 * Gestures: one finger pans, two fingers pinch-zoom around their centre, a fling keeps
 * gliding. A tap goes to [onTap] (world metres). When [doubleTapToFit] is set (replay, or any
 * page without tap-to-mark) a double tap fits everything; tap-to-mark pages leave it off so a
 * mark is placed at once instead of waiting out the double-tap window, and offer a fit button.
 * With [alignPlan] the gestures move / scale the plan image instead of the camera, reporting
 * each step to [onPlanPreview] and the finished gesture to [onPlanCommit].
 */
@Composable
fun IndoorCanvas(
    state: IndoorCanvasState,
    track: IndoorTrack,
    modifier: Modifier = Modifier,
    plan: IndoorPlanImage? = null,
    scaleAssumed: Boolean = false,
    onTap: ((Double, Double) -> Unit)? = null,
    doubleTapToFit: Boolean = onTap == null,
    alignPlan: Boolean = false,
    onPlanPreview: (IndoorPlanLayer) -> Unit = {},
    onPlanCommit: (IndoorPlanLayer) -> Unit = {},
    decorate: DrawScope.() -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val currentTap by rememberUpdatedState(onTap)
    val currentPlan by rememberUpdatedState(plan)
    val currentAlign by rememberUpdatedState(alignPlan)
    val currentPreview by rememberUpdatedState(onPlanPreview)
    val currentCommit by rememberUpdatedState(onPlanCommit)
    val currentTrack by rememberUpdatedState(track)
    val currentDoubleTap by rememberUpdatedState(doubleTapToFit)
    val colors = remember(track) { TrackColors(track) }
    val painter = remember { IndoorPainter() }
    val background = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerLowest
    val gridColor = androidx.compose.material3.MaterialTheme.colorScheme.outlineVariant
    val textColor = androidx.compose.material3.MaterialTheme.colorScheme.onSurface

    Canvas(
        modifier.clipToBounds()
            .onSizeChanged { state.onSize(it.width.toFloat(), it.height.toFloat()) }
            .pointerInput(state) {
            var lastTapTime = 0L
            var lastTap = Offset.Zero
            var hasLastTap = false
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                state.flingJob?.cancel()
                val velocity = VelocityTracker()
                velocity.addPosition(down.uptimeMillis, down.position)
                val slop = viewConfiguration.touchSlop
                var moved = false
                var multi = false
                var previousCentroid = down.position
                var previousSpan = 0f
                var previousCount = 1
                var workingLayer = currentPlan?.layer
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.isEmpty()) break
                    val centroid = Offset(pressed.map { it.position.x }.average().toFloat(), pressed.map { it.position.y }.average().toFloat())
                    val span = if (pressed.size > 1) pressed.map { (it.position - centroid).getDistance() }.average().toFloat() else 0f
                    if (pressed.size != previousCount) {
                        // A finger was added or lifted: restart the deltas so the content does not jump.
                        previousCentroid = centroid; previousSpan = span; previousCount = pressed.size
                        if (pressed.size > 1) multi = true
                        continue
                    }
                    val pan = centroid - previousCentroid
                    val zoom = if (previousSpan > 0f && span > 0f) span / previousSpan else 1f
                    if (!moved && (hypot((centroid - down.position).x, (centroid - down.position).y) > slop || multi)) moved = true
                    if (moved) {
                        val layer = workingLayer
                        if (currentAlign && layer != null && !layer.locked) {
                            val ppm = state.camera.pxPerMeter.toDouble()
                            var next = layer.movedBy(pan.x / ppm, pan.y / ppm)
                            if (zoom != 1f) {
                                val fx = state.camera.toWorldX(centroid.x, state.viewWidth)
                                val fy = state.camera.toWorldY(centroid.y, state.viewHeight)
                                next = next.scaledAbout(fx, fy, zoom.toDouble())
                            }
                            workingLayer = next
                            currentPreview(next)
                        } else {
                            var cam = state.camera.panBy(pan.x, pan.y)
                            if (zoom != 1f) cam = cam.zoomAbout(centroid.x, centroid.y, zoom, state.viewWidth, state.viewHeight)
                            state.camera = cam
                            state.touched = true
                        }
                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                    if (pressed.size == 1) velocity.addPosition(pressed[0].uptimeMillis, pressed[0].position)
                    previousCentroid = centroid; previousSpan = span
                }
                val layer = workingLayer
                if (moved && currentAlign && layer != null && layer != currentPlan?.layer) currentCommit(layer)
                if (!moved && !multi) {
                    val now = down.uptimeMillis
                    val isDouble = currentDoubleTap && now - lastTapTime < viewConfiguration.doubleTapTimeoutMillis &&
                        hasLastTap && (down.position - lastTap).getDistance() < slop * 4
                    if (isDouble) {
                        state.fit(indoorContentBounds(currentTrack, currentPlan))
                        lastTapTime = 0L; hasLastTap = false
                    } else {
                        lastTapTime = now; lastTap = down.position; hasLastTap = true
                        state.toWorld(down.position.x, down.position.y)?.let { (x, y) -> currentTap?.invoke(x, y) }
                    }
                } else if (moved && !multi && !currentAlign) {
                    // Fling: glide on with the release velocity and slow down exponentially.
                    val v = velocity.calculateVelocity()
                    val speed = hypot(v.x, v.y)
                    if (speed > 400f) {
                        state.flingJob = scope.launch {
                            var last = 0f
                            AnimationState(0f, speed).animateDecay(exponentialDecay(frictionMultiplier = 1.6f)) {
                                val delta = value - last; last = value
                                state.camera = state.camera.panBy(v.x / speed * delta, v.y / speed * delta)
                            }
                        }
                    }
                }
            }
        },
    ) {
        val camera = state.camera
        drawRect(background)
        painter.drawPlan(this, camera, currentPlan)
        painter.drawGrid(this, camera, gridColor.toArgb())
        painter.drawTrack(this, camera, track, colors)
        painter.drawScaleBar(this, camera, textColor.toArgb(), background.toArgb(), scaleAssumed)
        decorate()
    }
}

/** Colours of every mark and reading, resolved once per track instead of once per frame. */
internal class TrackColors(track: IndoorTrack) {
    val anchor = IntArray(track.anchorCount) { cqtRsrpColor(track.anchorRsrp[it].takeIf(Double::isFinite)) }
    val sample = IntArray(track.sampleCount) { cqtRsrpColor(track.sampleRsrp[it].takeIf(Double::isFinite)) }
}

/** Growable float buffer reused across frames. */
private class FloatBuffer {
    var data = FloatArray(256); var size = 0
    fun clear() { size = 0 }
    fun add(a: Float, b: Float) { ensure(2); data[size++] = a; data[size++] = b }
    fun add(a: Float, b: Float, c: Float, d: Float) { ensure(4); data[size++] = a; data[size++] = b; data[size++] = c; data[size++] = d }
    private fun ensure(n: Int) { if (size + n > data.size) data = data.copyOf(maxOf(data.size * 2, size + n)) }
}

/**
 * Draw routines with reused paints and buffers: grid lines, segments and reading dots go out
 * as one drawLines / drawPoints call per colour, and only what the camera sees is visited.
 */
internal class IndoorPainter {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val buckets = HashMap<Int, FloatBuffer>()
    private val scratch = FloatBuffer()

    private fun bucket(color: Int) = buckets.getOrPut(color) { FloatBuffer() }

    fun drawPlan(scope: DrawScope, camera: IndoorCamera, plan: IndoorPlanImage?) = with(scope) {
        val image = plan?.image ?: return
        if (!plan.layer.visible) return
        val r = plan.layer.bounds(plan.widthPx, plan.heightPx)
        val l = camera.toScreenX(r.left, size.width); val t = camera.toScreenY(r.top, size.height)
        val w = (r.width * camera.pxPerMeter).toFloat(); val h = (r.height * camera.pxPerMeter).toFloat()
        if (l > size.width || t > size.height || l + w < 0 || t + h < 0 || w < 1 || h < 1) return
        drawImage(image, dstOffset = IntOffset(l.roundToInt(), t.roundToInt()),
            dstSize = IntSize(w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1)),
            alpha = plan.layer.opacity.coerceIn(0f, 1f))
    }

    fun drawGrid(scope: DrawScope, camera: IndoorCamera, color: Int) = with(scope) {
        val grid = IndoorScale.grid(camera.pxPerMeter, 96.dp.toPx(), 12.dp.toPx())
        val view = camera.visible(size.width, size.height)
        val canvas = drawContext.canvas.nativeCanvas
        fun lines(step: Double, alpha: Int, width: Float) {
            scratch.clear()
            for (x in IndoorScale.lines(view.left, view.right, step)) {
                val sx = camera.toScreenX(x, size.width); scratch.add(sx, 0f, sx, size.height)
            }
            for (y in IndoorScale.lines(view.top, view.bottom, step)) {
                val sy = camera.toScreenY(y, size.height); scratch.add(0f, sy, size.width, sy)
            }
            line.color = color; line.alpha = alpha; line.strokeWidth = width; line.strokeCap = Paint.Cap.BUTT
            canvas.drawLines(scratch.data, 0, scratch.size, line)
            line.strokeCap = Paint.Cap.ROUND; line.alpha = 255
        }
        if (grid.minorAlpha > 0.02f) lines(grid.minorM, (grid.minorAlpha * 110).toInt(), 1f)
        lines(grid.majorM, 200, 1.5f)
        // The world origin, so a blank floor has a reference.
        val ox = camera.toScreenX(0.0, size.width); val oy = camera.toScreenY(0.0, size.height)
        if (ox in 0f..size.width || oy in 0f..size.height) {
            line.color = color; line.strokeWidth = 2.5f
            canvas.drawLine(ox, 0f, ox, size.height, line); canvas.drawLine(0f, oy, size.width, oy, line)
        }
    }

    fun drawTrack(scope: DrawScope, camera: IndoorCamera, track: IndoorTrack, colors: TrackColors) = with(scope) {
        if (track.anchorCount == 0) return
        val canvas = drawContext.canvas.nativeCanvas
        val margin = 24.dp.toPx()
        val view = camera.visible(size.width, size.height, margin)
        // Segments: white halo, dark edge, then each colour bucket in one call.
        buckets.values.forEach(FloatBuffer::clear); scratch.clear()
        for (i in 1 until track.anchorCount) {
            if (!track.connect[i]) continue
            val x0 = track.anchorX[i - 1]; val y0 = track.anchorY[i - 1]; val x1 = track.anchorX[i]; val y1 = track.anchorY[i]
            if (maxOf(x0, x1) < view.left || minOf(x0, x1) > view.right || maxOf(y0, y1) < view.top || minOf(y0, y1) > view.bottom) continue
            val a = camera.toScreenX(x0, size.width); val b = camera.toScreenY(y0, size.height)
            val c = camera.toScreenX(x1, size.width); val d = camera.toScreenY(y1, size.height)
            scratch.add(a, b, c, d); bucket(colors.anchor[i]).add(a, b, c, d)
        }
        line.color = 0xD0FFFFFF.toInt(); line.strokeWidth = 7.dp.toPx(); canvas.drawLines(scratch.data, 0, scratch.size, line)
        line.color = 0xCC202124.toInt(); line.strokeWidth = 5.dp.toPx(); canvas.drawLines(scratch.data, 0, scratch.size, line)
        line.strokeWidth = 3.dp.toPx()
        for ((color, buffer) in buckets) if (buffer.size > 0) { line.color = color; canvas.drawLines(buffer.data, 0, buffer.size, line) }

        // Readings: visible ones from the spatial index, one drawPoints per colour.
        buckets.values.forEach(FloatBuffer::clear); scratch.clear()
        val first = track.anchorCount
        track.index.query(view) { i ->
            if (i < first) return@query
            val x = track.allX[i]; val y = track.allY[i]
            if (!view.contains(x, y)) return@query
            val sx = camera.toScreenX(x, size.width); val sy = camera.toScreenY(y, size.height)
            scratch.add(sx, sy); bucket(colors.sample[i - first]).add(sx, sy)
        }
        dot.color = 0x590B0F12; dot.strokeWidth = 9.dp.toPx(); canvas.drawPoints(scratch.data, 0, scratch.size, dot)
        dot.strokeWidth = 7.dp.toPx()
        for ((color, buffer) in buckets) if (buffer.size > 0) { dot.color = color; canvas.drawPoints(buffer.data, 0, buffer.size, dot) }

        // Marks: numbered discs. Labels only while few enough are on screen to read.
        var visible = 0
        for (i in 0 until track.anchorCount) if (view.contains(track.anchorX[i], track.anchorY[i])) visible++
        val labels = visible <= 200
        val outer = 11.dp.toPx(); val inner = 9.dp.toPx()
        text.color = android.graphics.Color.WHITE; text.textSize = 11.dp.toPx()
        for (i in 0 until track.anchorCount) {
            val x = track.anchorX[i]; val y = track.anchorY[i]
            if (!view.contains(x, y)) continue
            val sx = camera.toScreenX(x, size.width); val sy = camera.toScreenY(y, size.height)
            fill.color = android.graphics.Color.WHITE; canvas.drawCircle(sx, sy, outer, fill)
            fill.color = colors.anchor[i]; canvas.drawCircle(sx, sy, inner, fill)
            if (labels) canvas.drawText("${i + 1}", sx, sy - (text.ascent() + text.descent()) / 2, text)
        }
    }

    fun drawScaleBar(scope: DrawScope, camera: IndoorCamera, color: Int, background: Int, assumed: Boolean) = with(scope) {
        val canvas = drawContext.canvas.nativeCanvas
        val bar = IndoorScale.scaleBar(camera.pxPerMeter, 120.dp.toPx())
        val x = 16.dp.toPx(); val y = size.height - 16.dp.toPx()
        val label = if (assumed) "${bar.label} · 比例尺未标定" else bar.label
        text.textSize = 11.dp.toPx(); text.textAlign = Paint.Align.LEFT
        val textWidth = text.measureText(label)
        fill.color = background; fill.alpha = 210
        canvas.drawRoundRect(x - 6.dp.toPx(), y - 24.dp.toPx(), x + maxOf(bar.lengthPx, textWidth) + 6.dp.toPx(), y + 6.dp.toPx(),
            4.dp.toPx(), 4.dp.toPx(), fill)
        fill.alpha = 255
        line.color = color; line.strokeWidth = 2.dp.toPx(); line.strokeCap = Paint.Cap.BUTT
        canvas.drawLine(x, y, x + bar.lengthPx, y, line)
        canvas.drawLine(x, y - 5.dp.toPx(), x, y + 1.dp.toPx(), line)
        canvas.drawLine(x + bar.lengthPx, y - 5.dp.toPx(), x + bar.lengthPx, y + 1.dp.toPx(), line)
        line.strokeCap = Paint.Cap.ROUND
        text.color = color
        canvas.drawText(label, x, y - 9.dp.toPx(), text)
        text.textAlign = Paint.Align.CENTER
    }
}

/** World bounds of a track plus, when an image is shown, the image. */
fun indoorContentBounds(track: IndoorTrack, plan: IndoorPlanImage?): WorldRect? {
    val image = plan?.takeIf { it.image != null && it.layer.visible }?.let { it.layer.bounds(it.widthPx, it.heightPx) }
    return track.bounds?.union(image) ?: image
}
