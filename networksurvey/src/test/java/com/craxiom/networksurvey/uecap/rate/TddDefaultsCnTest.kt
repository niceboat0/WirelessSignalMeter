package com.craxiom.networksurvey.uecap.rate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TddDefaultsCnTest {
    @Test
    fun n41_single_period_6_4_4() {
        val d = TddDefaultsCn.nr(41) as CnBandDefault.NrTdd
        assertEquals("DDDDDDDSUU 6:4:4", d.profile.label)
        assertEquals((7 + 6 / 14.0) / 10, d.timeShare(LinkDirection.DOWNLINK), 1e-12)
        assertEquals(0.2, d.timeShare(LinkDirection.UPLINK), 1e-12)
        assertEquals(30, d.profile.scsKhz)
        assertEquals(5000, d.profile.periodUs)
    }

    @Test
    fun n78_n79_dual_period_10_2_2() {
        for (band in listOf(78, 79)) {
            val d = TddDefaultsCn.nr(band) as CnBandDefault.NrTdd
            assertEquals("DDDSUDDSUU 10:2:2", d.profile.label)
            assertEquals((5 + 2 * 10 / 14.0) / 10, d.timeShare(LinkDirection.DOWNLINK), 1e-12)
            assertEquals(0.3, d.timeShare(LinkDirection.UPLINK), 1e-12)
        }
        assertEquals(DefaultConfidence.MEDIUM, TddDefaultsCn.nr(79)!!.confidence)
    }

    @Test
    fun n28_is_fdd_15khz() {
        val d = TddDefaultsCn.nr(28) as CnBandDefault.NrFdd
        assertEquals(15, d.scsKhz)
        assertEquals(1.0, d.timeShare(LinkDirection.DOWNLINK), 0.0)
        assertEquals(1.0, d.timeShare(LinkDirection.UPLINK), 0.0)
    }

    @Test
    fun lte_tdd_bands() {
        val b41 = TddDefaultsCn.lte(41) as CnBandDefault.LteTdd
        assertEquals("DSUDDDSUDD", b41.config.subframes)
        assertEquals(0.75, b41.config.dwptsPrbFactor, 0.0)
        assertEquals((6 + 2 * 0.75) / 10, b41.timeShare(LinkDirection.DOWNLINK), 1e-12)
        val b39 = TddDefaultsCn.lte(39) as CnBandDefault.LteTdd
        assertEquals(DefaultConfidence.LOW, b39.confidence)
        assertEquals(0.0, b39.config.dwptsPrbFactor, 0.0)
    }

    @Test
    fun every_default_names_a_source_and_unknown_bands_have_none() {
        for (band in listOf(1, 3, 8, 28, 41, 78, 79)) assertTrue(TddDefaultsCn.nr(band)!!.source.isNotBlank())
        assertNull(TddDefaultsCn.nr(77))
        assertNull(TddDefaultsCn.lte(7))
    }

    @Test(expected = IllegalArgumentException::class)
    fun special_slot_must_sum_to_14() {
        NrTddProfile("DDDSU", 10, 2, 1, 30, 2500)
    }

    @Test
    fun special_subframe_factors() {
        assertEquals(0.375, LteTddConfig(2, 9).dwptsPrbFactor, 0.0)
        assertEquals(0.375, LteTddConfig(2, 10).dwptsPrbFactor, 0.0)
        assertEquals(0.0, LteTddConfig(2, 0).dwptsPrbFactor, 0.0)
        assertEquals(0.75, LteTddConfig(2, 4).dwptsPrbFactor, 0.0)
    }
}
