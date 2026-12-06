package com.craxiom.networksurvey.ui.rootdiag

/**
 * Turns sustained KPI conditions into period events ("threshold periods").
 *
 * The drive-test suites Pioneer names this class of feature "continuous low
 * throughput" and friends; it is a local quality observation, not a network KPI
 * counter. Three properties keep the output honest:
 *
 * 1. Only reported samples count. The collector omits a field rather than
 *    sending a placeholder (NA_F is never written, see jb_f in root_diag.c), so
 *    "no sample" is representable and this monitor never fabricates one: a
 *    missing sample or a too-small denominator is no observation, never zero.
 * 2. A period opens only after the condition holds for `openAfterMs` AND at
 *    least `minOpenSamples` valid samples were seen, so sparse traffic cannot
 *    manufacture a verdict, and it closes only after `closeAfterMs` of good
 *    samples (recovery) or when the samples themselves stop (sample gap).
 * 3. Every emitted transition carries the rule's non-claim key; the UI states
 *    the limit (idle traffic, serving-only RSRP, carrier-0 BLER) instead of
 *    presenting the verdict as a network-wide result.
 *
 * The monitor is pure Kotlin and never touches org.json, so it is unit-testable
 * on the JVM; the ViewModel owns extraction (ThresholdFeeds below keeps that
 * extraction itself pure) and serialization.
 */

/** Non-claim shared by every threshold event, whatever the rule says. */
internal const val THRESHOLD_NON_CLAIM_GENERAL = "threshold_reported_samples_only"

internal data class ThresholdRule(
    val key: String,
    val titleKey: String,
    val titleZh: String,
    val unit: String,
    val rat: String,
    /** The opening threshold, for display only; the predicates decide. */
    val threshold: Double,
    val openWhen: (Double) -> Boolean,
    val closeWhen: (Double) -> Boolean,
    val openAfterMs: Long,
    val minOpenSamples: Int,
    val closeAfterMs: Long,
    /** Longer than this between valid samples means continuity is unproven. */
    val maxGapMs: Long,
    val nonClaim: String,
)

internal object ThresholdRules {
    /* Local defaults. These are not operator or drive-test-spec thresholds, and
       the shared non-claim says so; they exist so a period needs a real,
       sustained problem, not a single bad second. */
    val NR_PDCP_DL_LOW = ThresholdRule(
        key = "nr_pdcp_dl_low", titleKey = "nr_pdcp_dl_low",
        titleZh = "NR PDCP 下行速率持续偏低", unit = "Mbps", rat = "NR",
        threshold = 1.0,
        openWhen = { it < 1.0 }, closeWhen = { it >= 1.0 },
        openAfterMs = 10_000, minOpenSamples = 5, closeAfterMs = 10_000, maxGapMs = 15_000,
        nonClaim = "low_throughput_may_be_idle",
    )
    val NR_WEAK_RSRP = ThresholdRule(
        key = "nr_weak_rsrp", titleKey = "nr_weak_rsrp",
        titleZh = "NR 服务小区 RSRP 持续偏弱", unit = "dBm", rat = "NR",
        threshold = -110.0,
        openWhen = { it < -110.0 }, closeWhen = { it >= -105.0 },
        openAfterMs = 15_000, minOpenSamples = 3, closeAfterMs = 15_000, maxGapMs = 20_000,
        nonClaim = "weak_rsrp_is_serving_report",
    )
    val LTE_WEAK_RSRP = ThresholdRule(
        key = "lte_weak_rsrp", titleKey = "lte_weak_rsrp",
        titleZh = "LTE 服务小区 RSRP 持续偏弱", unit = "dBm", rat = "LTE",
        threshold = -110.0,
        openWhen = { it < -110.0 }, closeWhen = { it >= -105.0 },
        openAfterMs = 15_000, minOpenSamples = 3, closeAfterMs = 15_000, maxGapMs = 20_000,
        nonClaim = "weak_rsrp_is_serving_report",
    )
    val NR_PDSCH_BLER_HIGH = ThresholdRule(
        key = "nr_pdsch_bler_high", titleKey = "nr_pdsch_bler_high",
        titleZh = "NR PDSCH BLER 持续偏高", unit = "%", rat = "NR",
        threshold = 10.0,
        openWhen = { it >= 10.0 }, closeWhen = { it < 5.0 },
        openAfterMs = 10_000, minOpenSamples = 5, closeAfterMs = 10_000, maxGapMs = 20_000,
        nonClaim = "high_bler_pdsch_cc0",
    )

    val all = listOf(NR_PDCP_DL_LOW, NR_WEAK_RSRP, LTE_WEAK_RSRP, NR_PDSCH_BLER_HIGH)
}

/**
 * One detected period. `startedAt`/`endedAt` are elapsed-realtime milliseconds,
 * the same clock the records carry, so a period can be joined back to its
 * samples without a second time base.
 */
internal data class ThresholdTransition(
    val rule: ThresholdRule,
    /** "start" or "end". */
    val phase: String,
    /** First bad sample of the streak that opened the period. */
    val startedAt: Long,
    /** Start phase: the opening sample. End phase: the first recovery sample, or the last valid sample for a gap close. */
    val endedAt: Long,
    val value: Double,
    val pci: Int?,
    val arfcn: Int?,
    /** Valid samples seen inside the period; 1 for a start transition. */
    val sampleCount: Int,
    /** End phase only: "recovered" or "sample_gap". */
    val endBasis: String?,
)

internal class ThresholdMonitor(val sim: Int, rules: List<ThresholdRule> = ThresholdRules.all) {
    private class Run(val rule: ThresholdRule) {
        var open = false
        /* Null is "no streak"; zero is a legitimate elapsed time, so a 0-based
           clock must not double as the sentinel. */
        var badSince: Long? = null
        var badStreak = 0
        var goodSince: Long? = null
        var lastValidAt: Long? = null
        var openedAt = 0L
        var openValue = 0.0
        var openPci: Int? = null
        var openArfcn: Int? = null
        var samplesInPeriod = 0
    }

    private val runs = rules.associateBy { it.key }.mapValues { Run(it.value) }

    /** Rules with an open period, for tests. */
    internal val openRules: Set<String>
        get() = runs.filterValues { it.open }.keys

    internal fun sample(
        ruleKey: String,
        value: Double,
        now: Long,
        pci: Int? = null,
        arfcn: Int? = null,
    ): List<ThresholdTransition> {
        val run = runs[ruleKey] ?: return emptyList()
        val out = mutableListOf<ThresholdTransition>()
        val last = run.lastValidAt
        if (last != null && now - last > run.rule.maxGapMs) {
            // Continuity across the gap is unproven: never keep a verdict alive on silence.
            if (run.open) out += run.close("sample_gap", endAt = last)
            resetStreak(run)
        }
        run.lastValidAt = now
        if (run.open) {
            run.samplesInPeriod++
            if (run.rule.closeWhen(value)) {
                if (run.goodSince == null) run.goodSince = now
                val since = run.goodSince!!
                if (now - since >= run.rule.closeAfterMs) {
                    out += run.close("recovered", endAt = since, closeValue = value)
                }
            } else {
                run.goodSince = null
            }
            return out
        }
        if (run.rule.openWhen(value)) {
            if (run.badSince == null) run.badSince = now
            val since = run.badSince!!
            run.badStreak++
            if (now - since >= run.rule.openAfterMs && run.badStreak >= run.rule.minOpenSamples) {
                run.open = true
                run.openedAt = since
                run.openValue = value
                run.openPci = pci
                run.openArfcn = arfcn
                run.samplesInPeriod = 1
                run.goodSince = null
                out += ThresholdTransition(
                    rule = run.rule, phase = "start",
                    startedAt = run.openedAt, endedAt = run.openedAt, value = value,
                    pci = pci, arfcn = arfcn, sampleCount = 1, endBasis = null,
                )
            }
        } else {
            resetStreak(run)
        }
        return out
    }

    /** Closes open periods whose samples stopped; called from the status heartbeat. */
    internal fun tick(now: Long): List<ThresholdTransition> {
        val out = mutableListOf<ThresholdTransition>()
        for (run in runs.values) {
            val last = run.lastValidAt
            if (last == null || now - last <= run.rule.maxGapMs) continue
            if (run.open) out += run.close("sample_gap", endAt = last)
            resetStreak(run)
        }
        return out
    }

    private fun resetStreak(run: Run) {
        run.badSince = null
        run.badStreak = 0
        run.goodSince = null
    }

    private fun Run.close(basis: String, endAt: Long, closeValue: Double = openValue): ThresholdTransition {
        val transition = ThresholdTransition(
            rule = rule, phase = "end",
            startedAt = openedAt, endedAt = endAt, value = closeValue,
            pci = openPci, arfcn = openArfcn, sampleCount = samplesInPeriod, endBasis = basis,
        )
        open = false
        openedAt = 0
        openValue = 0.0
        openPci = null
        openArfcn = null
        samplesInPeriod = 0
        resetStreak(this)
        return transition
    }
}

/**
 * Pure extraction helpers so the honesty-critical gating (which record counts
 * as a sample at all) lives in plain-JUnit territory, not in the ViewModel.
 */
internal object ThresholdFeeds {
    /** Too few transport blocks in a window means the BLER says nothing. */
    internal const val MIN_BLER_DENOMINATOR = 20L

    /** NR PDCP DL rate; null unless the record is exactly that measurement with a finite rate. */
    internal fun nrPdcpDlMbps(rat: String, layer: String, dir: String, mbps: Double?): Double? =
        if (rat == "NR" && layer == "PDCP" && dir == "DL" && mbps != null && mbps.isFinite()) mbps else null

    /** Rule key for a serving RSRP sample; NR and LTE stay in separate rules so a RAT change cannot stretch a streak. */
    internal fun weakRsrpRule(rat: String, rsrp: Double?): String? {
        if (rsrp == null || !rsrp.isFinite()) return null
        return when (rat) {
            "NR" -> ThresholdRules.NR_WEAK_RSRP.key
            "LTE" -> ThresholdRules.LTE_WEAK_RSRP.key
            else -> null
        }
    }

    /** Carrier-0 PDSCH BLER; null when absent or when the CRC denominator is too small to mean anything. */
    internal fun nrPdschCc0Bler(cc: Int, blerPct: Double?, crcPass: Long, crcFail: Long): Double? {
        if (cc != 0 || blerPct == null || !blerPct.isFinite()) return null
        if (crcPass + crcFail < MIN_BLER_DENOMINATOR) return null
        return blerPct
    }
}
