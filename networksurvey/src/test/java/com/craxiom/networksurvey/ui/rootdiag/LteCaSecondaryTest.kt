package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LteCaSecondaryTest {
    @Test
    fun keepsB184BandwidthAndActivationForSecondaryRows() {
        val secondary = lteCaSecondary(JSONObject("""{"role":"scell","pci":201,"earfcn":1650,"band":3,"bw_mhz":20.0,"state":2}"""))

        assertEquals(201, secondary?.pci)
        assertEquals(1650, secondary?.earfcn)
        assertEquals(3, secondary?.band)
        assertEquals(20, secondary?.bandwidthMhz)
        assertTrue(secondary?.activated == true)
    }

    @Test
    fun ignoresPrimaryOrIncompleteCarrierRowsAndKeepsUnknownBandwidth() {
        assertNull(lteCaSecondary(JSONObject("""{"role":"pcell","pci":10,"earfcn":100}""")))
        assertNull(lteCaSecondary(JSONObject("""{"role":"scell","pci":10}""")))
        val unknown = lteCaSecondary(JSONObject("""{"role":"scell","pci":10,"earfcn":100}"""))
        assertEquals(null, unknown?.bandwidthMhz)
        assertFalse(unknown?.activated == true)
    }

    @Test
    fun usesOnlyFreshLiveB193ReadingForMatchingSecondary() {
        val fresh = DiagRecord(1, 9_000, JSONObject("""{"type":"lte_meas","src":"B193","pci":201,"earfcn":1650,"rsrp":-91}"""))
        val stale = DiagRecord(2, 4_000, JSONObject("""{"type":"lte_meas","src":"B193","pci":201,"earfcn":1650,"rsrp":-75}"""))
        val cached = DiagRecord(3, 9_500, JSONObject("""{"type":"lte_meas","src":"B193","pci":201,"earfcn":1650,"rsrp":-70}"""))
        val otherCell = DiagRecord(4, 9_800, JSONObject("""{"type":"lte_meas","src":"B193","pci":202,"earfcn":1650,"rsrp":-80}"""))

        val reading = latestLteCaReading(listOf(stale, fresh, cached, otherCell), 201, 1650, 10_000, setOf(cached.id))

        assertEquals(-91, reading?.optInt("rsrp"))
    }

    @Test
    fun dropsExpiredCachedAndEstimatedB193Readings() {
        val stale = DiagRecord(1, 4_999, JSONObject("""{"type":"lte_meas","src":"B193","pci":201,"earfcn":1650}"""))
        val cached = DiagRecord(2, 9_999, JSONObject("""{"type":"lte_meas","src":"B193","pci":201,"earfcn":1650}"""))
        val estimated = DiagRecord(3, 9_999, JSONObject("""{"type":"lte_meas","src":"B193","pci":201,"earfcn":1650,"tentative":1}"""))

        assertEquals(null, latestLteCaReading(listOf(stale, cached, estimated), 201, 1650, 10_000, setOf(cached.id)))
    }
}
