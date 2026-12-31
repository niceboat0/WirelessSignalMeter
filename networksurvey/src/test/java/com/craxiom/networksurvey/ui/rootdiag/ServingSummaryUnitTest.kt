package com.craxiom.networksurvey.ui.rootdiag

import com.craxiom.networksurvey.ui.cellular.SummaryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 5G signal page: the top summary strip showed "MHz MHz" for the NR frequency, because the serving-cell
 * field ("2524.95 MHz", formatted from freq_mhz) got another " MHz" appended in servingSummaryItems.
 * Inputs below are the serving-cell card's display values, as servingSummaryItems passes them.
 */
class ServingSummaryUnitTest {
    @Test fun nrSaFrequencyCarriesOneUnit() {
        val (first, second) = lines(isNr = true, band = "n41", bandwidth = "100 MHz", frequency = "2524.95 MHz",
            arfcn = 504_990)
        assertEquals(listOf("NR", "n41", "100 MHz"), first.map { it.value })
        assertEquals("2524.95 MHz", second.single { it.label == null }.value)
        assertOneUnitPerItem(first + second)
        assertEquals(2, (first + second).count { it.value.endsWith("MHz") })
    }

    @Test fun nsaLteAnchorFrequencyIsUnchangedAndNrLegAddsNoMhz() {
        val (first, second) = lines(isNr = false, nsa = true, band = "B3", bandwidth = "20 MHz",
            frequency = "1850.0 MHz", arfcn = 1_850)
        assertEquals(listOf("LTE + NR", "B3", "20 MHz"), first.map { it.value })
        assertEquals("EARFCN", second[1].label)
        assertEquals("1850.0 MHz", second.single { it.label == null }.value)
        assertOneUnitPerItem(first + second)
    }

    @Test fun nrCaShowsAggregateBandwidthAndPrimaryFrequencyOnce() {
        val (first, second) = lines(isNr = true, band = "n41+n41+n28", bandwidth = "190 MHz",
            frequency = "2624.55 MHz", arfcn = 524_910)
        assertEquals(listOf("NR", "n41+n41+n28", "190 MHz"), first.map { it.value })
        assertEquals("2624.55 MHz", second.single { it.label == null }.value)
        assertOneUnitPerItem(first + second)
        val partial = lines(isNr = true, band = "n41+n28", bandwidth = "PCC 100 MHz", frequency = "2624.55 MHz",
            arfcn = 524_910)
        assertOneUnitPerItem(partial.first + partial.second)
    }

    @Test fun lteOnlyComparisonIsUnchanged() {
        val (first, second) = lines(isNr = false, band = "B1", bandwidth = "20 MHz", frequency = "2140.0 MHz",
            arfcn = 100)
        assertEquals(listOf("LTE", "B1", "20 MHz"), first.map { it.value })
        assertEquals("2140.0 MHz", second.single { it.label == null }.value)
        assertOneUnitPerItem(first + second)
    }

    @Test fun mhzDisplayTextAddsTheUnitOnlyWhenMissing() {
        assertEquals("2524.95 MHz", mhzDisplayText("2524.95"))
        assertEquals("2524.95 MHz", mhzDisplayText("2524.95 MHz"))
        assertEquals("2524.95 MHz", mhzDisplayText(" 2524.95 MHz "))
        assertNull(mhzDisplayText(null))
        assertNull(mhzDisplayText(""))
        assertNull(mhzDisplayText(SIGNAL_UNAVAILABLE))
        assertNull(mhzDisplayText("—"))
    }

    @Test fun missingFrequencyLeavesNoBareUnit() {
        val (_, second) = lines(isNr = true, band = "n78", bandwidth = "100 MHz", frequency = null, arfcn = 627_264)
        assertFalse(second.any { it.value.contains("MHz") })
    }

    private fun lines(isNr: Boolean, nsa: Boolean = false, band: String?, bandwidth: String?, frequency: String?, arfcn: Int) =
        servingSummaryLines(isNr = isNr, nsa = nsa, band = band, bandwidth = bandwidth, rrc = "CONNECTED", sim = 1,
            pci = 412, arfcn = arfcn, frequency = frequency, site = "1234-3", tac = "6789")

    private fun assertOneUnitPerItem(items: List<SummaryItem>) {
        for (item in items) {
            assertFalse("double unit in '${item.value}'", Regex("MHz.*MHz").containsMatchIn(item.value))
        }
    }
}
