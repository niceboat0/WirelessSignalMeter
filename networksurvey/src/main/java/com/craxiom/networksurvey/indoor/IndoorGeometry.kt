package com.craxiom.networksurvey.indoor

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/*
 * Plain geometry for the indoor (CQT) canvas. No Android types, so it is unit-tested on the JVM.
 *
 * World space is metres on one floor: x to the right, y downwards (the same direction as the
 * screen, so nothing is mirrored while drawing). The CU export flips y when it writes.
 */

/** Metres per plan pixel assumed for a floor that was never given a scale. 2048 px is then about 100 m. */
const val INDOOR_ASSUMED_M_PER_PX = 0.05

/** Camera zoom range in screen pixels per metre. The lower end shows several kilometres. */
const val INDOOR_MIN_PX_PER_M = 0.5f
const val INDOOR_MAX_PX_PER_M = 600f

/** Axis-aligned rectangle in world metres. */
data class WorldRect(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val width: Double get() = right - left
    val height: Double get() = bottom - top
    val isEmpty: Boolean get() = !(right > left && bottom > top)

    fun contains(x: Double, y: Double): Boolean = x in left..right && y in top..bottom

    fun union(other: WorldRect?): WorldRect = if (other == null) this else
        WorldRect(min(left, other.left), min(top, other.top), max(right, other.right), max(bottom, other.bottom))

    fun inflate(by: Double) = WorldRect(left - by, top - by, right + by, bottom + by)

    companion object {
        /** Bounds of finite points, or null when there are none. */
        fun around(xs: DoubleArray, ys: DoubleArray, count: Int = xs.size): WorldRect? {
            var l = Double.POSITIVE_INFINITY; var t = Double.POSITIVE_INFINITY
            var r = Double.NEGATIVE_INFINITY; var b = Double.NEGATIVE_INFINITY
            for (i in 0 until count) {
                val x = xs[i]; val y = ys[i]
                if (!x.isFinite() || !y.isFinite()) continue
                l = min(l, x); t = min(t, y); r = max(r, x); b = max(b, y)
            }
            return if (l.isFinite()) WorldRect(l, t, r, b) else null
        }
    }
}

/**
 * The view onto the world: [centerX]/[centerY] is the world point shown in the middle of the
 * view, [pxPerMeter] the zoom. Nothing clamps the centre, which is what makes the canvas
 * unbounded; only the zoom is kept in range.
 */
data class IndoorCamera(val centerX: Double = 0.0, val centerY: Double = 0.0, val pxPerMeter: Float = 20f) {

    fun toScreenX(worldX: Double, viewWidth: Float): Float = ((worldX - centerX) * pxPerMeter + viewWidth / 2f).toFloat()
    fun toScreenY(worldY: Double, viewHeight: Float): Float = ((worldY - centerY) * pxPerMeter + viewHeight / 2f).toFloat()
    fun toWorldX(screenX: Float, viewWidth: Float): Double = centerX + (screenX - viewWidth / 2f) / pxPerMeter.toDouble()
    fun toWorldY(screenY: Float, viewHeight: Float): Double = centerY + (screenY - viewHeight / 2f) / pxPerMeter.toDouble()

    /** Move the content by a screen-space drag of ([dx], [dy]) pixels. */
    fun panBy(dx: Float, dy: Float): IndoorCamera =
        copy(centerX = centerX - dx / pxPerMeter.toDouble(), centerY = centerY - dy / pxPerMeter.toDouble())

    /**
     * Zoom by [factor] around a screen point so the world point under it stays put
     * (a pinch keeps the content under the fingers).
     */
    fun zoomAbout(focusX: Float, focusY: Float, factor: Float, viewWidth: Float, viewHeight: Float): IndoorCamera {
        if (!factor.isFinite() || factor <= 0f) return this
        val next = (pxPerMeter * factor).coerceIn(INDOOR_MIN_PX_PER_M, INDOOR_MAX_PX_PER_M)
        val wx = toWorldX(focusX, viewWidth)
        val wy = toWorldY(focusY, viewHeight)
        return IndoorCamera(
            centerX = wx - (focusX - viewWidth / 2f) / next.toDouble(),
            centerY = wy - (focusY - viewHeight / 2f) / next.toDouble(),
            pxPerMeter = next,
        )
    }

    /** The world rectangle the view shows, grown by [marginPx] screen pixels on each side. */
    fun visible(viewWidth: Float, viewHeight: Float, marginPx: Float = 0f): WorldRect = WorldRect(
        toWorldX(-marginPx, viewWidth), toWorldY(-marginPx, viewHeight),
        toWorldX(viewWidth + marginPx, viewWidth), toWorldY(viewHeight + marginPx, viewHeight),
    )

    companion object {
        /**
         * A camera showing all of [bounds] inside the view with [paddingPx] free on each side.
         * A single point or an empty floor gets [fallbackPxPerMeter].
         */
        fun fit(bounds: WorldRect?, viewWidth: Float, viewHeight: Float, paddingPx: Float = 32f,
                fallbackPxPerMeter: Float = 20f): IndoorCamera {
            if (bounds == null) return IndoorCamera(pxPerMeter = fallbackPxPerMeter)
            val cx = (bounds.left + bounds.right) / 2
            val cy = (bounds.top + bounds.bottom) / 2
            val w = (viewWidth - 2 * paddingPx).coerceAtLeast(1f)
            val h = (viewHeight - 2 * paddingPx).coerceAtLeast(1f)
            val zoom = when {
                bounds.width <= 1e-9 && bounds.height <= 1e-9 -> fallbackPxPerMeter
                bounds.width <= 1e-9 -> (h / bounds.height).toFloat()
                bounds.height <= 1e-9 -> (w / bounds.width).toFloat()
                else -> min(w / bounds.width, h / bounds.height).toFloat()
            }
            return IndoorCamera(cx, cy, zoom.coerceIn(INDOOR_MIN_PX_PER_M, INDOOR_MAX_PX_PER_M))
        }
    }
}

/** One grid level: major lines every [majorM] metres, minor every [minorM], minor faded by [minorAlpha] (0..1). */
data class IndoorGrid(val majorM: Double, val minorM: Double, val minorAlpha: Float)

/** A scale bar [meters] long that is [lengthPx] on screen, labelled [label]. */
data class IndoorScaleBar(val meters: Double, val lengthPx: Float, val label: String)

object IndoorScale {
    /** The 1-2-5 step at or above [value] (value > 0). */
    fun niceStepAtLeast(value: Double): Double {
        require(value > 0 && value.isFinite())
        val exp = floor(log10(value))
        val base = 10.0.pow(exp)
        for (m in doubleArrayOf(1.0, 2.0, 5.0, 10.0)) {
            val step = m * base
            if (step >= value * (1 - 1e-9)) return step
        }
        return 10 * base
    }

    /**
     * Pick the grid for a zoom: the major spacing is the smallest 1-2-5 step whose screen
     * length is at least [minMajorPx]; minor lines are a fifth of it (or half, for a 2-step)
     * and fade out as they get closer than [minMinorPx].
     */
    fun grid(pxPerMeter: Float, minMajorPx: Float, minMinorPx: Float): IndoorGrid {
        val major = niceStepAtLeast((minMajorPx / pxPerMeter).toDouble())
        val mantissa = major / 10.0.pow(floor(log10(major)))
        val minor = if (abs(mantissa - 2.0) < 1e-6) major / 2 else major / 5
        val minorPx = minor * pxPerMeter
        val alpha = ((minorPx - minMinorPx) / minMinorPx).toFloat().coerceIn(0f, 1f)
        return IndoorGrid(major, minor, alpha)
    }

    /** The longest 1-2-5 length that fits in [maxPx] on screen. */
    fun scaleBar(pxPerMeter: Float, maxPx: Float): IndoorScaleBar {
        val raw = (maxPx / pxPerMeter).toDouble()
        var step = niceStepAtLeast(raw)
        if (step > raw * (1 + 1e-9)) {
            // Walk one 1-2-5 step down so the bar fits.
            val exp = floor(log10(step)); val base = 10.0.pow(exp); val m = step / base
            step = when {
                m > 4.99 -> 2 * base
                m > 1.99 -> base
                else -> 5 * base / 10
            }
        }
        return IndoorScaleBar(step, (step * pxPerMeter).toFloat(), formatMeters(step))
    }

    fun formatMeters(meters: Double): String = when {
        meters >= 1000 -> trim(meters / 1000) + " km"
        meters >= 1 -> trim(meters) + " m"
        else -> trim(meters * 100) + " cm"
    }

    private fun trim(value: Double): String {
        val rounded = Math.round(value * 100) / 100.0
        return if (rounded == floor(rounded)) rounded.toLong().toString() else rounded.toString()
    }

    /** The grid line positions (multiples of [step]) that fall inside [from]..[to]. Capped at [max] lines. */
    fun lines(from: Double, to: Double, step: Double, max: Int = 400): DoubleArray {
        if (!(step > 0) || !(to >= from)) return DoubleArray(0)
        val first = kotlin.math.ceil(from / step).toLong()
        val last = floor(to / step).toLong()
        val count = (last - first + 1).coerceIn(0, max.toLong()).toInt()
        return DoubleArray(count) { (first + it) * step }
    }
}

/**
 * Placement of the floor-plan image in the world: image pixel (0,0) sits at
 * ([originXM], [originYM]) and one image pixel is [metersPerPixel] metres. [calibrated] is
 * true once the scale is real (typed in or two-point calibrated) rather than assumed.
 * Rotation is not supported yet.
 */
data class IndoorPlanLayer(
    val originXM: Double = 0.0,
    val originYM: Double = 0.0,
    val metersPerPixel: Double = INDOOR_ASSUMED_M_PER_PX,
    val calibrated: Boolean = false,
    val opacity: Float = 0.7f,
    val visible: Boolean = true,
    val locked: Boolean = false,
) {
    fun worldX(px: Double): Double = originXM + px * metersPerPixel
    fun worldY(py: Double): Double = originYM + py * metersPerPixel
    fun imageX(worldX: Double): Double = (worldX - originXM) / metersPerPixel
    fun imageY(worldY: Double): Double = (worldY - originYM) / metersPerPixel

    fun bounds(widthPx: Int, heightPx: Int): WorldRect =
        WorldRect(originXM, originYM, worldX(widthPx.toDouble()), worldY(heightPx.toDouble()))

    /** Move the image by a world offset (alignment drag). */
    fun movedBy(dxM: Double, dyM: Double) = copy(originXM = originXM + dxM, originYM = originYM + dyM)

    /**
     * Scale the image by [factor] around a fixed world point (alignment pinch). A calibrated
     * image keeps its scale; only [calibrate] changes it.
     */
    fun scaledAbout(worldX: Double, worldY: Double, factor: Double): IndoorPlanLayer {
        if (calibrated || !factor.isFinite() || factor <= 0) return this
        val next = (metersPerPixel * factor).coerceIn(1e-4, 10.0)
        val k = next / metersPerPixel
        return copy(originXM = worldX + (originXM - worldX) * k, originYM = worldY + (originYM - worldY) * k, metersPerPixel = next)
    }

    /**
     * Two-point calibration: image pixels A and B are [meters] apart in reality. The new scale
     * keeps A where it is in the world. Returns null for coincident points or a bad distance.
     */
    fun calibrate(ax: Double, ay: Double, bx: Double, by: Double, meters: Double): IndoorPlanLayer? {
        val px = hypot(bx - ax, by - ay)
        if (!(px > 0.5) || !meters.isFinite() || meters <= 0) return null
        val scale = meters / px
        val anchorX = worldX(ax); val anchorY = worldY(ay)
        return copy(originXM = anchorX - ax * scale, originYM = anchorY - ay * scale, metersPerPixel = scale, calibrated = true)
    }
}

/**
 * Uniform-bucket spatial index over points in world metres. Each frame asks only for the
 * buckets the view overlaps, so pan and zoom cost what is on screen, not what was recorded.
 */
class IndoorSpatialIndex(xs: DoubleArray, ys: DoubleArray, val cellM: Double = 4.0) {
    private val buckets = HashMap<Long, IntArrayList>()
    val size: Int = xs.size

    init {
        require(xs.size == ys.size && cellM > 0)
        for (i in xs.indices) {
            val x = xs[i]; val y = ys[i]
            if (!x.isFinite() || !y.isFinite()) continue
            buckets.getOrPut(key(cell(x), cell(y))) { IntArrayList() }.add(i)
        }
    }

    private fun cell(v: Double): Int = floor(v / cellM).toLong().coerceIn(-(1L shl 30), 1L shl 30).toInt()
    private fun key(cx: Int, cy: Int): Long = (cx.toLong() shl 32) or (cy.toLong() and 0xffffffffL)

    /** Call [visit] with each indexed point in buckets that overlap [rect] (a superset of the points inside). */
    fun query(rect: WorldRect, visit: (Int) -> Unit) = queryCells(rect) { list -> for (i in 0 until list.size) visit(list[i]) }

    private fun queryCells(rect: WorldRect, visit: (IntArrayList) -> Unit) {
        if (rect.isEmpty && !(rect.width == 0.0 && rect.height == 0.0)) return
        val x0 = cell(rect.left); val x1 = cell(rect.right)
        val y0 = cell(rect.top); val y1 = cell(rect.bottom)
        val span = (x1.toLong() - x0 + 1) * (y1.toLong() - y0 + 1)
        if (span > buckets.size * 2L) {
            // Zoomed far out: walking the buckets is cheaper than walking the cells.
            for ((k, list) in buckets) {
                val cx = (k shr 32).toInt(); val cy = k.toInt()
                if (cx in x0..x1 && cy in y0..y1) visit(list)
            }
        } else {
            for (cx in x0..x1) for (cy in y0..y1) buckets[key(cx, cy)]?.let(visit)
        }
    }

    /** Index of the point nearest ([x], [y]) within [radiusM], or -1. */
    fun nearest(xs: DoubleArray, ys: DoubleArray, x: Double, y: Double, radiusM: Double): Int {
        var best = -1; var bestD = radiusM * radiusM
        query(WorldRect(x - radiusM, y - radiusM, x + radiusM, y + radiusM)) { i ->
            val dx = xs[i] - x; val dy = ys[i] - y; val d = dx * dx + dy * dy
            if (d <= bestD) { bestD = d; best = i }
        }
        return best
    }
}

/** Growable int list without boxing. */
class IntArrayList {
    private var data = IntArray(8)
    var size = 0
        private set
    fun add(v: Int) { if (size == data.size) data = data.copyOf(size * 2); data[size++] = v }
    operator fun get(i: Int): Int = data[i]
}
