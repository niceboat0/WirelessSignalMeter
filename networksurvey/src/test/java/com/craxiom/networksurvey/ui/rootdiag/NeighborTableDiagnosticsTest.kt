package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NeighborTableDiagnosticsTest {
    @Test
    fun distinguishesExpiredReadingsFromMissingReadingsAfterEviction() {
        val state = RootSignalState(lastNeighborMeasurementAt = mapOf("NR" to 1_000L))
        val tables = neighborTableDiagnostics(state, now = 40_000L).associateBy { it.getString("rat") }
        val nr = tables.getValue("NR")
        assertEquals(0, nr.getInt("rows"))
        assertEquals(39_000L, nr.getLong("newest_age_ms"))
        assertTrue(nr.getBoolean("stale"))

        val lte = tables.getValue("LTE")
        assertEquals(0, lte.getInt("rows"))
        assertEquals(-1L, lte.getLong("newest_age_ms"))
        assertFalse(lte.getBoolean("stale"))
    }

    @Test
    fun reportsNotStaleAtTheRetentionBoundary() {
        val state = RootSignalState(lastNeighborMeasurementAt = mapOf("LTE" to 1_000L))
        val lte = neighborTableDiagnostics(state, now = 31_000L).single { it.getString("rat") == "LTE" }
        assertEquals(30_000L, lte.getLong("newest_age_ms"))
        assertFalse(lte.getBoolean("stale"))
    }

    @Test
    fun diagnosticsOnlyCountNeighborsOfTheDisplayedCard() {
        fun neighbors(sim: Int, pci: Int) = DiagRecord(sim.toLong(), 1_000L, JSONObject()
            .put("type", "nr_meas").put("src", "B97F").put("sim", sim).put("arfcn", 504990)
            .put("cells", org.json.JSONArray().put(JSONObject().put("pci", pci).put("rsrp", -98.6))))
        val state = RootSignalState(selectedSim = 2,
            records = listOf(neighbors(1, 169), neighbors(2, 168)))
        val nr = neighborTableDiagnostics(state, 2_000L).single { it.getString("rat") == "NR" }
        assertEquals(2, nr.getInt("diagnostic_sim"))
        assertEquals(1, nr.getInt("rows"))
        assertEquals(1, nr.getJSONObject("source_entries").getInt("DIAG B97F"))
        val unresolved = neighborTableDiagnostics(state.copy(selectedSim = -1), 2_000L)
            .single { it.getString("rat") == "NR" }
        assertEquals(0, unresolved.getInt("rows"))
    }

    @Test
    fun neighborLazyKeysAreStableStrings() {
        val first = NeighborKey(rat = "LTE", pci = 472, channel = 2452)
        val same = NeighborKey(rat = "LTE", pci = 472, channel = 2452)
        val different = NeighborKey(rat = "LTE", pci = 56, channel = 1750)

        assertEquals("LTE:472:2452", first.lazyListKey)
        assertEquals(first.lazyListKey, same.lazyListKey)
        assertNotEquals(first.lazyListKey, different.lazyListKey)
    }
}
