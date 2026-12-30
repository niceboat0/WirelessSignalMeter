package com.craxiom.networksurvey.uecap.rate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Expected values are the theoretical peaks in public Chinese operator material (中国广电 5G 手机白皮书
 * 2025 §3.2.1 and the same frame assumptions), recomputed independently with 38.306 §4.1.2.
 */
class NrPeakRateTest {
    private val n41 = TddDefaultsCn.N41
    private val dual = TddDefaultsCn.DUAL_2P5MS

    private fun dl(bw: Int, scs: Int = 30, layers: Int = 4, qm: Int = 8) = NrCarrier(bw, scs, layers, qm)
    private fun ul(bw: Int, scs: Int = 30) = NrCarrier(bw, scs, 1, 8)

    private fun assertWithin(expected: Double, actual: Double, tolerance: Double = 0.02) {
        assertTrue("expected $expected ±${tolerance * 100}% but was $actual",
            kotlin.math.abs(actual - expected) <= expected * tolerance)
    }

    private fun scaled(c: NrCarrier, share: Double, dir: LinkDirection = LinkDirection.DOWNLINK) =
        NrPeakRate.aggregate(listOf(NrCarrierShare(c, share)), dir)!!

    @Test
    fun n41_100MHz_4x4_256qam_downlink() {
        val rate = scaled(dl(100), n41.downlinkShare)
        assertWithin(1736.0, rate.scaledMbps)
        // Unscaled 38.306 value: the same carrier on every symbol.
        assertWithin(2336.0, rate.unscaledMbps, 0.005)
        assertEquals(rate.unscaledMbps * 0.742857, rate.scaledMbps, 0.5)
    }

    @Test
    fun n78_100MHz_dual_period_downlink() {
        assertWithin(1502.0, scaled(dl(100), dual.downlinkShare).scaledMbps)
    }

    @Test
    fun n79_60MHz_downlink() {
        assertWithin(892.0, scaled(dl(60), dual.downlinkShare).scaledMbps)
    }

    @Test
    fun n28_30MHz_fdd_2x2_downlink() {
        val rate = scaled(dl(30, scs = 15, layers = 2), 1.0)
        assertWithin(342.0, rate.scaledMbps)
        assertEquals(rate.unscaledMbps, rate.scaledMbps, 1e-9)
    }

    @Test
    fun uplink_single_layer() {
        assertWithin(125.0, scaled(ul(100), n41.uplinkShare, LinkDirection.UPLINK).scaledMbps)
        assertWithin(188.0, scaled(ul(100), dual.uplinkShare, LinkDirection.UPLINK).scaledMbps)
        assertWithin(111.0, scaled(ul(60), dual.uplinkShare, LinkDirection.UPLINK).scaledMbps)
    }

    @Test
    fun ca_n41C_100_plus_60() {
        val rate = NrPeakRate.aggregate(
            listOf(NrCarrierShare(dl(100), n41.downlinkShare), NrCarrierShare(dl(60), n41.downlinkShare)),
            LinkDirection.DOWNLINK,
        )!!
        assertWithin(2766.0, rate.scaledMbps)
    }

    @Test
    fun ca_n41A_n79A_mixes_frame_structures() {
        val rate = NrPeakRate.aggregate(
            listOf(NrCarrierShare(dl(100), n41.downlinkShare), NrCarrierShare(dl(60), dual.downlinkShare)),
            LinkDirection.DOWNLINK,
        )!!
        assertWithin(2628.0, rate.scaledMbps)
    }

    @Test
    fun formula_matches_hand_computation() {
        // 4 · 8 · 1 · 948/1024 · 273 · 12 / (1e-3 / 28) · 0.86 · 1e-6
        val expected = 4 * 8 * (948.0 / 1024) * 273 * 12 / (1e-3 / 28) * 0.86 * 1e-6
        assertEquals(expected, NrPeakRate.carrierMbps(dl(100), LinkDirection.DOWNLINK)!!, 1e-9)
    }

    @Test
    fun scaling_factor_and_1024qam() {
        val base = NrPeakRate.carrierMbps(dl(100), LinkDirection.DOWNLINK)!!
        val qam1024 = NrPeakRate.carrierMbps(NrCarrier(100, 30, 4, 10, scalingFactor = 0.8), LinkDirection.DOWNLINK)!!
        assertEquals(base * 10 / 8 * 0.8, qam1024, 1e-9)
    }

    @Test
    fun fr2_overhead() {
        assertEquals(0.18, NrPeakRate.overhead(NrFrequencyRange.FR2, LinkDirection.DOWNLINK), 0.0)
        assertEquals(0.10, NrPeakRate.overhead(NrFrequencyRange.FR2, LinkDirection.UPLINK), 0.0)
        // FR2 has no built-in N_PRB table: without an override the rate is unknown, not guessed.
        assertNull(NrPeakRate.carrierMbps(NrCarrier(100, 120, 2, 6, range = NrFrequencyRange.FR2), LinkDirection.DOWNLINK))
        val withPrb = NrCarrier(100, 120, 2, 6, range = NrFrequencyRange.FR2, prb = 66)
        assertTrue(NrPeakRate.carrierMbps(withPrb, LinkDirection.DOWNLINK)!! > 0)
    }

    @Test
    fun unknown_bandwidth_is_null() {
        assertNull(NrPeakRate.carrierMbps(dl(100, scs = 15), LinkDirection.DOWNLINK))
        assertNull(NrPeakRate.aggregate(listOf(NrCarrierShare(dl(100)), NrCarrierShare(dl(100, scs = 15))), LinkDirection.DOWNLINK))
    }

    @Test
    fun uplink_tx_switch_takes_best_single_band() {
        val n41ul = NrCarrierShare(ul(100), n41.uplinkShare)
        val n78ul = NrCarrierShare(ul(100), dual.uplinkShare)
        val best = NrPeakRate.uplinkTxSwitch(listOf(n41ul, n78ul))!!
        assertEquals(scaled(ul(100), dual.uplinkShare, LinkDirection.UPLINK).scaledMbps, best.scaledMbps, 1e-9)
        val sum = NrPeakRate.aggregate(listOf(n41ul, n78ul), LinkDirection.UPLINK)!!
        assertTrue(sum.scaledMbps > best.scaledMbps)
    }

    @Test
    fun prb_table_spot_checks() {
        assertEquals(273, NrPrbTable.fr1(100, 30))
        assertEquals(162, NrPrbTable.fr1(60, 30))
        assertEquals(160, NrPrbTable.fr1(30, 15))
        assertEquals(135, NrPrbTable.fr1(100, 60))
        assertNull(NrPrbTable.fr1(60, 15))
    }
}
