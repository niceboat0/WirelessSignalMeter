package com.craxiom.networksurvey.ui.rootdiag

// Rows are newest first. A missing anchor means a replacement or a history trim.
internal fun livePrefixSize(rows: List<DiagRecord>, shownId: Long?): Int =
    if (shownId == null) rows.size else rows.indexOfFirst { it.id == shownId }.coerceAtLeast(0)

private fun DiagRecord.isTimedMr() = type == "rrc" && data.optString("msg") == "measurementReport" &&
    data.optLong("modem_time_ms") > 0

internal fun liveGroupEnd(rows: List<DiagRecord>, first: DiagRecord): Long {
    if (!first.isTimedMr()) return first.id
    val start = rows.indexOfFirst { it.id == first.id }
    if (start < 1) return first.id
    val a = first.data
    var end = first.id
    for (i in start - 1 downTo 0) {
        val row = rows[i]
        val b = row.data
        if (!row.isTimedMr() || row.clockId != first.clockId ||
            kotlin.math.abs(b.optLong("modem_time_ms") - a.optLong("modem_time_ms")) > 2L ||
            b.optInt("sim") != a.optInt("sim") || b.optString("rat") != a.optString("rat") ||
            b.optInt("pci") != a.optInt("pci") || b.optInt("arfcn") != a.optInt("arfcn")) break
        end = row.id
    }
    return end
}

internal fun liveRowDelayMs(previous: DiagRecord?, next: DiagRecord, elapsedMs: Long, ageMs: Long): Long {
    // Allow one more collector flush when a measurement group straddles two batches.
    val hold = if (next.isTimedMr()) (90L - ageMs).coerceAtLeast(0L) else 0L
    if (previous == null) return hold
    val a = previous.data.optLong("modem_time_ms")
    val b = next.data.optLong("modem_time_ms")
    val interval = if (a > 0 && b > 0 && previous.clockId == next.clockId) b - a else next.time - previous.time
    // Backlog size and callback delay must never compress the modem's event
    // timeline. The previous catch-up cap could turn a 320 ms event interval
    // into 80-100 ms and make a recovered batch look like another burst.
    val spacing = if (interval > 0) interval else 55L
    return maxOf(hold, spacing - elapsedMs.coerceAtLeast(0L))
}

internal class SignalingQueueDiagnostics {
    private val lastModemTimeByStream = mutableMapOf<String, Long>()

    var pendingOverflowCount: Long = 0
        private set
    var modemTimeBackstepCount: Long = 0
        private set
    var modemTimeBackstepMaxMs: Long = 0
        private set

    fun enqueued(record: DiagRecord, droppedOldest: Boolean) {
        if (droppedOldest) pendingOverflowCount++

        val modemTime = record.data.optLong("modem_time_ms").takeIf { it > 0 } ?: return
        val stream = "${record.clockId.orEmpty()}:${record.data.optLong("collector_run")}"
        val previous = lastModemTimeByStream.put(stream, modemTime) ?: return
        if (modemTime < previous) {
            modemTimeBackstepCount++
            modemTimeBackstepMaxMs = maxOf(modemTimeBackstepMaxMs, previous - modemTime)
        }
    }
}
