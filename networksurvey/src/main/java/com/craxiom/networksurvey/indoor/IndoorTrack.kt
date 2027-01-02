package com.craxiom.networksurvey.indoor

/** One manual mark in world metres. [segment] groups marks that may be joined (same floor revision). */
data class IndoorAnchor(
    val xM: Double,
    val yM: Double,
    val timeMs: Long,
    val rsrpDbm: Double?,
    val segment: String = "",
)

/** One signal reading between marks (only its time is used to place it). */
data class IndoorSample(val timeMs: Long, val rsrpDbm: Double)

/**
 * A drawable track: the marks, plus each reading placed on the line between the two marks it
 * falls between, by time (standing still does not stretch the next leg). Stored as flat
 * arrays so the canvas draws without allocating; [index] covers marks and readings together
 * (reading i is at `anchorCount + i`).
 */
class IndoorTrack private constructor(
    val anchorX: DoubleArray,
    val anchorY: DoubleArray,
    val anchorRsrp: DoubleArray,
    /** connect[i]: draw a line from mark i-1 to mark i. */
    val connect: BooleanArray,
    val sampleX: DoubleArray,
    val sampleY: DoubleArray,
    val sampleRsrp: DoubleArray,
) {
    val anchorCount: Int get() = anchorX.size
    val sampleCount: Int get() = sampleX.size

    val allX: DoubleArray = anchorX + sampleX
    val allY: DoubleArray = anchorY + sampleY
    val index: IndoorSpatialIndex = IndoorSpatialIndex(allX, allY)

    /** Bounds of every mark and reading, or null for an empty track. */
    val bounds: WorldRect? = WorldRect.around(allX, allY)

    companion object {
        val EMPTY = build(emptyList(), emptyList())

        /**
         * Build in O((marks + readings) log readings): readings are sorted once and each leg
         * finds its first reading by binary search (the old drawing filtered every reading for
         * every leg).
         */
        fun build(anchors: List<IndoorAnchor>, samples: List<IndoorSample>): IndoorTrack {
            val n = anchors.size
            val ax = DoubleArray(n) { anchors[it].xM }
            val ay = DoubleArray(n) { anchors[it].yM }
            val ar = DoubleArray(n) { anchors[it].rsrpDbm ?: Double.NaN }
            val connect = BooleanArray(n)
            val sorted = samples.sortedBy { it.timeMs }
            val sx = ArrayList<Double>(); val sy = ArrayList<Double>(); val sr = ArrayList<Double>()
            for (i in 1 until n) {
                val a = anchors[i - 1]; val b = anchors[i]
                val joined = a.segment == b.segment && b.timeMs > a.timeMs
                connect[i] = joined
                if (!joined) continue
                // First reading after mark a (binary search keeps out-of-order marks correct).
                var lo = 0; var hi = sorted.size
                while (lo < hi) { val mid = (lo + hi) ushr 1; if (sorted[mid].timeMs <= a.timeMs) lo = mid + 1 else hi = mid }
                var q = lo
                val duration = (b.timeMs - a.timeMs).toDouble()
                while (q < sorted.size && sorted[q].timeMs < b.timeMs) {
                    val f = (sorted[q].timeMs - a.timeMs) / duration
                    sx += a.xM + (b.xM - a.xM) * f
                    sy += a.yM + (b.yM - a.yM) * f
                    sr += sorted[q].rsrpDbm
                    q++
                }
            }
            return IndoorTrack(ax, ay, ar, connect, sx.toDoubleArray(), sy.toDoubleArray(), sr.toDoubleArray())
        }
    }
}
