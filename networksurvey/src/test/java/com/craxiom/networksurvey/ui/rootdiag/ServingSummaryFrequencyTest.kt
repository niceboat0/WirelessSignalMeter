package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The NR serving frequency as the summary strip receives it: freq_mhz is already formatted with its unit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ServingSummaryFrequencyTest {
    @Test fun nrFreqMhzFieldAlreadyHasTheUnitAndTheStripKeepsOne() {
        val field = JSONObject().put("freq_mhz", 2524.95).signalValue("freq_mhz")
        assertEquals("2524.95 MHz", field)
        val (_, second) = servingSummaryLines(isNr = true, nsa = false, band = "n41", bandwidth = "100 MHz",
            rrc = null, sim = 0, pci = 412, arfcn = 504_990, frequency = field, site = null, tac = null)
        assertEquals("2524.95 MHz", second.single { it.label == null }.value)
    }
}
