package com.craxiom.networksurvey.ui.rootdiag

internal const val DIAG_SERVING_TIMEOUT_MS = 15_000L

internal data class DiagSimReception(
    val packets: Long = 0,
    val lastPacketAt: Long? = null,
    val lastRecordAt: Long? = null,
    val lastServingAt: Long? = null,
    val lastMeasurementAt: Long? = null,
) {
    fun packetAge(now: Long): Long? = lastPacketAt?.let { (now - it).coerceAtLeast(0) }
}

/** Counters advance independently; snapshots and AP logs do not refresh modem receipt time. */
internal class DiagSimReceptionTracker {
    private val sources = mutableMapOf<Int, DiagSimReception>()

    fun packets(sim: Int, count: Long, now: Long) {
        if (sim !in 0..2 || count < 0) return
        val previous = sources[sim] ?: DiagSimReception()
        sources[sim] = previous.copy(packets = count,
            lastPacketAt = when {
                count > previous.packets -> now
                count < previous.packets -> null
                else -> previous.lastPacketAt
            })
    }

    fun record(sim: Int, now: Long, servingAgeMs: Long? = null, measurementAgeMs: Long? = null) {
        if (sim !in 0..2) return
        val previous = sources[sim] ?: DiagSimReception()
        sources[sim] = previous.copy(lastRecordAt = now,
            lastServingAt = servingAgeMs?.takeIf { it >= 0 }?.let { now - it } ?: previous.lastServingAt,
            lastMeasurementAt = measurementAgeMs?.takeIf { it >= 0 }?.let { now - it } ?: previous.lastMeasurementAt)
    }

    fun invalidate() {
        // Keep counter baselines: an unchanged cumulative status is not new traffic.
        sources.replaceAll { _, previous -> DiagSimReception(packets = previous.packets) }
    }

    fun snapshot(): Map<Int, DiagSimReception> = sources.toMap()
}
