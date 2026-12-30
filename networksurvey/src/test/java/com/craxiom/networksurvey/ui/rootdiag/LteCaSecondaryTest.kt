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
}
