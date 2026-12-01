package com.craxiom.networksurvey.ui.bandlock

import android.app.Application
import com.craxiom.networksurvey.ui.rootdiag.DiagRecord
import com.craxiom.networksurvey.ui.rootdiag.RootDiagStatus
import com.craxiom.networksurvey.ui.rootdiag.RootSignalState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class BandLockServingCellTest {
    private fun record(at: Long, rat: String = "LTE", pci: Int = 54, channel: Int = 1750) =
        DiagRecord(at, at, JSONObject().put("type", "serving").put("rat", rat)
            .put("arfcn", channel).put("pci", pci).put("band", 3).put("seen_age_ms", 0))

    private fun running(vararg records: DiagRecord) =
        RootSignalState(status = RootDiagStatus.Running, records = records.toList())

    @Test
    fun changingMeasurementsAndRecordIdsKeepTheSameDisplayedCell() {
        val tracker = BandLockServingCellTracker()
        val first = tracker.select(running(record(1_000)), LockRadio.Lte, 1_000)
        val changed = record(2_000).also { it.data.put("rsrp", -95).put("sinr", 10) }
        val unrelated = DiagRecord(3_000, 3_000, JSONObject().put("type", "nr_meas").put("pci", 12))
        assertEquals(first, tracker.select(running(changed, unrelated), LockRadio.Lte, 3_000))
        assertEquals(BandLockServingCell(LockRadio.Lte, 1750, 54, 3), first)
        assertEquals(55, tracker.select(running(record(4_000, pci = 55)), LockRadio.Lte, 4_000)?.pci)
    }

    @Test
    fun sparseServingReportsRetainTheCellForSixtySecondsAndThenExpire() {
        val tracker = BandLockServingCellTracker()
        val first = tracker.select(running(record(1_000)), LockRadio.Lte, 1_000)
        assertEquals(first, tracker.select(running(), LockRadio.Lte, 61_000))
        assertNull(tracker.select(running(), LockRadio.Lte, 61_001))
    }

    @Test
    fun stoppedCollectorAndDifferentRadioCannotOfferAnOldCell() {
        val tracker = BandLockServingCellTracker()
        tracker.select(running(record(1_000)), LockRadio.Lte, 1_000)
        assertNull(tracker.select(RootSignalState(status = RootDiagStatus.Stopped), LockRadio.Lte, 2_000))
        assertNull(tracker.select(running(), LockRadio.Nr, 2_000))
        val nr = tracker.select(running(record(3_000, rat = "NR", channel = 627264)), LockRadio.Nr, 3_000)
        assertEquals(BandLockServingCell(LockRadio.Nr, 627264, 54, 3), nr)
    }

    @Test
    fun invalidOrOldReportsDoNotReplaceAValidCell() {
        val tracker = BandLockServingCellTracker()
        val first = tracker.select(running(record(1_000)), LockRadio.Lte, 1_000)
        assertEquals(first, tracker.select(running(record(2_000, pci = 600)), LockRadio.Lte, 2_000))
        assertEquals(first, tracker.select(running(record(30_000)), LockRadio.Lte, 50_000))
        assertNull(BandLockServingCellTracker().select(running(record(1_000)), LockRadio.Lte, 17_000))
    }
}
