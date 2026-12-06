package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the honesty rules of the threshold monitor: a period needs a real,
 * sustained problem with dense-enough samples to open, a sustained recovery or
 * a sample gap to close, and missing samples never count as observations.
 */
class ThresholdMonitorTest {

    private fun monitor() = ThresholdMonitor(sim = 1)

    private fun feedLowPdcp(
        m: ThresholdMonitor,
        fromMs: Long,
        count: Int,
        stepMs: Long = 1_000,
        mbps: Double = 0.2,
    ): List<ThresholdTransition> {
        val out = mutableListOf<ThresholdTransition>()
        for (i in 0 until count) {
            out += m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, mbps, fromMs + i * stepMs)
        }
        return out
    }

    @Test
    fun lowThroughputOpensOnlyAfterDwellAndMinimumSamples() {
        val m = monitor()
        /* 10 bad samples spanning 9 s: dwell (10 s) not reached. */
        assertTrue(feedLowPdcp(m, 0L, 10).isEmpty())
        assertTrue(m.openRules.isEmpty())
        /* The 11th sample at t=10 s reaches the dwell and the minimum count. */
        val opened = m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 0.2, 10_000)
        assertEquals(1, opened.size)
        val start = opened.single()
        assertEquals("start", start.phase)
        assertEquals(0L, start.startedAt)
        assertNull(start.endBasis)
        assertEquals(ThresholdRules.NR_PDCP_DL_LOW.key, start.rule.key)
        assertEquals(setOf(ThresholdRules.NR_PDCP_DL_LOW.key), m.openRules)
    }

    @Test
    fun sparseTrafficCannotManufactureAPeriod() {
        val m = monitor()
        /* 4 samples spanning 12 s: the dwell holds but the minimum sample
           count does not, so sparse traffic proves nothing. */
        assertTrue(feedLowPdcp(m, 0L, 4, stepMs = 4_000).isEmpty())
        assertTrue(m.openRules.isEmpty())
    }

    @Test
    fun oneGoodSampleResetsTheBadStreak() {
        val m = monitor()
        feedLowPdcp(m, 0L, 5)
        assertTrue(m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 5.0, 5_000).isEmpty())
        /* The streak restarted at t=6 s; it must dwell a full 10 s again. */
        assertTrue(feedLowPdcp(m, 6_000, 9).isEmpty())
        val opened = m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 0.2, 16_000)
        assertEquals(1, opened.size)
        assertEquals(6_000L, opened.single().startedAt)
    }

    @Test
    fun openPeriodClosesOnlyAfterSustainedRecovery() {
        val m = monitor()
        feedLowPdcp(m, 0L, 11)
        /* 10 good samples spanning 9 s after the open: still below closeAfterMs. */
        for (i in 1..10) m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 5.0, 10_000L + i * 1_000L)
        assertEquals(setOf(ThresholdRules.NR_PDCP_DL_LOW.key), m.openRules)
        /* The 11th consecutive good sample ends the period at the first good one. */
        val closed = m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 5.0, 21_000)
        assertEquals(1, closed.size)
        val end = closed.single()
        assertEquals("end", end.phase)
        assertEquals("recovered", end.endBasis)
        assertEquals(0L, end.startedAt)
        assertEquals(11_000L, end.endedAt)
        /* The opening sample is the 11th bad one; the 11 good samples that
           follow are all seen inside the period before it closes. */
        assertEquals(12, end.sampleCount)
        assertTrue(m.openRules.isEmpty())
    }

    @Test
    fun recoveredPeriodRequiresANewFullBadStreakBeforeReopening() {
        val m = monitor()
        feedLowPdcp(m, 0L, 11)
        for (i in 0..10) m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 5.0, 11_000L + i * 1_000)
        assertTrue(m.openRules.isEmpty())

        assertTrue(feedLowPdcp(m, 22_000, 10).isEmpty())
        val reopened = m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 0.2, 32_000).single()
        assertEquals("start", reopened.phase)
        assertEquals(22_000L, reopened.startedAt)
    }

    @Test
    fun aBadSampleAfterRecoveryStartedKeepsThePeriodOpen() {
        val m = monitor()
        feedLowPdcp(m, 0L, 11)
        for (i in 1..5) m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 5.0, 10_000L + i * 1_000L)
        /* One bad sample cancels the recovery clock, not the period. */
        assertTrue(m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 0.2, 16_000).isEmpty())
        assertEquals(setOf(ThresholdRules.NR_PDCP_DL_LOW.key), m.openRules)
        for (i in 0..9) m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 5.0, 17_000L + i * 1_000L)
        assertTrue(m.openRules.isNotEmpty())
        val closed = m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 5.0, 27_000)
        assertEquals("recovered", closed.single().endBasis)
        assertEquals(17_000L, closed.single().endedAt)
    }

    @Test
    fun aSampleGapResetsTheStreakInsteadOfStretchingIt() {
        val m = monitor()
        feedLowPdcp(m, 0L, 8)
        /* 7 -> 23 s is a 16 s gap: continuity is unproven, the streak resets
           and the lone new bad sample starts a fresh streak at t=23 s. */
        assertTrue(m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 0.2, 23_000).isEmpty())
        assertTrue(feedLowPdcp(m, 24_000, 9).isEmpty())
        val opened = m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 0.2, 33_000)
        assertEquals(1, opened.size)
        assertEquals(23_000L, opened.single().startedAt)
    }

    @Test
    fun aSampleGapWhileOpenEndsThePeriodAtTheLastValidSample() {
        val m = monitor()
        feedLowPdcp(m, 0L, 11)
        m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 0.2, 11_000)
        val closed = m.sample(ThresholdRules.NR_PDCP_DL_LOW.key, 0.2, 27_000)
        /* 11 -> 27 s is a 16 s gap: the period ends where the samples stopped. */
        assertEquals(1, closed.size)
        val end = closed.single()
        assertEquals("sample_gap", end.endBasis)
        assertEquals(0L, end.startedAt)
        assertEquals(11_000L, end.endedAt)
        assertTrue(m.openRules.isEmpty())
    }

    @Test
    fun tickClosesOpenPeriodsWhenTheSamplesStop() {
        val m = monitor()
        feedLowPdcp(m, 0L, 11)
        /* Heartbeats keep arriving; the KPI stream does not. */
        assertTrue(m.tick(20_000).isEmpty())
        assertTrue(m.tick(25_000).isEmpty())
        val closed = m.tick(27_000)
        assertEquals(1, closed.size)
        assertEquals("sample_gap", closed.single().endBasis)
        assertEquals(10_000L, closed.single().endedAt)
    }

    @Test
    fun anLteReportNeverStretchesAnNrStreak() {
        val m = monitor()
        val nrRule = ThresholdFeeds.weakRsrpRule("NR", -115.0)!!
        val lteRule = ThresholdFeeds.weakRsrpRule("LTE", -115.0)!!
        /* Dense NR reports interleaved with sparse LTE ones (25 s apart, past
           the 20 s maxGap): the LTE samples are their own resets and never
           feed the NR rule. */
        for (i in 0..6) {
            m.sample(nrRule, -115.0, i * 5_000L)
            m.sample(lteRule, -115.0, i * 25_000L)
        }
        assertEquals(setOf(ThresholdRules.NR_WEAK_RSRP.key), m.openRules)
        /* The LTE rule itself works when its own samples are dense. */
        val m2 = monitor()
        for (i in 0..3) m2.sample(lteRule, -115.0, i * 5_000L)
        assertEquals(setOf(ThresholdRules.LTE_WEAK_RSRP.key), m2.openRules)
    }

    @Test
    fun rsrpHysteresisDoesNotFlapOnBorderlineValues() {
        val m = monitor()
        val rule = ThresholdFeeds.weakRsrpRule("NR", -115.0)!!
        for (i in 0..3) m.sample(rule, -115.0, i * 5_000L)
        assertEquals(setOf(ThresholdRules.NR_WEAK_RSRP.key), m.openRules)
        /* -108 dBm is in the dead zone: neither recovery nor a new problem. */
        assertTrue(m.sample(rule, -108.0, 20_000).isEmpty())
        assertTrue(m.openRules.isNotEmpty())
        /* Full recovery needs -105 dBm or better, sustained 15 s. */
        for (i in 1..2) m.sample(rule, -104.0, 20_000 + i * 5_000L)
        assertTrue(m.openRules.isNotEmpty())
        val closed = m.sample(rule, -104.0, 40_000)
        assertEquals("recovered", closed.single().endBasis)
        assertEquals(25_000L, closed.single().endedAt)
    }

    @Test
    fun openEventCarriesTheCellItOpenedOn() {
        val m = monitor()
        val rule = ThresholdFeeds.weakRsrpRule("NR", -115.0)!!
        val transitions = mutableListOf<List<ThresholdTransition>>()
        for (i in 0..3) transitions += m.sample(rule, -115.0, i * 5_000L, 899, 633_984)
        val start = transitions.last().single()
        assertEquals("start", start.phase)
        assertEquals(899, start.pci)
        assertEquals(633_984, start.arfcn)
    }

    @Test
    fun blerSampleNeedsCarrier0AndEnoughTransportBlocks() {
        assertNull(ThresholdFeeds.nrPdschCc0Bler(1, 25.0, 50, 50))
        assertNull(ThresholdFeeds.nrPdschCc0Bler(0, 25.0, 5, 14))
        assertNull(ThresholdFeeds.nrPdschCc0Bler(0, Double.NaN, 50, 50))
        assertEquals(25.0, ThresholdFeeds.nrPdschCc0Bler(0, 25.0, 30, 10)!!, 1e-9)
    }

    @Test
    fun pdcpFeedAcceptsOnlyNrPdcpDownlinkRates() {
        assertNull(ThresholdFeeds.nrPdcpDlMbps("NR", "PDCP", "DL", null))
        assertNull(ThresholdFeeds.nrPdcpDlMbps("LTE", "PDCP", "DL", 0.5))
        assertNull(ThresholdFeeds.nrPdcpDlMbps("NR", "RLC", "DL", 0.5))
        assertNull(ThresholdFeeds.nrPdcpDlMbps("NR", "PDCP", "UL", 0.5))
        assertNull(ThresholdFeeds.nrPdcpDlMbps("NR", "PDCP", "DL", Double.NaN))
        assertEquals(0.5, ThresholdFeeds.nrPdcpDlMbps("NR", "PDCP", "DL", 0.5)!!, 1e-9)
    }

    @Test
    fun everyRuleStatesItsEvidenceLimit() {
        for (rule in ThresholdRules.all) {
            assertTrue("blank non-claim for ${rule.key}", rule.nonClaim.isNotBlank())
            assertTrue("blank title for ${rule.key}", rule.titleZh.isNotBlank())
            assertTrue("blank title key for ${rule.key}", rule.titleKey.isNotBlank())
            assertTrue("non-positive dwell for ${rule.key}", rule.openAfterMs > 0)
            assertTrue("non-positive gap for ${rule.key}", rule.maxGapMs > 0)
            assertTrue("min samples for ${rule.key}", rule.minOpenSamples >= 1)
            assertTrue("close dwell for ${rule.key}", rule.closeAfterMs > 0)
            /* Opening and closing must both be reachable, or the rule is dead. */
            var opens = false
            var closes = false
            for (step in -240..240) {
                val v = step * 0.5
                if (rule.openWhen(v)) opens = true
                if (rule.closeWhen(v)) closes = true
            }
            assertTrue("unreachable open for ${rule.key}", opens)
            assertTrue("unreachable close for ${rule.key}", closes)
        }
    }

    @Test
    fun unknownRuleKeyIsIgnored() {
        assertTrue(monitor().sample("no_such_rule", 1.0, 0).isEmpty())
    }

    @Test
    fun transitionsKeepTheRuleObjectForSerialization() {
        val m = monitor()
        /* The 11th sample is the one that opens the period. */
        val start = feedLowPdcp(m, 0L, 11).single()
        assertNotNull(start.rule)
        assertEquals("Mbps", start.rule.unit)
        assertEquals("low_throughput_may_be_idle", start.rule.nonClaim)
    }
}
