package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SignalingQueueDiagnosticsTest {
    private fun record(id: Long, time: Long, run: Long = 1, clock: String = "clock-a") = DiagRecord(
        id = id,
        receivedAt = id,
        data = JSONObject("""{"type":"rrc","modem_time_ms":$time,"collector_run":$run,"clock_id":"$clock"}"""),
    )

    @Test
    fun countsPendingOverflowAndModemTimeBackstepsPerCollectorRun() {
        val diagnostics = SignalingQueueDiagnostics()

        diagnostics.enqueued(record(1, 1_000), droppedOldest = false)
        diagnostics.enqueued(record(2, 1_320), droppedOldest = true)
        diagnostics.enqueued(record(3, 1_280), droppedOldest = false)
        diagnostics.enqueued(record(4, 50, run = 2), droppedOldest = false)
        diagnostics.enqueued(record(5, 1_100, clock = "clock-b"), droppedOldest = false)

        assertEquals(1L, diagnostics.pendingOverflowCount)
        assertEquals(1L, diagnostics.modemTimeBackstepCount)
        assertEquals(40L, diagnostics.modemTimeBackstepMaxMs)
    }

    @Test
    fun untimedRecordsDoNotChangeModemTimeDiagnostics() {
        val diagnostics = SignalingQueueDiagnostics()
        diagnostics.enqueued(record(1, 0), droppedOldest = false)
        diagnostics.enqueued(record(2, -1), droppedOldest = false)

        assertEquals(0L, diagnostics.pendingOverflowCount)
        assertEquals(0L, diagnostics.modemTimeBackstepCount)
        assertEquals(0L, diagnostics.modemTimeBackstepMaxMs)
    }
}
