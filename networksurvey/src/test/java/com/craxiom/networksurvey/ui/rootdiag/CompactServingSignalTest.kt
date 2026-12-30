package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CompactServingSignalTest {
    private val now = 50_000L

    private fun serving(rat: String, vararg values: Pair<String, Any>) = DiagRecord(
        id = 1, receivedAt = now - 200,
        data = JSONObject().put("type", "serving").put("rat", rat).put("pci", 101).put("arfcn", 504990)
            .put("band", 41).put("rsrp", -92).put("sinr", 14).put("seen_age_ms", 100).put("meas_age_ms", 100)
            .apply { values.forEach { (key, value) -> put(key, value) } },
    )

    private fun schedule(group: String, vararg values: Pair<String, Any>) = DiagRecord(
        id = 2, receivedAt = now - 100,
        data = JSONObject().put("type", "schedule_sample").put("rat", "NR").put("group", group).put("cc", 0)
            .put("serving_pci", 101).put("serving_arfcn", 504990)
            .apply { values.forEach { (key, value) -> put(key, value) } },
    )

    @Test fun nrStripUsesServingCellAndPrimaryCarrierScheduling() {
        val state = RootSignalState(status = RootDiagStatus.Running, replayElapsedMs = now, records = listOf(
            serving("NR"),
            schedule("nr_csf", "cqi_avg" to 12.0),
            schedule("nr_dl_sched", "mcs_avg" to 21.5),
        ))
        val signal = state.compactServingSignal(now)!!
        assertEquals("NR", signal.rat)
        assertEquals("n41", signal.band)
        assertEquals(101, signal.pci)
        assertEquals(-92, signal.rsrp)
        assertEquals(14, signal.sinr)
        assertEquals("21.5", signal.mcs)
    }

    @Test fun missingSchedulingLeavesCqiAndMcsOut() {
        val state = RootSignalState(status = RootDiagStatus.Running, replayElapsedMs = now, records = listOf(serving("NR")))
        val signal = state.compactServingSignal(now)!!
        assertNull(signal.mcs)
        assertNull(signal.cqi)
    }

    @Test fun noStripWhileDiagIsNotRunning() {
        val state = RootSignalState(status = RootDiagStatus.Checking, replayElapsedMs = now, records = listOf(serving("NR")))
        assertNull(state.compactServingSignal(now))
    }
}
