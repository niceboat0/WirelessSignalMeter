package com.craxiom.networksurvey.ui.rootdiag

import com.craxiom.networksurvey.model.NrCarrier
import org.json.JSONObject
import java.util.Locale

/** The fresh per-carrier scheduling samples of one serving cell, keyed by carrier index. */
internal data class ScheduleCarriers(
    val dl: Map<Int, DiagRecord>,
    val ul: Map<Int, DiagRecord>,
    val grants: Map<Int, DiagRecord>,
    val ulTx: Map<Int, DiagRecord>,
    val pdsch: Map<Int, DiagRecord>,
    val csi: Map<Int, DiagRecord>,
    val rank: Map<Int, DiagRecord>,
) {
    /** Carrier indices that reported anything, always including the primary carrier 0. */
    val carriers: List<Int>
        get() = (dl.keys + ul.keys + grants.keys + ulTx.keys + pdsch.keys + csi.keys + 0).sorted()

    fun at(cc: Int) = CarrierSchedule(
        dl[cc]?.data, ul[cc]?.data, grants[cc]?.data, ulTx[cc]?.data, pdsch[cc]?.data, csi[cc]?.data, rank[cc]?.data,
    )

    companion object {
        val EMPTY = ScheduleCarriers(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())
    }
}

internal data class CarrierSchedule(
    val down: JSONObject?,
    val up: JSONObject?,
    val grants: JSONObject?,
    val ulTx: JSONObject?,
    val pdsch: JSONObject?,
    val feedback: JSONObject?,
    /** 0xB126 demapper: true serving-cell rank and the TX/RX chain count. */
    val antenna: JSONObject?,
)

/** Groups serving-cell schedule snapshots once so the scheduling card and headline grid share them. */
internal fun scheduleCarriers(snapshots: List<DiagRecord>, nr: Boolean, now: Long): ScheduleCarriers {
    if (snapshots.isEmpty()) return ScheduleCarriers.EMPTY
    val prefix = if (nr) "nr" else "lte"
    fun samples(suffix: String) = scheduleByCarrier(snapshots, "${prefix}_$suffix", now)
    return ScheduleCarriers(
        dl = samples("dl_sched"), ul = samples("ul_sched"), grants = samples("grants"),
        ulTx = samples("ul_tx"), pdsch = samples("pdsch"), csi = samples("csf"), rank = samples("rank"),
    )
}

/** Downlink headline values of one carrier, already formatted; "-" when not reported. */
internal data class SchedulingKpis(
    val cqi: String,
    val rank: String,
    val dlMcs: String,
    val bler: String,
    val blerPct: Double?,
) {
    companion object {
        val UNAVAILABLE = SchedulingKpis(SIGNAL_UNAVAILABLE, SIGNAL_UNAVAILABLE, SIGNAL_UNAVAILABLE, SIGNAL_UNAVAILABLE, null)
    }
}

private fun JSONObject.kpiNumber(key: String) = optDouble(key).takeIf { it.isFinite() }

/**
 * CQI, rank, DL MCS and BLER exactly as the scheduling card shows them for [carrier].
 * [lteServingCqi] is the serving-cell CQI used for LTE carrier 0 when no per-carrier CSF exists.
 */
internal fun schedulingKpis(nr: Boolean, carrier: CarrierSchedule, lteServingCqi: Int? = null): SchedulingKpis {
    val feedback = carrier.feedback
    val rankSample = carrier.antenna?.optDouble("rank_avg", Double.NaN)?.takeIf { it.isFinite() }
    val cqi = if (nr) feedback.signalValue("cqi_avg") else
        (feedback?.optInt("cqi", -1)?.takeIf { it >= 0 } ?: lteServingCqi)?.toString().signalDisplayValue()
    val rank = if (nr) feedback.signalValue("rank") else
        rankSample?.let { String.format(Locale.ROOT, "%.1f", it) }.signalDisplayValue()
    val blerPct = carrier.down?.kpiNumber("bler_pct") ?: carrier.pdsch?.kpiNumber("bler_pct")
    return SchedulingKpis(
        cqi = cqi,
        rank = rank,
        dlMcs = carrier.down.signalValue("mcs_avg"),
        bler = blerPct?.let { "$it%" }.signalDisplayValue(),
        blerPct = blerPct,
    )
}

/**
 * Band and bandwidth of every live NR component carrier, for the summary strip and the serving-cell card (#130).
 * Carriers stay one entry each, so two CCs in one band read "n41+n41+n28" rather than collapsing to "n41".
 */
internal data class NrCaSummary(val bands: String, val totalBandwidthMhz: Int?, val primaryBandwidthMhz: Int?, val count: Int) {
    /** The aggregate width only when every carrier reported one; otherwise the primary's, labelled as such. */
    val bandwidthText: String?
        get() = totalBandwidthMhz?.let { "$it MHz" } ?: primaryBandwidthMhz?.let { "PCC $it MHz" }
}

/**
 * Null unless at least two carriers are current and the primary is the serving cell [servingPci] / [servingArfcn],
 * so a held or stale carrier group never relabels another cell.
 */
internal fun nrCaSummary(carriers: List<NrCarrier>, servingPci: Int, servingArfcn: Int): NrCaSummary? {
    val live = carriers.filterNot { it.lastObservation() }
    if (live.size < 2) return null
    val primary = live.singleOrNull { it.role() == NrCarrier.Role.PRIMARY } ?: return null
    if (primary.identity().pci() != servingPci || primary.identity().arfcn() != servingArfcn) return null
    val ordered = listOf(primary) + live.filter { it !== primary }
        .sortedWith(compareBy({ if (it.index() >= 0) it.index() else Int.MAX_VALUE }, { it.identity().arfcn() }))
    return NrCaSummary(
        bands = ordered.joinToString("+") { it.band().ifBlank { "?" } },
        totalBandwidthMhz = NrCarrier.totalBandwidthMhz(ordered).takeIf { it > 0 },
        primaryBandwidthMhz = primary.bandwidthMhz().takeIf { it > 0 },
        count = ordered.size,
    )
}
