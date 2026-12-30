package com.craxiom.networksurvey.uecap.rate

import kotlin.math.pow

/** Frequency range, which sets the 38.306 overhead. */
enum class NrFrequencyRange { FR1, FR2 }

/**
 * One NR component carrier as a capability or a configuration describes it.
 *
 * @param layers v_Layers: DL maxNumberMIMO-LayersPDSCH; UL the larger of
 *   maxNumberMIMO-LayersCB-PUSCH and maxNumberMIMO-LayersNonCB-PUSCH (38.306 §4.1.2).
 * @param modulationOrder Q_m: 2 QPSK, 4 16QAM, 6 64QAM, 8 256QAM, 10 1024QAM.
 * @param scalingFactor f: scalingFactor (or scalingFactor-1024QAM-FR1), 1, 0.8, 0.75 or 0.4.
 * @param prb N_PRB override; by default 38.101-1 Table 5.3.2-1 for [bandwidthMhz] / [scsKhz].
 */
data class NrCarrier(
    val bandwidthMhz: Int,
    val scsKhz: Int,
    val layers: Int,
    val modulationOrder: Int,
    val scalingFactor: Double = 1.0,
    val range: NrFrequencyRange = NrFrequencyRange.FR1,
    val prb: Int? = null,
) {
    init {
        require(layers in 1..8) { "layers $layers" }
        require(modulationOrder in setOf(1, 2, 4, 6, 8, 10)) { "Qm $modulationOrder" }
        require(scalingFactor > 0 && scalingFactor <= 1) { "f $scalingFactor" }
    }

    /** μ from the subcarrier spacing (15·2^μ kHz). */
    val numerology: Int
        get() = when (scsKhz) { 15 -> 0; 30 -> 1; 60 -> 2; 120 -> 3; 240 -> 4; 480 -> 5; 960 -> 6
            else -> throw IllegalArgumentException("SCS $scsKhz") }

    /** N_PRB used in the formula, or null when the bandwidth / SCS pair has no FR1 entry. */
    val resourceBlocks: Int?
        get() = prb ?: if (range == NrFrequencyRange.FR1) NrPrbTable.fr1(bandwidthMhz, scsKhz) else null
}

/**
 * A peak rate in Mbps, both as 38.306 defines it ([unscaledMbps]) and multiplied by the time
 * share a TDD pattern leaves for the direction ([scaledMbps], equal for FDD).
 */
data class PeakRate(val unscaledMbps: Double, val scaledMbps: Double) {
    operator fun plus(other: PeakRate) =
        PeakRate(unscaledMbps + other.unscaledMbps, scaledMbps + other.scaledMbps)

    companion object {
        val ZERO = PeakRate(0.0, 0.0)
    }
}

/** A carrier with the time share its band's duplexing gives the direction (1.0 for FDD). */
data class NrCarrierShare(val carrier: NrCarrier, val timeShare: Double = 1.0) {
    init { require(timeShare in 0.0..1.0) { "time share $timeShare" } }
}

/**
 * Approximate NR peak data rate, 3GPP TS 38.306 §4.1.2:
 *
 *   rate[Mbps] = 1e-6 · Σ_j v_Layers · Q_m · f · R_max · N_PRB(BW, μ) · 12 / T_s(μ) · (1 − OH)
 *
 * with R_max = 948/1024, T_s(μ) = 1e-3 / (14 · 2^μ) for normal CP, and OH 0.14 FR1 DL,
 * 0.18 FR2 DL, 0.08 FR1 UL, 0.10 FR2 UL. The TDD scaling is applied on top, per carrier.
 */
object NrPeakRate {
    const val R_MAX = 948.0 / 1024.0

    fun overhead(range: NrFrequencyRange, direction: LinkDirection): Double = when (range) {
        NrFrequencyRange.FR1 -> if (direction == LinkDirection.DOWNLINK) 0.14 else 0.08
        NrFrequencyRange.FR2 -> if (direction == LinkDirection.DOWNLINK) 0.18 else 0.10
    }

    /** OFDM symbol duration T_s for numerology μ (normal CP), in seconds. */
    fun symbolDuration(numerology: Int): Double = 1e-3 / (14 * 2.0.pow(numerology))

    /** 38.306 rate of one carrier in Mbps, without any TDD scaling; null when N_PRB is unknown. */
    fun carrierMbps(carrier: NrCarrier, direction: LinkDirection): Double? {
        val prb = carrier.resourceBlocks ?: return null
        return 1e-6 * carrier.layers * carrier.modulationOrder * carrier.scalingFactor * R_MAX *
            prb * 12 / symbolDuration(carrier.numerology) * (1 - overhead(carrier.range, direction))
    }

    /** Sum over carriers (CA / one side of EN-DC); null when any carrier's N_PRB is unknown. */
    fun aggregate(carriers: List<NrCarrierShare>, direction: LinkDirection): PeakRate? =
        carriers.fold(PeakRate.ZERO) { total, c ->
            val raw = carrierMbps(c.carrier, direction) ?: return null
            total + PeakRate(raw, raw * c.timeShare)
        }

    /**
     * Uplink of a band combination with UL Tx switching (supportedBandCombinationList-UplinkTxSwitch):
     * the UE transmits on one band at a time, so the peak is the best single carrier, not the sum.
     */
    fun uplinkTxSwitch(carriers: List<NrCarrierShare>): PeakRate? {
        var best: PeakRate? = null
        for (c in carriers) {
            val raw = carrierMbps(c.carrier, LinkDirection.UPLINK) ?: return null
            val rate = PeakRate(raw, raw * c.timeShare)
            if (best == null || rate.scaledMbps > best.scaledMbps) best = rate
        }
        return best
    }
}
