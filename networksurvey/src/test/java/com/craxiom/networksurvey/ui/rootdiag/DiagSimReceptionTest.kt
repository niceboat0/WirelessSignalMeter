package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.*
import org.junit.Test

class DiagSimReceptionTest {
    @Test
    fun primaryTrafficDoesNotRefreshSecondaryReceipt() {
        val tracker = DiagSimReceptionTracker()
        tracker.packets(1, 10, 100)
        tracker.packets(2, 3, 100)
        tracker.packets(1, 20, 20_000)
        tracker.packets(2, 3, 20_000)
        assertEquals(0L, tracker.snapshot().getValue(1).packetAge(20_000))
        assertEquals(19_900L, tracker.snapshot().getValue(2).packetAge(20_000))
    }

    @Test
    fun topologyInvalidationKeepsCounterBaselineUntilNewTraffic() {
        val tracker = DiagSimReceptionTracker()
        tracker.packets(2, 30, 100)
        tracker.record(2, 200, 50)
        tracker.invalidate()
        tracker.packets(2, 30, 300)
        assertNull(tracker.snapshot().getValue(2).lastPacketAt)
        assertNull(tracker.snapshot().getValue(2).lastServingAt)
        tracker.packets(2, 31, 400)
        assertEquals(400L, tracker.snapshot().getValue(2).lastPacketAt)
    }

    @Test
    fun servingSnapshotUsesObservationAgeAndCannotRefreshPacketReceipt() {
        val tracker = DiagSimReceptionTracker()
        tracker.packets(1, 4, 1_000)
        tracker.record(1, 21_000, 20_000)
        val source = tracker.snapshot().getValue(1)
        assertEquals(1_000L, source.lastPacketAt)
        assertEquals(1_000L, source.lastServingAt)
        assertEquals(21_000L, source.lastRecordAt)
        assertFalse(tracker.snapshot().containsKey(2))
    }

    @Test
    fun pagingHeartbeatsDoNotRefreshSignalMeasurementTime() {
        val tracker = DiagSimReceptionTracker()
        tracker.record(1, 1_000, 0, 100)
        tracker.record(2, 1_000, 0)
        tracker.record(1, 20_000, 0)
        tracker.record(2, 20_000, 0, -1)
        assertEquals(900L, tracker.snapshot().getValue(1).lastMeasurementAt)
        assertEquals(20_000L, tracker.snapshot().getValue(1).lastServingAt)
        assertNull(tracker.snapshot().getValue(2).lastMeasurementAt)
        tracker.record(2, 21_000, 0, 50)
        assertEquals(20_950L, tracker.snapshot().getValue(2).lastMeasurementAt)
        tracker.invalidate()
        assertNull(tracker.snapshot().getValue(2).lastMeasurementAt)
    }

    @Test
    fun unknownTrafficStaysSeparateAndCounterResetNeedsNewEvidence() {
        val tracker = DiagSimReceptionTracker()
        tracker.packets(0, 10, 100)
        tracker.packets(1, 8, 100)
        tracker.packets(1, 0, 200)
        assertNull(tracker.snapshot().getValue(1).lastPacketAt)
        assertEquals(100L, tracker.snapshot().getValue(0).lastPacketAt)
        tracker.packets(1, 1, 300)
        assertEquals(300L, tracker.snapshot().getValue(1).lastPacketAt)
    }
}
