package com.craxiom.networksurvey.uecap.rate

/**
 * Highest modulation the carrier may use and the largest TBS index it reaches, 36.213:
 * DL Table 7.1.7.1-1 (64QAM, I_TBS 26), 7.1.7.1-1A (256QAM, I_TBS 33), 7.1.7.1-1B (1024QAM,
 * I_TBS 37); UL Table 8.6.1-1 (16QAM I_TBS 19, 64QAM I_TBS 26) and 8.6.1-3 (256QAM, I_TBS 33).
 * The alternative 26A / 33A / 33B / 37A rows (tbsIndexAlt*) are not used, and the per-TTI caps of
 * the UE category (36.306 Table 4.1-1) are not applied: callers cap with the category if they know it.
 */
enum class LteModulation(val maxDownlinkTbsIndex: Int?, val maxUplinkTbsIndex: Int?) {
    QAM16(15, 19),
    QAM64(26, 26),
    QAM256(33, 33),
    QAM1024(37, null),
}

/**
 * One LTE component carrier.
 *
 * @param prb N_PRB; [forBandwidth] maps 1.4 / 3 / 5 / 10 / 15 / 20 MHz to 6 / 15 / 25 / 50 / 75 / 100.
 * @param layers spatial layers (DL up to 8, UL up to 4); mapped to two codewords above one layer.
 */
data class LteCarrier(val prb: Int, val layers: Int, val modulation: LteModulation) {
    init {
        require(prb in 1..LteTbsTable.MAX_PRB) { "prb $prb" }
        require(layers in 1..8) { "layers $layers" }
    }

    companion object {
        /** 36.101 Table 5.6-1 transmission bandwidth configuration N_RB; null for other widths. */
        fun prbFor(bandwidthMhz: Double): Int? = when (bandwidthMhz) {
            1.4 -> 6; 3.0 -> 15; 5.0 -> 25; 10.0 -> 50; 15.0 -> 75; 20.0 -> 100; else -> null
        }

        fun forBandwidth(bandwidthMhz: Double, layers: Int, modulation: LteModulation): LteCarrier? =
            prbFor(bandwidthMhz)?.let { LteCarrier(it, layers, modulation) }
    }
}

/**
 * LTE peak rate from the 36.213 TBS tables, summed subframe by subframe.
 *
 * FDD: every subframe carries the full-PRB TBS. TDD downlink: D subframes carry the full TBS,
 * special subframes the TBS for max(floor(N_PRB × factor), 1) PRBs (see [LteTddConfig.dwptsPrbFactor]),
 * U subframes nothing. TDD uplink: U subframes only (no PUSCH in UpPTS).
 * [PeakRate.unscaledMbps] is the every-subframe (FDD-equivalent) figure for comparison.
 */
object LtePeakRate {
    /**
     * 36.211 Table 6.3.3.2-1 / 5.3.2A.2-1: layers per codeword for a transmission rank. One codeword
     * for rank 1, two above (1+1, 1+2, 2+2, 2+3, 3+3, 3+4, 4+4).
     */
    fun codewordLayers(layers: Int): List<Int> = when (layers) {
        1 -> listOf(1)
        else -> listOf(layers / 2, layers - layers / 2)
    }

    /** Bits in one subframe over [prb] PRBs; null when the table has no entry. */
    fun subframeBits(iTbs: Int, prb: Int, layers: Int): Long? =
        codewordLayers(layers).fold(0L) { sum, l -> sum + (LteTbsTable.tbs(iTbs, prb, l) ?: return null) }

    fun carrier(carrier: LteCarrier, direction: LinkDirection, tdd: LteTddConfig? = null): PeakRate? {
        val iTbs = (if (direction == LinkDirection.DOWNLINK) carrier.modulation.maxDownlinkTbsIndex
            else carrier.modulation.maxUplinkTbsIndex) ?: return null
        if (direction == LinkDirection.UPLINK && carrier.layers > 4) return null
        val full = subframeBits(iTbs, carrier.prb, carrier.layers) ?: return null
        val unscaled = full * 1000 / 1e6
        if (tdd == null) return PeakRate(unscaled, unscaled)
        var bits = 0L
        for (sf in tdd.subframes) {
            bits += when {
                direction == LinkDirection.DOWNLINK && sf == 'D' -> full
                direction == LinkDirection.UPLINK && sf == 'U' -> full
                direction == LinkDirection.DOWNLINK && sf == 'S' && tdd.dwptsPrbFactor > 0 -> {
                    val prb = maxOf((carrier.prb * tdd.dwptsPrbFactor).toInt(), 1)
                    subframeBits(iTbs, prb, carrier.layers) ?: return null
                }
                else -> 0L
            }
        }
        return PeakRate(unscaled, bits * 100 / 1e6)   // 10 subframes = 10 ms, 100 frames per second
    }

    /** Sum of carriers, each with its own TDD configuration (null for FDD). */
    fun aggregate(carriers: List<Pair<LteCarrier, LteTddConfig?>>, direction: LinkDirection): PeakRate? =
        carriers.fold(PeakRate.ZERO) { total, (c, tdd) -> total + (carrier(c, direction, tdd) ?: return null) }
}
