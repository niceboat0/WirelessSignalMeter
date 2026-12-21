package com.craxiom.networksurvey.ui.speedtest

/** Counts transfer bytes separately from the statistical window (#131). Times are monotonic. */
internal class SpeedMeasurement(private val ignoreSeconds: Int, private val seconds: Int? = null) {
    init { require(ignoreSeconds >= 0) }
    private var first: Long? = null
    private var last: Long? = null
    private var total = 0L
    private var measured = 0L

    @Synchronized
    fun add(size: Int, now: Long) {
        require(size >= 0)
        if (first == null) first = now
        last = maxOf(last ?: now, now)
        total += size
        val elapsed = now - requireNotNull(first)
        if (elapsed >= ignoreSeconds * 1_000_000_000L &&
            (seconds == null || elapsed < seconds * 1_000_000_000L)) measured += size
    }

    @Synchronized
    fun snapshot(): SpeedMeasurementSnapshot = SpeedMeasurementSnapshot(first, last, total, measured, ignoreSeconds)
}

internal data class SpeedMeasurementSnapshot(
    val first: Long?, val last: Long?, val totalBytes: Long, val measuredBytes: Long, val ignoreSeconds: Int,
) {
    val measurementStart: Long? get() = first?.plus(ignoreSeconds * 1_000_000_000L)
    fun result(end: Long, peak: Long): SpeedResult {
        val start = measurementStart ?: throw java.io.IOException("未收到有效的测速数据")
        if (measuredBytes == 0L || end < start) throw java.io.IOException("忽略时段后没有有效的测速数据，请缩短忽略秒数")
        val duration = ((end - start) / 1e9).coerceAtLeast(0.001)
        return SpeedResult(measuredBytes, duration, maxOf(peak, speedRate(measuredBytes, duration)), totalBytes)
    }
}
