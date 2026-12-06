package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SchedulingDisplayTest {
    @Test fun lteAndNrGrantRatesUseDciCountsForTheSelectedCarrierAndDirection() {
        val now = 50_000L
        for (rat in listOf("lte", "nr")) {
            val group = "${rat}_grants"
            val samples = listOf(
                sched(group, 0, now, "ul_grants", 5, "dl_grants", 9, "dt_ms", 1_000),
                sched(group, 1, now, "ul_grants", 0, "dl_grants", 12, "dt_ms", 500),
                sched("${rat}_dl_sched", 0, now, "tb", 18, "decodes", 999, "dt_ms", 1_000),
            )
            val carriers = scheduleByCarrier(samples, group, now)
            assertEquals("5.0", carriers[0]?.data.grantsPerSecond("ul_grants").grantText())
            assertEquals("9.0", carriers[0]?.data.grantsPerSecond("dl_grants").grantText())
            assertEquals("0.0", carriers[1]?.data.grantsPerSecond("ul_grants").grantText())
            assertEquals("24.0", carriers[1]?.data.grantsPerSecond("dl_grants").grantText())
            assertEquals("-", carriers[2]?.data.grantsPerSecond("dl_grants").grantText())
            assertEquals("-", samples[2].data.grantsPerSecond("dl_grants").grantText())
        }
    }

    @Test fun missingInvalidAndExpiredGrantObservationsStayUnavailable() {
        val now = 50_000L
        fun row(vararg fields: Any) = sched("nr_grants", 0, now, *fields).data
        assertEquals("-", row("dl_grants", 5).grantsPerSecond("dl_grants").grantText())
        assertEquals("-", row("dt_ms", 1000).grantsPerSecond("dl_grants").grantText())
        assertEquals("-", row("dl_grants", -1, "dt_ms", 1000).grantsPerSecond("dl_grants").grantText())
        assertEquals("-", row("dl_grants", 5, "dt_ms", 0).grantsPerSecond("dl_grants").grantText())
        assertEquals("-", row("dl_grants", "NaN", "dt_ms", 1000).grantsPerSecond("dl_grants").grantText())
        val sample = sched("nr_grants", 0, now - THROUGHPUT_FRESH_MS - 1,
            "ul_grants", 5, "dl_grants", 10, "dt_ms", 1000)
        assertEquals("-", scheduleByCarrier(listOf(sample), "nr_grants", now)[0]
            ?.data.grantsPerSecond("dl_grants").grantText())
    }

    @Test fun phyFreshnessMatchesTheThreeSecondRateWindow() {
        assertEquals(3_000L, THROUGHPUT_FRESH_MS)
        val now = 10_000L
        val edge = csf("nr_csf", 0, 8.0, 1, now - THROUGHPUT_FRESH_MS)
        val late = csf("nr_csf", 0, 8.0, 1, now - THROUGHPUT_FRESH_MS - 1)
        assertEquals(8.0, scheduleByCarrier(listOf(edge), "nr_csf", now).getValue(0).data.getDouble("cqi_avg"), 0.0)
        assertNull(scheduleByCarrier(listOf(late), "nr_csf", now)[0])
    }

    @Test fun missingPhyIsUnavailableAndADecodedZeroStaysZero() {
        assertEquals("-", null.mbpsText())
        assertEquals("0.00", 0.0.mbpsText())
        assertEquals("0.00", 0.004.mbpsText())
        assertEquals("3.56", 3.56.mbpsText())
    }

    @Test fun downlinkPhyPrefersTheCumulativeCounterIncludingZero() {
        assertEquals(0.19, nrDlPhyMbps(0.19, 3.56)!!, 0.0001)
        assertEquals(0.0, nrDlPhyMbps(0.0, 3.56)!!, 0.0)
        assertEquals(3.56, nrDlPhyMbps(null, 3.56)!!, 0.0001)
        assertNull(nrDlPhyMbps(null, null))
        assertEquals("-", nrDlPhyMbps(null, null).mbpsText())
        assertEquals("0.00", nrDlPhyMbps(0.0, null).mbpsText())
    }

    @Test fun nrCqiAndRankStayOnTheirOwnCarrier() {
        val now = 50_000L
        val samples = listOf(
            csf("nr_csf", 0, 9.67, 2, now - 200),
            csf("nr_csf", 1, 12.08, 4, now - 200),
            csf("nr_csf", 1, 10.88, 2, now - 18_000),
        )
        val fresh = scheduleByCarrier(samples, "nr_csf", now)
        assertEquals(9.67, fresh[0]!!.data.getDouble("cqi_avg"), 0.001)
        assertEquals(2, fresh[0]!!.data.getInt("rank"))
        assertEquals(12.08, fresh[1]!!.data.getDouble("cqi_avg"), 0.001)
        assertEquals(4, fresh[1]!!.data.getInt("rank"))
        assertNull(scheduleByCarrier(listOf(samples[2]), "nr_csf", now)[1])
    }

    @Test fun lteCqiStaysOnItsOwnCarrier() {
        val now = 20_000L
        val samples = listOf(
            csf("lte_csf", 0, 11.0, 1, now - 400),
            csf("lte_csf", 1, 7.0, 2, now - 400),
        )
        val fresh = scheduleByCarrier(samples, "lte_csf", now)
        assertEquals(11.0, fresh[0]!!.data.getDouble("cqi_avg"), 0.0)
        assertEquals(7.0, fresh[1]!!.data.getDouble("cqi_avg"), 0.0)
        assertNull(scheduleByCarrier(samples, "nr_csf", now)[0])
    }

    @Test fun idleSchedulingFieldsExpireWithThePhyWindow() {
        val now = 80_000L
        val staleMcs = sched("nr_dl_sched", 0, now - 18_000, "mcs_avg", 16.0, "phy_tb_mbps", 1.25)
        val freshZero = sched("nr_dl_sched", 0, now - 500, "mcs_avg", 4.0, "phy_tb_mbps", 0.0)
        val staleCqi = csf("nr_csf", 1, 11.12, 2, now - 18_000)
        assertNull(scheduleByCarrier(listOf(staleMcs, staleCqi), "nr_dl_sched", now)[0])
        assertNull(scheduleByCarrier(listOf(staleMcs, staleCqi), "nr_csf", now)[1])
        val live = scheduleByCarrier(listOf(staleMcs, freshZero), "nr_dl_sched", now)
        assertEquals(4.0, live[0]!!.data.getDouble("mcs_avg"), 0.0)
        assertEquals("0.00", live[0]!!.data.getDouble("phy_tb_mbps").mbpsText())
        assertEquals("-", null.mbpsText())
    }

    @Test fun resourceBlockRatesUseEachLteAndNrCarrierSchedulingWindow() {
        val now = 50_000L
        val samples = listOf(
            sched("lte_ul_sched", 0, now, "rb_avg", 11.0, "tb", 4, "dt_ms", 1_000),
            sched("lte_ul_sched", 1, now, "rb_avg", 7.0, "tb", 3, "dt_ms", 500),
            sched("lte_dl_sched", 0, now, "rb_avg", 5.0, "tb", 6, "dt_ms", 2_000),
            sched("lte_dl_sched", 1, now, "rb_avg", 8.0, "tb", 9, "dt_ms", 400),
            sched("nr_ul_sched", 0, now, "rb_avg", 16.0, "tb", 10, "dt_ms", 1_000),
            sched("nr_ul_sched", 1, now, "rb_avg", 12.0, "tb", 5, "dt_ms", 400),
            sched("nr_dl_sched", 0, now, "rb_avg", 24.0, "tb", 10, "dt_ms", 2_000),
            sched("nr_dl_sched", 1, now, "rb_avg", 36.0, "tb", 5, "dt_ms", 500),
        )
        val expected = mapOf(
            "lte_ul_sched" to listOf("44", "42"),
            "lte_dl_sched" to listOf("15", "180"),
            "nr_ul_sched" to listOf("160", "150"),
            "nr_dl_sched" to listOf("120", "360"),
        )
        for ((group, rates) in expected) {
            val carriers = scheduleByCarrier(samples, group, now)
            for (cc in rates.indices) {
                assertEquals("$group CC$cc", rates[cc], carriers[cc]?.data.scheduledRbPerSecond().rbText())
            }
        }
    }

    @Test fun resourceBlockRateNeverBorrowsPdschCountsOrAnotherCarrier() {
        val now = 50_000L
        val samples = listOf(
            sched("nr_dl_sched", 0, now, "rb_avg", 11.0, "decodes", 20, "dt_ms", 1_000),
            sched("nr_pdsch", 0, now, "decodes", 40, "dt_ms", 2_000),
            sched("nr_dl_sched", 1, now, "rb_avg", 7.0, "tb", 3, "decodes", 999, "dt_ms", 500),
        )
        val carriers = scheduleByCarrier(samples, "nr_dl_sched", now)
        assertEquals("-", carriers[0]?.data.scheduledRbPerSecond().rbText())
        assertEquals("42", carriers[1]?.data.scheduledRbPerSecond().rbText())
        assertEquals("-", carriers[2]?.data.scheduledRbPerSecond().rbText())
    }

    @Test fun schedulingResourceBlockRatePreservesZeroAndRejectsMissingOrInvalidFields() {
        fun rate(vararg fields: Any) = sched("lte_dl_sched", 0, 0, *fields).data
            .scheduledRbPerSecond().rbText()

        assertEquals("0", rate("rb_avg", 0.0, "tb", 4, "dt_ms", 1_000))
        assertEquals("0", rate("rb_avg", 11.0, "tb", 0, "dt_ms", 1_000))
        assertEquals("-", rate("tb", 4, "dt_ms", 1_000))
        assertEquals("-", rate("rb_avg", 11.0, "dt_ms", 1_000))
        assertEquals("-", rate("rb_avg", 11.0, "tb", 4))
        assertEquals("-", rate("rb_avg", JSONObject.NULL, "tb", 4, "dt_ms", 1_000))
        assertEquals("-", rate("rb_avg", 11.0, "tb", 4, "dt_ms", 0))
        assertEquals("-", rate("rb_avg", 11.0, "tb", 4, "dt_ms", -1))
        assertEquals("-", rate("rb_avg", "NaN", "tb", 4, "dt_ms", 1_000))
        assertEquals("-", rate("rb_avg", 11.0, "tb", "invalid", "dt_ms", 1_000))
        assertEquals("-", (null as JSONObject?).scheduledRbPerSecond().rbText())
        assertEquals("28", rbPerSecond(11.0, 1.0, 400.0).rbText())
        assertEquals("-", Double.POSITIVE_INFINITY.rbText())
    }

    @Test fun resourceBlockRatesExpireWithoutFallingBackToOldSamples() {
        val now = 50_000L
        val edge = sched("nr_dl_sched", 0, now - THROUGHPUT_FRESH_MS,
            "rb_avg", 11.0, "tb", 4, "dt_ms", 1_000)
        val expired = edge.copy(receivedAt = edge.receivedAt - 1)
        val future = edge.copy(receivedAt = now + 1)
        assertEquals("44", scheduleByCarrier(listOf(edge), "nr_dl_sched", now)[0]
            ?.data.scheduledRbPerSecond().rbText())
        assertEquals("-", scheduleByCarrier(listOf(expired, future), "nr_dl_sched", now)[0]
            ?.data.scheduledRbPerSecond().rbText())
    }

    private fun csf(group: String, cc: Int, cqi: Double, rank: Int, at: Long) = DiagRecord(
        id = at,
        receivedAt = at,
        data = JSONObject().put("type", "schedule_sample").put("group", group)
            .put("cc", cc).put("cqi_avg", cqi).put("rank", rank),
    )

    private fun sched(group: String, cc: Int, at: Long, vararg numbers: Any) = DiagRecord(
        id = at,
        receivedAt = at,
        data = JSONObject().put("type", "schedule_sample").put("group", group).put("cc", cc).apply {
            var i = 0
            while (i < numbers.size) {
                put(numbers[i] as String, numbers[i + 1])
                i += 2
            }
        },
    )
}
