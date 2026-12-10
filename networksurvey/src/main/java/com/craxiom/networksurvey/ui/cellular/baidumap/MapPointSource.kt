package com.craxiom.networksurvey.ui.cellular.baidumap

/** Where the signal values of a stored map point came from. */
internal enum class MapPointSource(val label: String) {
    Diag("DIAG"),
    Android("Android"),
}

/**
 * One serving-cell measurement as the map track stores it. [updatedAtMs] is the
 * elapsedRealtime at which the source produced the sample; it identifies the
 * sample for de-duplication and decides whether DIAG data is still fresh.
 */
internal data class MapSignalSample(
    val source: MapPointSource,
    val updatedAtMs: Long,
    val netType: String?,
    val rsrp: Int,
    val sinr: Int,
    val rsrq: Int,
    val cellId: Long,
    val gnbId: Int,
    val sectorId: Int,
    val pci: Int,
    val earfcn: Int,
    val mcc: Int,
    val mnc: Int,
    val tac: Int,
)

internal data class MapSampleChoice(
    val sample: MapSignalSample,
    /** True when DIAG was running but its sample was missing or older than [MapPointSourcePolicy.DIAG_STALE_MS]. */
    val diagFallback: Boolean,
) {
    val remark: String get() = when {
        sample.source == MapPointSource.Diag -> "自动打点 · DIAG"
        diagFallback -> "自动打点 · Android（DIAG 超过 3 秒未更新）"
        else -> "自动打点 · Android"
    }
}

internal object MapPointSourcePolicy {
    const val DIAG_STALE_MS = 3_000L

    /**
     * In DIAG mode the point uses the same serving snapshot as the signal page;
     * a DIAG sample older than 3 s falls back to Android for that point only.
     * Outside DIAG mode Android CellInfo is used.
     */
    fun choose(
        diagRunning: Boolean,
        diag: MapSignalSample?,
        android: MapSignalSample?,
        nowElapsedMs: Long,
    ): MapSampleChoice? {
        if (diagRunning && diag != null && diag.hasSignal() &&
            nowElapsedMs - diag.updatedAtMs in 0..DIAG_STALE_MS) {
            return MapSampleChoice(diag, diagFallback = false)
        }
        val fallback = android?.takeIf { it.hasSignal() } ?: return null
        return MapSampleChoice(fallback, diagFallback = diagRunning)
    }

    private fun MapSignalSample.hasSignal() = rsrp in -160..-20 || sinr in -40..50
}

/**
 * Writes at most one point per [intervalMs] and never the same sample twice:
 * a 0.5 s tick with no new measurement writes nothing.
 */
internal class MapTickThrottle(private val intervalMs: Long = 500L) {
    private var lastWriteAt: Long? = null
    private var lastSample: Pair<MapPointSource, Long>? = null

    fun shouldWrite(nowElapsedMs: Long, sample: MapSignalSample): Boolean {
        val previous = lastWriteAt
        if (previous != null && nowElapsedMs - previous in 0 until intervalMs) return false
        val key = sample.source to sample.updatedAtMs
        if (key == lastSample) return false
        lastWriteAt = nowElapsedMs
        lastSample = key
        return true
    }

    fun reset() {
        lastWriteAt = null
        lastSample = null
    }
}
