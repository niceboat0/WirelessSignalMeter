package com.craxiom.networksurvey.uecap.rate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LtePeakRateTest {
    private fun c(layers: Int, mod: LteModulation, prb: Int = 100) = LteCarrier(prb, layers, mod)

    @Test
    fun tbs_table_known_entries() {
        // 36.213 Table 7.1.7.2.1-1 and translation tables; these also define UE categories in 36.306.
        assertEquals(75376, LteTbsTable.oneLayer(26, 100))
        assertEquals(97896, LteTbsTable.oneLayer(33, 100))
        assertEquals(51024, LteTbsTable.oneLayer(21, 100))   // Cat 3 UL cap per TTI
        assertEquals(149776, LteTbsTable.tbs(26, 100, 2))
        assertEquals(195816, LteTbsTable.tbs(33, 100, 2))
        assertEquals(391656, LteTbsTable.tbs(33, 100, 4))
        assertEquals(88, LteTbsTable.oneLayer(6, 1))
        // Up to 55 PRBs two layers read the one-layer table at 2 x N_PRB.
        assertEquals(LteTbsTable.oneLayer(26, 100), LteTbsTable.tbs(26, 50, 2))
        assertNull(LteTbsTable.oneLayer(26, 111))
        assertNull(LteTbsTable.tbs(26, 100, 5))
    }

    @Test
    fun tbs_table_is_complete_and_increasing() {
        for (i in 0..LteTbsTable.maxIndex) {
            var last = 0
            for (prb in 1..LteTbsTable.MAX_PRB) {
                val v = LteTbsTable.oneLayer(i, prb)!!
                assertTrue("I_TBS $i N_PRB $prb", v >= last)
                last = v
                // 36.213 V19.5.0 translation tables have no entry for the 1024QAM-only one-layer sizes
                // 101840 (3/4 layers) and 128496 (2 layers): I_TBS 34..37 at some N_PRB stay unknown.
                if (i <= 33) for (layers in 2..4) assertNotNull("I_TBS $i N_PRB $prb L$layers", LteTbsTable.tbs(i, prb, layers))
            }
        }
    }

    @Test
    fun fdd_category_peaks() {
        // 36.306 Table 4.1-1 totals per TTI: Cat 4 150752, Cat 5 299552.
        assertEquals(150.752, LtePeakRate.carrier(c(2, LteModulation.QAM64), LinkDirection.DOWNLINK)!!.scaledMbps, 1e-9)
        assertEquals(299.552, LtePeakRate.carrier(c(4, LteModulation.QAM64), LinkDirection.DOWNLINK)!!.scaledMbps, 1e-9)
        // Two codewords: 2 x one-layer and 2 x two-layer TBS.
        assertEquals(195.792, LtePeakRate.carrier(c(2, LteModulation.QAM256), LinkDirection.DOWNLINK)!!.scaledMbps, 1e-9)
        assertEquals(391.632, LtePeakRate.carrier(c(4, LteModulation.QAM256), LinkDirection.DOWNLINK)!!.scaledMbps, 1e-9)
        assertEquals(75.376, LtePeakRate.carrier(c(1, LteModulation.QAM64), LinkDirection.UPLINK)!!.scaledMbps, 1e-9)
        // 16QAM rows of Table 8.6.1-1 end at I_TBS 19; 36.306 category caps are not applied here.
        assertEquals(43.816, LtePeakRate.carrier(c(1, LteModulation.QAM16), LinkDirection.UPLINK)!!.scaledMbps, 1e-9)
    }

    @Test
    fun qam1024_peak_at_100_prb() {
        assertEquals(125808, LteTbsTable.oneLayer(37, 100))
        for (layers in 1..4) assertNotNull(LteTbsTable.tbs(37, 100, layers))
        assertNull(LteTbsTable.tbs(37, 110, 2))   // table gap, reported as unknown rather than guessed
        val r = LtePeakRate.carrier(c(4, LteModulation.QAM1024), LinkDirection.DOWNLINK)!!
        assertEquals(2 * LteTbsTable.tbs(37, 100, 2)!! / 1000.0, r.scaledMbps, 1e-9)
    }

    @Test
    fun codeword_split() {
        assertEquals(listOf(1), LtePeakRate.codewordLayers(1))
        assertEquals(listOf(1, 1), LtePeakRate.codewordLayers(2))
        assertEquals(listOf(1, 2), LtePeakRate.codewordLayers(3))
        assertEquals(listOf(2, 2), LtePeakRate.codewordLayers(4))
        assertEquals(listOf(4, 4), LtePeakRate.codewordLayers(8))
    }

    @Test
    fun tdd_config2_ssp7_dl() {
        val tdd = LteTddConfig(2, 7)
        val r = LtePeakRate.carrier(c(2, LteModulation.QAM64), LinkDirection.DOWNLINK, tdd)!!
        // DSUDDDSUDD: 6 x 2 x 75376 + 2 x 2 x TBS(26, 75) per 10 ms.
        val special = LteTbsTable.oneLayer(26, 75)!!
        assertEquals((6L * 2 * 75376 + 2L * 2 * special) * 100 / 1e6, r.scaledMbps, 1e-9)
        assertEquals(150.752, r.unscaledMbps, 1e-9)
        assertEquals(112.47, r.scaledMbps, 0.05)
        // 256QAM, same frame.
        assertEquals(147.64, LtePeakRate.carrier(c(2, LteModulation.QAM256), LinkDirection.DOWNLINK, tdd)!!.scaledMbps, 0.1)
    }

    @Test
    fun tdd_special_subframe_without_pdsch() {
        val r = LtePeakRate.carrier(c(2, LteModulation.QAM64), LinkDirection.DOWNLINK, LteTddConfig(2, 5))!!
        assertEquals(6 * 150.752 / 10, r.scaledMbps, 1e-9)
    }

    @Test
    fun tdd_uplink_counts_u_subframes() {
        val r = LtePeakRate.carrier(c(1, LteModulation.QAM64), LinkDirection.UPLINK, LteTddConfig(2, 7))!!
        assertEquals(75.376 * 2 / 10, r.scaledMbps, 1e-9)
        val cfg1 = LtePeakRate.carrier(c(1, LteModulation.QAM64), LinkDirection.UPLINK, LteTddConfig(1, 7))!!
        assertEquals(75.376 * 4 / 10, cfg1.scaledMbps, 1e-9)
    }

    @Test
    fun no_1024qam_uplink_and_no_5_layer_uplink() {
        assertNull(LtePeakRate.carrier(c(1, LteModulation.QAM1024), LinkDirection.UPLINK))
        assertNull(LtePeakRate.carrier(c(8, LteModulation.QAM64), LinkDirection.UPLINK))
    }

    @Test
    fun aggregate_ca() {
        val r = LtePeakRate.aggregate(
            listOf(c(2, LteModulation.QAM64) to null, c(2, LteModulation.QAM64, prb = 50) to null),
            LinkDirection.DOWNLINK,
        )!!
        assertEquals(150.752 + 2 * LteTbsTable.oneLayer(26, 50)!! / 1000.0, r.scaledMbps, 1e-9)
        assertEquals(100, LteCarrier.prbFor(20.0))
        assertNull(LteCarrier.prbFor(7.0))
    }
}
